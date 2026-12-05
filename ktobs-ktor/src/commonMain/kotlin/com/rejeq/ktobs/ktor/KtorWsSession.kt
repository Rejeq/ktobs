package com.rejeq.ktobs.ktor

import com.rejeq.ktobs.ObsCloseReason
import com.rejeq.ktobs.ObsMessage
import com.rejeq.ktobs.ObsSession
import com.rejeq.ktobs.OpCode
import com.rejeq.ktobs.ReceivedUnexpectedOpCode
import com.rejeq.ktobs.ReceivedUnexpectedUuid
import com.rejeq.ktobs.WsSession
import com.rejeq.ktobs.receiveOpCode
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Ktor-based implementation of [WsSession] interface.
 * Wraps a Ktor WebSocket session to provide OBS WebSocket protocol support.
 *
 * @property ws The underlying Ktor WebSocket session
 * @property codec The wire codec used to encode and decode messages
 */
class KtorWsSession(
    val ws: DefaultClientWebSocketSession,
    private val codec: ObsWireCodec,
) : WsSession {
    override val json: Json get() = codec.json
    override suspend fun receiveMessage(): ObsMessage =
        codec.decode(ws.incoming.receive())

    override suspend fun sendMessage(msg: ObsMessage) {
        ws.outgoing.send(codec.encode(msg))
    }

    @OptIn(DelicateCoroutinesApi::class)
    override suspend fun getCloseReason(): ObsCloseReason? {
        // `incoming` may close just before `closeReason` completes during the
        // close handshake; in that window, await the real close code.
        if (ws.incoming.isClosedForReceive || ws.closeReason.isCompleted) {
            return ws.closeReason.await()?.let { reason ->
                ObsCloseReason(reason.code, reason.message)
            }
        }

        return null
    }

    /** Closes OBS session */
    suspend fun close(
        reason: CloseReason = CloseReason(CloseReason.Codes.NORMAL, ""),
    ) {
        ws.close(reason)
    }
}

/**
 * Runs a message receiver loop for an OBS session.
 * Continuously receives messages and routes them through the session's message
 * handler until the connection is closed. When connection is closed it cancel
 * any pending request
 *
 * This implementation will silently ignore some non-critical errors,
 */
suspend fun runDefaultReceiver(session: ObsSession): Unit =
    try {
        while (true) {
            val msg =
                try {
                    session.ws.receiveOpCode<OpCode>()
                } catch (_: SerializationException) {
                    continue
                }

            try {
                session.onReceiveMessage(msg)
            } catch (_: ReceivedUnexpectedOpCode) {
            } catch (_: ReceivedUnexpectedUuid) {
            }
        }
    } catch (_: ClosedReceiveChannelException) {
        // Normal connection close
    } finally {
        session.cancelAllUuids(
            CancellationException("Session receiver was closed"),
        )
    }
