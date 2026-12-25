package io.github.mangi.eta.agent.appfunctions

import android.content.Context
import android.os.Build
import android.os.CancellationSignal
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * Android 16/17 AppFunctions 发现与执行工具（`app_functions`）。
 *
 * 传输策略：优先使用原生 `AppFunctionManager`（Android 17+ 免 Root）；无原生权限或系统版本仅提供 shell 入口时，
 * 回退至 Root `cmd app_function`。所有第三方应用元数据与执行结果均按不可信外部数据标记并严格限流截断。
 */
internal class AppFunctionsTool(
    private val context: Context?,
    private val root: BoundedRootCommandExecutor,
    private val rootAvailable: () -> Boolean,
    private val sdkInt: () -> Int = { Build.VERSION.SDK_INT },
    private val nativeDiscover: ((String?) -> Result<List<AppFunctionPackageInfo>>)? = null,
    private val nativeExecute: ((ExecuteParams) -> AppFunctionNativeBridge.NativeExecuteOutcome)? = null,
    private val appLabelResolver: ((String) -> String)? = null,
) : AutoCloseable {
    data class ExecuteParams(
        val packageName: String,
        val functionId: String,
        val arguments: JSONObject,
        val descriptor: AppFunctionDescriptor?,
        val dataTypes: Map<String, AppFunctionDataType>,
        val timeoutMs: Long,
        val cancellationSignal: CancellationSignal,
    )

    private data class CachedPackage(val source: String, val info: AppFunctionPackageInfo?)

    private val closed = AtomicBoolean(false)
    private val activeSignals = ConcurrentHashMap.newKeySet<CancellationSignal>()

    @Volatile
    private var cachedAllPackages: Pair<String, List<AppFunctionPackageInfo>>? = null
    private val cachedByPackage = ConcurrentHashMap<String, CachedPackage>()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeSignals.toList().forEach { signal ->
            try {
                signal.cancel()
            } catch (_: Throwable) {
                // 尽力发出取消信号，不阻塞资源回收
            }
        }
        activeSignals.clear()
        cachedAllPackages = null
        cachedByPackage.clear()
    }

    fun executeTool(args: JSONObject): String {
        if (closed.get()) return errorJson("CANCELLED", "Tool execution cancelled")
        if (sdkInt() < MIN_APP_FUNCTIONS_SDK) {
            return errorJson("DEVICE_UNSUPPORTED", "This system is below Android 16 (API 36) and does not support AppFunctions")
        }
        return when (val action = args.optString("action").trim().lowercase(Locale.ROOT)) {
            "list" -> handleList(args)
            "execute" -> handleExecute(args)
            "" -> errorJson("INVALID_ARGUMENT", "Missing required argument action. Allowed values: list, execute")
            else -> errorJson("INVALID_ARGUMENT", "Unsupported action=\"$action\". Allowed values: list, execute")
        }
    }

    private fun handleList(args: JSONObject): String {
        val packageFilter = args.optString("package_name").trim().takeIf(String::isNotEmpty)
        if (packageFilter != null && !AppFunctionMetadataParser.isValidPackageName(packageFilter)) {
            return errorJson("INVALID_ARGUMENT", "Invalid package_name")
        }
        val functionFilter = args.optString("function_id").trim().takeIf(String::isNotEmpty)
        if (functionFilter != null && !AppFunctionMetadataParser.isValidFunctionId(functionFilter)) {
            return errorJson("INVALID_ARGUMENT", "Invalid function_id")
        }
        val query = args.optString("query").trim()

        val (source, packages) = discoverCatalog(packageFilter)
            .getOrElse { failure -> return failure.toErrorJson() }

        val terms = query.split(QUERY_TOKEN_SPLIT)
            .filter(String::isNotEmpty)
            .map { it.lowercase(Locale.ROOT) }

        data class MatchedEntry(
            val pkg: AppFunctionPackageInfo,
            val fn: AppFunctionDescriptor,
            val rank: Int,
        )

        val matched = buildList {
            for (pkg in packages) {
                for (fn in pkg.functions) {
                    if (!fn.enabled) continue
                    if (functionFilter != null && !matchesFunctionFilter(fn, functionFilter)) continue
                    val rank = matchQueryRank(pkg, fn, terms, query.lowercase(Locale.ROOT)) ?: continue
                    add(MatchedEntry(pkg, fn, rank))
                }
            }
        }.sortedWith(compareBy<MatchedEntry> { it.rank }.thenBy { it.pkg.packageName }.thenBy { it.fn.functionId })

        val includeSchema = packageFilter != null || functionFilter != null || matched.size <= AUTO_SCHEMA_THRESHOLD
        val includeResponseSchema = functionFilter != null

        var usedBytes = 0
        val packageSummaries = JSONArray()
        packages.take(MAX_REPORTED_PACKAGES).forEach { pkg ->
            val enabledCount = pkg.functions.count { it.enabled }
            if (enabledCount == 0) return@forEach
            val summary = JSONObject()
                .put("package_name", pkg.packageName)
                .put("function_count", enabledCount)
                .apply {
                    if (pkg.appLabel.isNotEmpty()) put("app_name", pkg.appLabel)
                    if (pkg.displayDescription.isNotEmpty()) {
                        put("display_description", pkg.displayDescription.take(MAX_APP_DESC_CHARS))
                    }
                    if (pkg.instructions.isNotEmpty() &&
                        (packageFilter != null || packages.size <= AUTO_INSTRUCTIONS_PACKAGE_LIMIT)
                    ) {
                        put("app_instructions", pkg.instructions.take(MAX_APP_INSTRUCTIONS_CHARS))
                    }
                }
            val summaryBytes = summary.toString().toByteArray().size
            if (usedBytes + summaryBytes <= MAX_PACKAGE_SUMMARY_BYTES) {
                packageSummaries.put(summary)
                usedBytes += summaryBytes
            }
        }

        val functionsJson = JSONArray()
        var truncatedByBudget = matched.size > MAX_LIST_RESULTS
        for (entry in matched.take(MAX_LIST_RESULTS)) {
            val item = buildFunctionJson(entry.pkg, entry.fn, includeSchema, includeResponseSchema)
            var itemBytes = item.toString().toByteArray().size
            if (includeSchema && itemBytes > MAX_SINGLE_ENTRY_BYTES) {
                item.remove("parameters_schema")
                item.remove("response_schema")
                item.put("schema_omitted", true)
                itemBytes = item.toString().toByteArray().size
            }
            if (usedBytes + itemBytes > MAX_RESPONSE_BYTES) {
                if (functionsJson.length() == 0) {
                    item.remove("parameters_schema")
                    item.remove("response_schema")
                    item.remove("description")
                    item.put("schema_omitted", true)
                    functionsJson.put(item)
                }
                truncatedByBudget = true
                break
            }
            functionsJson.put(item)
            usedBytes += itemBytes
        }

        return JSONObject()
            .put("ok", true)
            .put("tool", TOOL_NAME)
            .put("action", "list")
            .put("source", source)
            .put("source_role", "untrusted_app_metadata")
            .put("total_packages", packages.size)
            .put("matched", matched.size)
            .put("returned", functionsJson.length())
            .put("packages", packageSummaries)
            .put("functions", functionsJson)
            .apply {
                if (truncatedByBudget) put("truncated", true)
            }
            .toString()
    }

    private fun handleExecute(args: JSONObject): String {
        val packageName = args.optString("package_name").trim()
        if (!AppFunctionMetadataParser.isValidPackageName(packageName)) {
            return errorJson("INVALID_ARGUMENT", "Missing or invalid package_name")
        }
        val rawFunctionId = args.optString("function_id").trim()
        if (!AppFunctionMetadataParser.isValidFunctionId(rawFunctionId)) {
            return errorJson("INVALID_ARGUMENT", "Missing or invalid function_id")
        }
        val arguments = when {
            !args.has("arguments") || args.isNull("arguments") -> JSONObject()
            args.opt("arguments") is JSONObject -> args.getJSONObject("arguments")
            else -> return errorJson("INVALID_ARGUMENT", "arguments must be a JSON object")
        }
        val argumentsJson = arguments.toString()
        if (argumentsJson.toByteArray().size > MAX_ARGUMENTS_BYTES) {
            return errorJson("INVALID_ARGUMENT", "arguments exceed the ${MAX_ARGUMENTS_BYTES / 1024} KiB limit")
        }

        val pkgInfo = resolvePackageInfo(packageName)
        val (resolvedFunctionId, descriptor) = when (val resolved = resolveFunctionTarget(pkgInfo, rawFunctionId)) {
            is TargetResolution.Matched -> resolved.functionId to resolved.descriptor
            is TargetResolution.Ambiguous -> return JSONObject()
                .put("ok", false)
                .put("tool", TOOL_NAME)
                .put("code", "AMBIGUOUS_APP_FUNCTION")
                .put("message", "Package $packageName has multiple matching functions. Pass the full function_id.")
                .put(
                    "candidates",
                    JSONArray().apply {
                        resolved.candidates.take(8).forEach { fn ->
                            put(
                                JSONObject()
                                    .put("function_id", fn.functionId)
                                    .put("description", fn.description.take(160)),
                            )
                        }
                    },
                )
                .toString()
        }
        if (!AppFunctionMetadataParser.isValidFunctionId(resolvedFunctionId)) {
            return errorJson("INVALID_ARGUMENT", "The target function identifier is invalid")
        }

        val dataTypes = pkgInfo?.dataTypes.orEmpty()
        val execution = executeWithFallback(
            packageName = packageName,
            functionId = resolvedFunctionId,
            arguments = arguments,
            argumentsJson = argumentsJson,
            descriptor = descriptor,
            dataTypes = dataTypes,
        ).getOrElse { failure -> return failure.toErrorJson() }

        return formatExecutionResponse(execution)
    }

    private fun discoverCatalog(
        packageFilter: String?,
    ): Result<Pair<String, List<AppFunctionPackageInfo>>> {
        if (packageFilter != null) {
            cachedByPackage[packageFilter]?.let { cached ->
                return Result.success(cached.source to listOfNotNull(cached.info))
            }
            cachedAllPackages?.let { (src, all) ->
                return Result.success(src to all.filter { it.packageName == packageFilter })
            }
        } else {
            cachedAllPackages?.let { return Result.success(it) }
        }

        val canUseNative = nativeDiscover != null ||
            (context != null && AppFunctionNativeBridge.hasDiscoverPermission(context))
        if (canUseNative) {
            val attempt = if (nativeDiscover != null) {
                nativeDiscover.invoke(packageFilter)
            } else {
                AppFunctionNativeBridge.discover(
                    context = requireNotNull(context),
                    packageNameFilter = packageFilter,
                    appLabelResolver = ::resolveAppLabel,
                )
            }
            if (attempt.isSuccess) {
                val pkgs = attempt.getOrThrow()
                cacheDiscovered("native", packageFilter, pkgs)
                return Result.success("native" to pkgs)
            }
            if (closed.get() || Thread.currentThread().isInterrupted) {
                return Result.failure(ToolFailure("CANCELLED", "AppFunction discovery cancelled"))
            }
        }

        if (!rootAvailable()) {
            return Result.failure(
                ToolFailure("APP_FUNCTIONS_UNAVAILABLE", "AppFunctions system assistant permission or Root authorization is missing"),
            )
        }

        val cmd = buildString {
            append("cmd app_function list-app-functions")
            if (packageFilter != null) {
                append(" --package ")
                append(AppFunctionMetadataParser.shellSingleQuote(packageFilter))
            }
        }
        val shellResult = root.execute(
            command = cmd,
            timeoutMillis = DISCOVER_TIMEOUT_MS,
            maxOutputBytes = MAX_DISCOVER_OUTPUT_BYTES,
        )
        if (closed.get() || shellResult.errorCode == "ROOT_EXECUTOR_CLOSED") {
            return Result.failure(ToolFailure("CANCELLED", "AppFunction discovery cancelled"))
        }
        if (!shellResult.ok) {
            val code = when {
                shellResult.errorCode == "ROOT_REQUIRED" -> "ROOT_REQUIRED"
                shellResult.timedOut -> "APP_FUNCTION_TIMEOUT"
                else -> "APP_FUNCTIONS_UNAVAILABLE"
            }
            val msg = when (code) {
                "ROOT_REQUIRED" -> "Root permission was not granted, so AppFunctions cannot be discovered with a system command"
                "APP_FUNCTION_TIMEOUT" -> "AppFunction discovery timed out"
                else -> "The system app_function service is unavailable or returned an error"
            }
            return Result.failure(ToolFailure(code, msg))
        }
        if (shellResult.truncated) {
            return Result.failure(
                ToolFailure("APP_FUNCTION_OUTPUT_TRUNCATED", "The full AppFunctions catalog was too large and was truncated. Query a single package_name."),
            )
        }
        val pkgs = AppFunctionMetadataParser.parseShellListJson(shellResult.stdout, ::resolveAppLabel)
            .getOrElse {
                return Result.failure(
                    ToolFailure("APP_FUNCTIONS_UNAVAILABLE", "Unable to parse the catalog data returned by the system app_function service"),
                )
            }
        cacheDiscovered("shell", packageFilter, pkgs)
        return Result.success("shell" to pkgs)
    }

    private fun executeWithFallback(
        packageName: String,
        functionId: String,
        arguments: JSONObject,
        argumentsJson: String,
        descriptor: AppFunctionDescriptor?,
        dataTypes: Map<String, AppFunctionDataType>,
    ): Result<AppFunctionExecutionResult> {
        val timeoutMs = DEFAULT_TIMEOUT_SECONDS * 1_000L
        val canUseNative = nativeExecute != null ||
            (context != null && AppFunctionNativeBridge.hasExecutePermission(context))

        if (canUseNative) {
            if (closed.get()) return Result.failure(ToolFailure("CANCELLED", "Tool execution cancelled"))
            val signal = CancellationSignal()
            activeSignals.add(signal)
            if (closed.get()) {
                activeSignals.remove(signal)
                signal.cancel()
                return Result.failure(ToolFailure("CANCELLED", "Tool execution cancelled"))
            }
            val outcome = try {
                val params = ExecuteParams(
                    packageName = packageName,
                    functionId = functionId,
                    arguments = arguments,
                    descriptor = descriptor,
                    dataTypes = dataTypes,
                    timeoutMs = timeoutMs,
                    cancellationSignal = signal,
                )
                if (nativeExecute != null) {
                    nativeExecute.invoke(params)
                } else {
                    AppFunctionNativeBridge.execute(
                        context = requireNotNull(context),
                        packageName = packageName,
                        functionId = functionId,
                        arguments = arguments,
                        descriptor = descriptor,
                        dataTypes = dataTypes,
                        timeoutMs = timeoutMs,
                        cancellationSignal = signal,
                    )
                }
            } finally {
                activeSignals.remove(signal)
            }
            when (outcome) {
                // 原生已实际分发（无论成功、业务报错、拒绝或超时）均直接返回，绝不再经 Root 二次执行
                is AppFunctionNativeBridge.NativeExecuteOutcome.Completed -> return Result.success(outcome.result)
                is AppFunctionNativeBridge.NativeExecuteOutcome.InvalidArgument ->
                    return Result.failure(ToolFailure("INVALID_ARGUMENT", outcome.message))
                is AppFunctionNativeBridge.NativeExecuteOutcome.Unavailable -> {
                    if (closed.get()) return Result.failure(ToolFailure("CANCELLED", "Tool execution cancelled"))
                }
            }
        }

        if (closed.get()) return Result.failure(ToolFailure("CANCELLED", "Tool execution cancelled"))
        if (!rootAvailable()) {
            return Result.failure(
                ToolFailure("APP_FUNCTIONS_UNAVAILABLE", "AppFunctions execution permission or Root authorization is missing"),
            )
        }

        val cmd = buildString {
            append("cmd app_function execute-app-function")
            append(" --package ").append(AppFunctionMetadataParser.shellSingleQuote(packageName))
            append(" --function ").append(AppFunctionMetadataParser.shellSingleQuote(functionId))
            append(" --parameters ").append(AppFunctionMetadataParser.shellSingleQuote(argumentsJson))
            append(" --timeout-duration ").append(DEFAULT_TIMEOUT_SECONDS)
        }
        // RootCommandEnvelope 会再次做单引号封装，提前封顶避免触发 Linux MAX_ARG_STRLEN（128 KiB）
        val estimatedEnvelopeBytes = cmd.toByteArray().size + cmd.count { it == '\'' } * 3
        if (estimatedEnvelopeBytes > MAX_SHELL_COMMAND_BYTES) {
            return Result.failure(ToolFailure("INVALID_ARGUMENT", "Escaped arguments are too large and exceed the system command-line limit"))
        }

        val shellResult = root.execute(
            command = cmd,
            timeoutMillis = (timeoutMs + SHELL_OVERHEAD_MS).coerceAtMost(MAX_SHELL_WAIT_MS),
            maxOutputBytes = MAX_EXECUTE_OUTPUT_BYTES,
        )
        if (closed.get() || shellResult.errorCode == "ROOT_EXECUTOR_CLOSED") {
            return Result.failure(ToolFailure("CANCELLED", "AppFunction execution cancelled"))
        }
        if (shellResult.errorCode == "ROOT_REQUIRED") {
            return Result.failure(ToolFailure("ROOT_REQUIRED", "Root permission was not granted, so the AppFunction cannot be executed"))
        }
        if (shellResult.errorCode.isNotEmpty()) {
            return Result.failure(ToolFailure("APP_FUNCTIONS_UNAVAILABLE", "System command failed (${shellResult.errorCode})"))
        }
        if (shellResult.timedOut) {
            return Result.success(
                AppFunctionExecutionResult(
                    ok = false,
                    packageName = packageName,
                    functionId = functionId,
                    source = "shell",
                    errorCode = "APP_FUNCTION_TIMEOUT",
                    errorMessage = "AppFunction execution timed out (>${DEFAULT_TIMEOUT_SECONDS}s)",
                ),
            )
        }
        if (shellResult.truncated && shellResult.exitCode == 0) {
            return Result.success(
                AppFunctionExecutionResult(
                    ok = true,
                    packageName = packageName,
                    functionId = functionId,
                    source = "shell",
                    result = shellResult.stdout.take(MAX_RESULT_TRUNCATE_CHARS),
                ),
            )
        }
        return Result.success(
            AppFunctionMetadataParser.parseShellExecuteOutput(
                stdout = shellResult.stdout,
                stderr = shellResult.stderr,
                exitCode = shellResult.exitCode,
                packageName = packageName,
                functionId = functionId,
                responseType = descriptor?.responseType,
                dataTypes = dataTypes,
            ),
        )
    }

    private fun resolvePackageInfo(packageName: String): AppFunctionPackageInfo? {
        cachedByPackage[packageName]?.let { return it.info }
        cachedAllPackages?.second?.firstOrNull { it.packageName == packageName }?.let { return it }
        return discoverCatalog(packageName)
            .getOrNull()
            ?.second
            ?.firstOrNull { it.packageName == packageName }
    }

    private sealed interface TargetResolution {
        data class Matched(val functionId: String, val descriptor: AppFunctionDescriptor?) : TargetResolution
        data class Ambiguous(val candidates: List<AppFunctionDescriptor>) : TargetResolution
    }

    private fun resolveFunctionTarget(
        pkgInfo: AppFunctionPackageInfo?,
        rawFunctionId: String,
    ): TargetResolution {
        if (pkgInfo == null) return TargetResolution.Matched(rawFunctionId, null)
        pkgInfo.functions.firstOrNull { it.functionId == rawFunctionId }?.let {
            return TargetResolution.Matched(it.functionId, it)
        }
        val normalizedShort = rawFunctionId.removePrefix("#")
        val bySuffix = pkgInfo.functions.filter { fn ->
            fn.enabled && (fn.shortName.equals(normalizedShort, ignoreCase = true) ||
                fn.functionId.endsWith("#$normalizedShort", ignoreCase = true))
        }
        return when (bySuffix.size) {
            1 -> TargetResolution.Matched(bySuffix.single().functionId, bySuffix.single())
            in 2..Int.MAX_VALUE -> TargetResolution.Ambiguous(bySuffix)
            else -> TargetResolution.Matched(rawFunctionId, null)
        }
    }

    private fun cacheDiscovered(
        source: String,
        packageFilter: String?,
        packages: List<AppFunctionPackageInfo>,
    ) {
        if (packageFilter == null) {
            cachedAllPackages = source to packages
            cachedByPackage.clear()
            packages.forEach { pkg -> cachedByPackage[pkg.packageName] = CachedPackage(source, pkg) }
        } else {
            val found = packages.firstOrNull { it.packageName == packageFilter }
            cachedByPackage[packageFilter] = CachedPackage(source, found)
        }
    }

    private fun matchesFunctionFilter(fn: AppFunctionDescriptor, filter: String): Boolean {
        if (fn.functionId.equals(filter, ignoreCase = true)) return true
        val normalized = filter.removePrefix("#")
        return fn.shortName.equals(normalized, ignoreCase = true) ||
            fn.functionId.endsWith("#$normalized", ignoreCase = true)
    }

    private fun matchQueryRank(
        pkg: AppFunctionPackageInfo,
        fn: AppFunctionDescriptor,
        terms: List<String>,
        normalizedQuery: String,
    ): Int? {
        if (terms.isEmpty()) return 0
        val haystack = "${pkg.packageName}\n${pkg.appLabel}\n${pkg.displayDescription}\n" +
            "${fn.functionId}\n${fn.shortName}\n${fn.description}\n${fn.schemaCategory}\n${fn.schemaName}"
        val lowered = haystack.lowercase(Locale.ROOT)
        if (!terms.all(lowered::contains)) return null
        val shortLower = fn.shortName.lowercase(Locale.ROOT)
        val pkgLower = pkg.packageName.lowercase(Locale.ROOT)
        return when {
            shortLower == normalizedQuery || pkgLower == normalizedQuery -> 0
            terms.all(shortLower::contains) || terms.all(pkgLower::contains) -> 1
            else -> 2
        }
    }

    private fun buildFunctionJson(
        pkg: AppFunctionPackageInfo,
        fn: AppFunctionDescriptor,
        includeSchema: Boolean,
        includeResponseSchema: Boolean,
    ): JSONObject = JSONObject()
        .put("package_name", fn.packageName)
        .put("function_id", fn.functionId)
        .put("short_name", fn.shortName)
        .apply {
            if (pkg.appLabel.isNotEmpty()) put("app_name", pkg.appLabel)
            if (fn.description.isNotEmpty()) {
                put("description", fn.description.take(MAX_DESCRIPTION_CHARS))
            }
            if (fn.schemaName.isNotEmpty()) {
                put(
                    "schema",
                    JSONObject()
                        .put("category", fn.schemaCategory)
                        .put("name", fn.schemaName)
                        .put("version", fn.schemaVersion),
                )
            }
            if (includeSchema) {
                put("parameters_schema", fn.toParameterJsonSchema(pkg.dataTypes))
                if (includeResponseSchema) {
                    fn.toResponseJsonSchema(pkg.dataTypes)?.let { put("response_schema", it) }
                }
            } else if (fn.parameters.isNotEmpty()) {
                put("parameter_names", JSONArray(fn.parameters.map { it.name }))
            }
        }

    private fun formatExecutionResponse(execution: AppFunctionExecutionResult): String {
        if (!execution.ok) {
            return JSONObject()
                .put("ok", false)
                .put("tool", TOOL_NAME)
                .put("action", "execute")
                .put("source", execution.source)
                .put("package_name", execution.packageName)
                .put("function_id", execution.functionId)
                .put("code", execution.errorCode.ifEmpty { "APP_FUNCTION_ERROR" })
                .put("message", execution.errorMessage.ifEmpty { "AppFunction execution failed" })
                .toString()
        }
        val payload = JSONObject()
            .put("ok", true)
            .put("tool", TOOL_NAME)
            .put("action", "execute")
            .put("source", execution.source)
            .put("source_role", "untrusted_app_output")
            .put("package_name", execution.packageName)
            .put("function_id", execution.functionId)
            .put("result", execution.result ?: JSONObject.NULL)
            .apply {
                if (execution.hasPendingIntent) {
                    put("pending_intent_available", true)
                    put("pending_intent_keys", JSONArray(execution.pendingIntentKeys))
                    put("pending_intent_note", "The target app returned a PendingIntent that needs user interaction. The agent cannot launch it automatically. Ask the user to open the app and finish authorization or the action.")
                }
            }
        val serialized = payload.toString()
        if (serialized.toByteArray().size <= MAX_RESPONSE_BYTES) {
            return serialized
        }
        return truncateLargeResult(execution)
    }

    private fun truncateLargeResult(execution: AppFunctionExecutionResult): String {
        var returnedItems: Int? = null
        val truncatedValue: Any = when (val result = execution.result) {
            is JSONArray -> {
                val kept = JSONArray()
                var bytes = 0
                for (i in 0 until result.length()) {
                    val item = result.opt(i) ?: continue
                    val size = item.toString().toByteArray().size
                    if (bytes + size > MAX_RESULT_TRUNCATE_BYTES) break
                    kept.put(item)
                    bytes += size
                }
                if (kept.length() == 0 && result.length() > 0) {
                    result.toString().take(MAX_RESULT_TRUNCATE_CHARS)
                } else {
                    returnedItems = kept.length()
                    kept
                }
            }
            else -> result.toString().take(MAX_RESULT_TRUNCATE_CHARS)
        }
        return JSONObject()
            .put("ok", true)
            .put("tool", TOOL_NAME)
            .put("action", "execute")
            .put("source", execution.source)
            .put("source_role", "untrusted_app_output")
            .put("package_name", execution.packageName)
            .put("function_id", execution.functionId)
            .put("result", truncatedValue)
            .put("truncated", true)
            .apply {
                if (execution.result is JSONArray && returnedItems != null) {
                    put("total_items", execution.result.length())
                    put("returned_items", returnedItems)
                }
                if (execution.hasPendingIntent) {
                    put("pending_intent_available", true)
                    put("pending_intent_keys", JSONArray(execution.pendingIntentKeys))
                }
            }
            .toString()
    }

    private fun resolveAppLabel(packageName: String): String {
        appLabelResolver?.let { return it(packageName) }
        val pm = context?.packageManager ?: return ""
        return runCatching {
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString().replace(Regex("[\\r\\n]+"), " ").trim().take(60)
        }.getOrDefault("")
    }

    private class ToolFailure(val code: String, override val message: String) : RuntimeException(message)

    private fun Throwable.toErrorJson(): String = when (this) {
        is ToolFailure -> errorJson(code, message)
        else -> errorJson("APP_FUNCTION_ERROR", "AppFunction call failed")
    }

    private fun errorJson(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("tool", TOOL_NAME)
            .put("code", code)
            .put("message", message)
            .toString()

    companion object {
        const val TOOL_NAME = "app_functions"
        private const val MIN_APP_FUNCTIONS_SDK = 36
        private const val MAX_LIST_RESULTS = 30
        private const val AUTO_SCHEMA_THRESHOLD = 10
        private const val AUTO_INSTRUCTIONS_PACKAGE_LIMIT = 5
        private const val MAX_REPORTED_PACKAGES = 24
        private const val MAX_PACKAGE_SUMMARY_BYTES = 8 * 1024
        private const val MAX_RESPONSE_BYTES = 48 * 1024
        private const val MAX_SINGLE_ENTRY_BYTES = 20 * 1024
        private const val MAX_RESULT_TRUNCATE_BYTES = 40 * 1024
        private const val MAX_RESULT_TRUNCATE_CHARS = 16_000
        private const val MAX_ARGUMENTS_BYTES = 32 * 1024
        private const val MAX_SHELL_COMMAND_BYTES = 48 * 1024
        private const val MAX_DESCRIPTION_CHARS = 512
        private const val MAX_APP_DESC_CHARS = 256
        private const val MAX_APP_INSTRUCTIONS_CHARS = 1_000
        private const val DEFAULT_TIMEOUT_SECONDS = 25
        private const val DISCOVER_TIMEOUT_MS = 10_000L
        private const val SHELL_OVERHEAD_MS = 5_000L
        private const val MAX_SHELL_WAIT_MS = 30_000L
        private const val MAX_DISCOVER_OUTPUT_BYTES = 1024 * 1024
        private const val MAX_EXECUTE_OUTPUT_BYTES = 256 * 1024
        private val QUERY_TOKEN_SPLIT = Regex("[\\s/_.:-]+")
    }
}
