package io.github.mangi.eta.agent.voice.audio

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import java.io.Closeable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

internal class SpeechSocketFrame(val binary: Boolean, val bytes: ByteArray)

internal class SpeechSocket(
    request: Request,
    private val typed: Boolean = false,
    private val onErrorResponse: ((status: Int, body: String) -> SpeechFailure?)? = null,
) : Closeable {
    private val ready = CompletableDeferred<Unit>()
    val messages = Channel<ByteArray>(32)
    val frames = Channel<SpeechSocketFrame>(32)
    private val socket = SpeechHttp.client.newWebSocket(request, object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) { ready.complete(Unit) }
        override fun onMessage(webSocket: WebSocket, text: String) =
            receive(webSocket, binary = false, text.toByteArray(Charsets.UTF_8))
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) =
            receive(webSocket, binary = true, bytes.toByteArray())
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val failure = response?.let { res ->
                if (res.code in 200..299) {
                    SpeechFailure(
                        SpeechErrorCode.PROTOCOL,
                        AppStrings.get(R.string.voice_i18n_service_unreadable_data, "The speech service returned unreadable data"),
                    )
                } else {
                    onErrorResponse?.invoke(res.code, SpeechHttp.readErrorBodySnippet(res))
                        ?: try { SpeechHttp.checkStatus(res.code); null } catch (error: SpeechFailure) { error }
                }
            } ?: t.speechFailure()
            ready.completeExceptionally(failure)
            messages.close(failure)
            frames.close(failure)
            response?.close()
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
            messages.close()
            frames.close()
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            messages.close()
            frames.close()
        }
    })

    private fun receive(socket: WebSocket, binary: Boolean, bytes: ByteArray) {
        val accepted = if (typed) {
            frames.trySend(SpeechSocketFrame(binary, bytes)).isSuccess
        } else {
            messages.trySend(bytes).isSuccess
        }
        if (bytes.size > SpeechHttp.MAX_JSON_BYTES || !accepted) {
            val failure = SpeechFailure(
                SpeechErrorCode.BACKPRESSURE,
                AppStrings.get(R.string.voice_i18n_socket_receive_backpressure, "Speech data could not be processed in time. Please try again."),
            )
            messages.close(failure)
            frames.close(failure)
            socket.cancel()
        }
    }

    suspend fun awaitReady() = withTimeout(15_000) { ready.await() }
    fun text(value: String) = sent(socket.send(value))
    fun binary(value: ByteArray) = sent(socket.send(value.toByteString()))
    private fun sent(accepted: Boolean) {
        if (!accepted || socket.queueSize() > 256 * 1024) {
            throw SpeechFailure(
                SpeechErrorCode.BACKPRESSURE,
                AppStrings.get(R.string.voice_i18n_socket_send_backpressure, "Network upload fell behind. Check your network and try again."),
            )
        }
    }
    override fun close() {
        socket.cancel()
        ready.cancel()
        messages.cancel()
        frames.cancel()
    }
}
