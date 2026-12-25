package io.github.mangi.eta.agent.tool.chat

import android.content.Context
import android.net.Uri
import io.github.mangi.eta.agent.device.BoundedFileCopy
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.media.ModelImageBudget
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import org.json.JSONObject

/** 读取用户已明确指定的单张图片，流式采样并按当前渠道预算编码后作为临时视觉附件交给模型。 */
internal class AgentImageTools internal constructor(
    private val context: Context,
    private val executeRoot: (String) -> BoundedRootCommandExecutor.Result,
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    private val imageBudgetProvider: () -> ModelImageBudget = { ModelImageBudget.DEFAULT },
    private val availableWriteAllowance: (File) -> Long? = { BoundedFileCopy.availableWriteAllowance(it) },
) {
    constructor(
        context: Context,
        root: BoundedRootCommandExecutor,
        rootAvailable: () -> Boolean = { RootAccess.isGranted },
        imageBudgetProvider: () -> ModelImageBudget = { ModelImageBudget.DEFAULT },
    ) : this(
        context = context,
        executeRoot = { command ->
            root.execute(
                command = command,
                timeoutMillis = READ_TIMEOUT_MS,
                maxOutputBytes = ROOT_COMMAND_MAX_OUTPUT_BYTES,
            )
        },
        rootAvailable = rootAvailable,
        imageBudgetProvider = imageBudgetProvider,
    )

    fun readImage(args: JSONObject): AgentModelClient.ToolResult {
        val source = args.getString("path").removePrefix("file://")
        val sourceKind = when {
            source.startsWith("content://") && !source.contains('\u0000') -> ImageSourceKind.ContentUri
            source.startsWith("/") && !source.contains('\u0000') -> ImageSourceKind.File
            else -> return result(error("IMAGE_PATH_DENIED", "Image path must be an absolute path, file URI, or authorized content URI"))
        }
        val budget = imageBudgetProvider()

        // 应用可直接读取的本地图片零拷贝流式解码，不落地额外副本、不设原图体积上限。
        if (sourceKind == ImageSourceKind.File) {
            val directFile = File(source)
            if (directFile.isFile && directFile.canRead()) {
                val image = AgentImageCodec.fromToolFile(
                    file = directFile,
                    source = "tool_read_image",
                    budget = budget,
                ) ?: return result(error("IMAGE_UNSUPPORTED", "File is not a recognized image"))
                return successResult(source, image)
            }
        }

        val cacheDir = imageCacheDirectory()
        val temporaryFile = runCatching {
            File.createTempFile("eta-read-image-", ".img", cacheDir)
        }.getOrElse {
            return result(error("IMAGE_TEMPORARY_FILE_FAILED", "Unable to create a temporary image file"))
        }
        return try {
            val staged = copyAsApp(source, sourceKind, temporaryFile, cacheDir)
            if (!staged) {
                stageWithRoot(source, sourceKind, temporaryFile, cacheDir)?.let { failure ->
                    return result(failure)
                }
            }
            val image = AgentImageCodec.fromToolFile(
                file = temporaryFile,
                source = "tool_read_image",
                budget = budget,
            ) ?: return result(error("IMAGE_UNSUPPORTED", "File is not a recognized image"))
            successResult(source, image)
        } catch (_: BoundedFileCopy.InsufficientStorageException) {
            result(error("IMAGE_INSUFFICIENT_STORAGE", "Not enough free storage to stage the image"))
        } finally {
            temporaryFile.delete()
        }
    }

    private fun stageWithRoot(
        source: String,
        sourceKind: ImageSourceKind,
        temporaryFile: File,
        cacheDir: File,
    ): String? {
        if (!rootAvailable()) return accessDeniedError()
        val copyAllowance = availableWriteAllowance(cacheDir)
        if (copyAllowance != null && copyAllowance <= 0L) {
            throw BoundedFileCopy.InsufficientStorageException()
        }
        if (sourceKind == ImageSourceKind.File) {
            // Android /system/bin/sh (mksh) 的 [ -le ] 与 $(( )) 均为 32 位有符号整数，
            // 大于 2 GiB 的可用空间或文件大小会回绕，因此仅在 shell 取字节数、在 Kotlin 侧以 64 位 Long 校验。
            val probeResult = executeRoot(imageProbeCommand(source))
            if (!probeResult.ok) return copyFailure(probeResult)
            val sourceBytes = probeResult.stdout.trim().toLongOrNull()
                ?.takeIf { it >= 0L }
                ?: return error("IMAGE_STAGE_FAILED", "Root could not read the image file size")
            if (copyAllowance != null && sourceBytes > copyAllowance) {
                throw BoundedFileCopy.InsufficientStorageException()
            }
        }
        val copyResult = executeRoot(imageCopyCommand(source, sourceKind, temporaryFile, copyAllowance))
        if (isRootAccessFailure(copyResult)) return copyFailure(copyResult)
        if (copyAllowance != null && temporaryFile.length() > copyAllowance) {
            throw BoundedFileCopy.InsufficientStorageException()
        }
        return if (copyResult.ok) null else copyFailure(copyResult)
    }

    private fun successResult(
        source: String,
        image: AgentModelClient.ModelImage,
    ): AgentModelClient.ToolResult = result(
        content = JSONObject()
            .put("ok", true)
            .put("tool", "read_image")
            .put("path", source)
            .put("image_attached", true)
            .toString(),
        images = listOf(image),
    )

    private fun copyAsApp(
        source: String,
        sourceKind: ImageSourceKind,
        destination: File,
        cacheDir: File,
    ): Boolean = try {
        val input = when (sourceKind) {
            ImageSourceKind.File -> File(source).takeIf { it.isFile && it.canRead() }?.inputStream()
            ImageSourceKind.ContentUri -> context.contentResolver.openInputStream(Uri.parse(source))
        }
        if (input == null) {
            false
        } else {
            val declaredBytes = if (sourceKind == ImageSourceKind.File) File(source).length() else -1L
            input.use { sourceStream ->
                destination.outputStream().use { target ->
                    BoundedFileCopy.copyWithStorageReserve(
                        input = sourceStream,
                        output = target,
                        targetDirectory = cacheDir,
                        declaredBytes = declaredBytes,
                    )
                }
            }
            true
        }
    } catch (storage: BoundedFileCopy.InsufficientStorageException) {
        throw storage
    } catch (interrupted: InterruptedIOException) {
        throw interrupted
    } catch (_: SecurityException) {
        false
    } catch (_: IOException) {
        false
    }

    internal fun imageProbeCommand(source: String): String {
        val quotedSource = shellQuote(source)
        return "[ -f $quotedSource ] || exit $EXIT_SOURCE_UNAVAILABLE; " +
            "stat -c %s -- $quotedSource || exit $EXIT_STAGE_FAILED"
    }

    internal fun imageCopyCommand(
        source: String,
        sourceKind: ImageSourceKind,
        destination: File,
        maxCopyBytes: Long?,
    ): String = when (sourceKind) {
        ImageSourceKind.File ->
            "cp -- ${shellQuote(source)} ${shellQuote(destination.absolutePath)} || exit $EXIT_STAGE_FAILED"
        ImageSourceKind.ContentUri -> if (maxCopyBytes != null) {
            val readLimit = maxCopyBytes.coerceAtMost(Long.MAX_VALUE - 1L) + 1L
            // pipefail 防止 content read 失败被 head -c 的 0 退出码吞掉；超限时即使上游因 SIGPIPE 退出，
            // Kotlin 侧仍优先按暂存文件长度识别为空间不足。
            "set -o pipefail 2>/dev/null; " +
                "content read --uri ${shellQuote(source)} 2>/dev/null | " +
                "head -c $readLimit > ${shellQuote(destination.absolutePath)} || exit $EXIT_STAGE_FAILED"
        } else {
            "content read --uri ${shellQuote(source)} 2>/dev/null > ${shellQuote(destination.absolutePath)} || exit $EXIT_STAGE_FAILED"
        }
    }

    private fun imageCacheDirectory(): File =
        context.externalCacheDir
            ?.takeIf { it.isDirectory || it.mkdirs() }
            ?: context.cacheDir

    private fun isRootAccessFailure(result: BoundedRootCommandExecutor.Result): Boolean =
        result.errorCode == "ROOT_REQUIRED" || result.errorCode == "ROOT_UNAVAILABLE"

    private fun accessDeniedError(): String =
        error("IMAGE_ACCESS_DENIED", "Eta cannot read this image; import it with the file picker or grant read permission first")

    private fun copyFailure(result: BoundedRootCommandExecutor.Result): String = when {
        isRootAccessFailure(result) -> accessDeniedError()
        result.exitCode == EXIT_SOURCE_UNAVAILABLE ->
            error("IMAGE_SOURCE_UNAVAILABLE", "Image source file does not exist or is not readable")
        result.exitCode == EXIT_STAGE_FAILED ->
            error("IMAGE_STAGE_FAILED", "Root could not copy the image into Eta temporary cache")
        result.timedOut ->
            error("IMAGE_STAGE_TIMEOUT", "Timed out reading the image")
        else ->
            error("IMAGE_UNAVAILABLE", "Failed to read the image")
    }

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private fun result(
        content: String,
        images: List<AgentModelClient.ModelImage> = emptyList(),
    ) = AgentModelClient.ToolResult(content = content, images = images)

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    internal enum class ImageSourceKind {
        File,
        ContentUri,
    }

    internal companion object {
        const val READ_TIMEOUT_MS = 15_000L
        const val ROOT_COMMAND_MAX_OUTPUT_BYTES = 8 * 1024
        const val EXIT_SOURCE_UNAVAILABLE = 21
        const val EXIT_STAGE_FAILED = 23
    }
}
