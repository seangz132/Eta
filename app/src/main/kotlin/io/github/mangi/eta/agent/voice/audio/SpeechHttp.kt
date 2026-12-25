package io.github.mangi.eta.agent.voice.audio

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.DoubaoSpeechConfig
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

internal object SpeechHttp {
    val client = AgentHttpClient.client.newBuilder()
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .build()

    fun jsonRequest(url: String, apiKey: String, body: JSONObject): Request.Builder = Request.Builder()
        .url(url).header("Authorization", "Bearer ${apiKey.trim()}")
        .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))

    suspend fun json(request: Request): JSONObject = read(request) { response ->
        val source = response.body.source()
        if (source.request(MAX_JSON_BYTES + 1)) {
            throw SpeechFailure(
                SpeechErrorCode.PROTOCOL,
                AppStrings.get(R.string.voice_i18n_http_response_too_large, "Speech service response is too large"),
            )
        }
        JSONObject(source.readUtf8())
    }

    /** 消费响应的整个周期都在取消回调保护内，避免只取消建连却遗留阻塞读。 */
    suspend fun <T> read(
        request: Request,
        onErrorResponse: ((status: Int, body: String) -> SpeechFailure?)? = null,
        consume: (Response) -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        if (!continuation.isActive) return
                        if (response.code !in 200..299) {
                            val customError = onErrorResponse?.invoke(response.code, readErrorBodySnippet(response))
                            if (customError != null) throw customError
                            checkStatus(response.code)
                        }
                        consume(response)
                    }
                    if (continuation.isActive) continuation.resume(result)
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        })
    }

    /** 仅截取有限长度的错误响应供结构化错误码解析使用，严禁将返回文本原样写入日志或提示。 */
    internal fun readErrorBodySnippet(response: Response): String = runCatching {
        response.peekBody(MAX_ERROR_BODY_BYTES).string()
    }.getOrDefault("")

    fun checkStatus(status: Int) {
        if (status in 200..299) return
        throw when (status) {
            401, 403 -> SpeechFailure(
                SpeechErrorCode.AUTHENTICATION,
                AppStrings.get(R.string.voice_i18n_http_auth_failed, "Speech service authentication failed. Check your credentials and permissions."),
            )
            429 -> SpeechFailure(
                SpeechErrorCode.RATE_LIMITED,
                AppStrings.get(R.string.voice_i18n_http_rate_limited, "Too many requests to the speech service. Please try again later."),
            )
            else -> SpeechFailure(
                SpeechErrorCode.SERVER,
                AppStrings.get(R.string.voice_i18n_http_request_failed, "Speech service request failed (HTTP %1\$d)", status),
            )
        }
    }

    const val MAX_JSON_BYTES = 2L * 1024 * 1024
    const val MAX_ERROR_BODY_BYTES = 8L * 1024
}

internal fun Request.Builder.doubaoHeaders(config: DoubaoSpeechConfig, key: String, resource: String): Request.Builder {
    if (config.legacyAuth) {
        header("X-Api-App-Key", config.appId.trim())
        header("X-Api-Access-Key", key.trim())
    } else header("X-Api-Key", key.trim())
    return header("X-Api-Resource-Id", config.resourceId.trim().ifEmpty { resource })
        .header("X-Api-Request-Id", UUID.randomUUID().toString())
        .header("X-Api-Connect-Id", UUID.randomUUID().toString())
}
