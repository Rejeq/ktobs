package com.rejeq.ktobs.ktor

import com.rejeq.ktobs.ObsAuthException
import com.rejeq.ktobs.ObsEventHandler
import com.rejeq.ktobs.ObsEventSubs
import com.rejeq.ktobs.ObsSession
import com.rejeq.ktobs.authSession
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Builder class for creating and configuring OBS WebSocket sessions using Ktor.
 *
 * @property client The Ktor HTTP client used for WebSocket connections
 */
class ObsSessionBuilder(
    val client: HttpClient,
) {
    /** The hostname of the server */
    var host: String? = null

    /** The port number of server */
    var port: Int? = null

    /** The password for authentication, if required */
    var password: String? = null

    /** Event subscriptions to request during session initialization */
    var eventSubs: ObsEventSubs = ObsEventSubs.None

    /** Callback for handling received events */
    var onEvent: ObsEventHandler? = null

    /** Incoming message handler */
    var receiver: (suspend (ObsSession) -> Unit) = ::runDefaultReceiver

    /**
     * The wire codec used to encode and decode messages.
     *
     * Defaults to [JsonWireCodec], which enables `ignoreUnknownKeys`. Set
     * this to [MsgPackWireCodec] to connect via the `obswebsocket.msgpack`
     * subprotocol, or provide a custom [ObsWireCodec] implementation.
     */
    var codec: ObsWireCodec = JsonWireCodec()

    /**
     * Creates and initializes a new session.
     *
     * @param ctx The coroutine context for running the session
     * @return An authenticated [ObsSession]
     * @throws ObsAuthException if authentication fails
     * @throws ObsNegotiationException if the server does not support the
     *         codec's subprotocol
     * @throws Exception if connection fails
     */
    suspend fun build(
        ctx: CoroutineContext = EmptyCoroutineContext,
    ): ObsSession {
        val wsRaw =
            client.webSocketSession(
                method = HttpMethod.Get,
                host = host,
                port = port,
            ) {
                header(
                    HttpHeaders.SecWebSocketProtocol,
                    codec.subprotocol,
                )
            }

        checkNegotiation(wsRaw, codec)

        val ws = KtorWsSession(wsRaw, codec)
        val session = ws.authSession(password, eventSubs, onEvent)

        CoroutineScope(ctx).launch {
            receiver(session)
        }

        return session
    }

    /**
     * Creates a session and executes the provided block within its scope.
     * The session is automatically closed when the block completes.
     *
     * @param block The code block to execute within the session
     * @throws ObsAuthException if authentication fails
     * @throws ObsNegotiationException if the server does not support the
     *         codec's subprotocol
     * @throws Exception if connection fails
     */
    suspend fun connect(block: suspend ObsSession.() -> Unit) {
        client.webSocket(
            method = HttpMethod.Get,
            host = host,
            port = port,
            request = {
                header(
                    HttpHeaders.SecWebSocketProtocol,
                    codec.subprotocol,
                )
            },
        ) {
            checkNegotiation(this, codec)

            val ws = KtorWsSession(this, codec)
            val session = ws.authSession(password, eventSubs, onEvent)

            launch {
                receiver(session)
            }

            session.block()
        }
    }

    /**
     * Fails fast when the server did not negotiate the subprotocol the
     * codec requires.
     *
     * Servers unaware of an encoding silently ignore the subprotocol
     * header and keep speaking JSON, so a mismatched negotiation must not
     * be discovered through misdecoded frames.
     *
     * @throws ObsNegotiationException if the negotiated subprotocol
     *         differs from the one required by [codec]
     */
    private suspend fun checkNegotiation(
        ws: ClientWebSocketSession,
        codec: ObsWireCodec,
    ) {
        val negotiated =
            ws.call.response.headers[HttpHeaders.SecWebSocketProtocol]
        if (!codec.requiresNegotiation || negotiated == codec.subprotocol) {
            return
        }

        ws.close(
            CloseReason(
                CloseReason.Codes.PROTOCOL_ERROR,
                "Unsupported subprotocol",
            ),
        )
        throw ObsNegotiationException(codec.subprotocol, negotiated)
    }
}

/**
 * Thrown when the server did not negotiate the web socket subprotocol the
 * configured [ObsWireCodec] requires.
 *
 * Servers unaware of an encoding silently ignore the subprotocol header
 * and keep speaking JSON, so a mismatch must not be discovered through
 * misdecoded frames. Callers can catch this type to fall back to a codec
 * the server supports, e.g. [JsonWireCodec].
 *
 * @property expected The subprotocol required by the codec
 * @property negotiated The subprotocol the server agreed on, or `null` if
 *         it did not respond with one
 */
class ObsNegotiationException(
    val expected: String,
    val negotiated: String?,
) : IllegalStateException(
    "Server did not negotiate the '$expected' subprotocol " +
        "(got '${negotiated ?: "none"}'). It likely does not support " +
        "this wire encoding, use a codec the server supports instead",
)
