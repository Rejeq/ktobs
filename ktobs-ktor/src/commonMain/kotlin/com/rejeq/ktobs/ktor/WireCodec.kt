package com.rejeq.ktobs.ktor

import com.rejeq.ktobs.ObsMessage
import com.rejeq.ktobs.msgpack.parseMsgPack
import com.rejeq.ktobs.msgpack.writeMsgPack
import io.ktor.websocket.Frame
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * Encodes and decodes [ObsMessage]s into WebSocket frames.
 *
 * A thin seam for the wire encoding of the OBS WebSocket protocol,
 * allowing alternative encodings (e.g. MsgPack) without changes to the
 * core library. Frame types are enforced per encoding: JSON is exchanged
 * over text frames and MsgPack over binary frames.
 *
 * Decoding failures must be reported with [SerializationException].
 */
interface ObsWireCodec {
    /** The `Sec-WebSocket-Protocol` value to request for this encoding */
    val subprotocol: String

    /** The JSON instance used for message and payload serialization */
    val json: Json

    /**
     * Whether the server must negotiate [subprotocol] before messages can
     * be exchanged.
     *
     * JSON is the protocol default, so servers ignoring subprotocol
     * negotiation still speak it. Other encodings are only active after an
     * explicit negotiation, otherwise frames would be misinterpreted.
     */
    val requiresNegotiation: Boolean
        get() = false

    /**
     * Decodes an incoming WebSocket frame into a raw message
     *
     * @throws SerializationException if the frame type does not match the
     *         encoding or the payload is malformed
     */
    fun decode(frame: Frame): ObsMessage

    /**
     * Encodes a raw message into an outgoing WebSocket frame
     */
    fun encode(msg: ObsMessage): Frame
}

/**
 * The JSON encoding of the OBS WebSocket protocol (`obswebsocket.json`)
 *
 * Messages are exchanged as UTF-8 encoded text frames.
 */
class JsonWireCodec(
    override val json: Json = defaultJson
) : ObsWireCodec {
    override val subprotocol: String = "obswebsocket.json"

    override fun decode(frame: Frame): ObsMessage =
        when (frame) {
            is Frame.Text -> json.decodeFromString(
                ObsMessage.serializer(),
                frame.data.decodeToString(),
            )
            else -> throw SerializationException(
                "Received a non-text frame while using the " +
                    "'$subprotocol' subprotocol",
            )
        }

    override fun encode(msg: ObsMessage): Frame =
        Frame.Text(json.encodeToString(ObsMessage.serializer(), msg))
}

/**
 * The MsgPack encoding of the OBS WebSocket protocol
 * (`obswebsocket.msgpack`)
 *
 * Messages are exchanged as binary frames. Payloads are parsed into
 * [kotlinx.serialization.json.JsonElement] trees, keeping the rest of the
 * library format agnostic.
 *
 * The server must negotiate the [subprotocol] before use, see
 * [requiresNegotiation].
 */
class MsgPackWireCodec(
    override val json: Json = defaultJson,
) : ObsWireCodec {
    override val subprotocol: String = "obswebsocket.msgpack"

    override val requiresNegotiation: Boolean = true

    override fun decode(frame: Frame): ObsMessage =
        when (frame) {
            is Frame.Binary -> json.decodeFromJsonElement(
                ObsMessage.serializer(),
                parseMsgPack(frame.data),
            )
            else -> throw SerializationException(
                "Received a non-binary frame while using the " +
                    "'$subprotocol' subprotocol",
            )
        }

    override fun encode(msg: ObsMessage): Frame =
        Frame.Binary(
            fin = true,
            data = writeMsgPack(
                json.encodeToJsonElement(ObsMessage.serializer(), msg),
            ),
        )
}

private val defaultJson = Json {
    ignoreUnknownKeys = true
}
