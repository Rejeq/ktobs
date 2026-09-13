package com.rejeq.ktobs.ktor

import com.rejeq.ktobs.ObsMessage
import io.ktor.websocket.Frame
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class WireCodecTest {
    private val msg =
        ObsMessage(
            6,
            buildJsonObject {
                put("requestType", "GetVersion")
                putJsonObject("requestData") {
                    put("key", "value")
                }
            },
        )

    @Test
    fun jsonRoundTripsMessages() {
        val codec = JsonWireCodec(Json)

        val frame = codec.encode(msg)
        assertIs<Frame.Text>(frame)

        val decoded = codec.decode(frame)
        assertMessageEquals(msg, decoded)
    }

    @Test
    fun msgPackRoundTripsMessages() {
        val codec = MsgPackWireCodec(Json)

        val frame = codec.encode(msg)
        assertIs<Frame.Binary>(frame)

        val decoded = codec.decode(frame)
        assertMessageEquals(msg, decoded)
    }

    @Test
    fun jsonCodecRejectsBinaryFrames() {
        assertFailsWith<SerializationException> {
            JsonWireCodec(Json).decode(
                Frame.Binary(true, byteArrayOf(0xc0.toByte())),
            )
        }
    }

    @Test
    fun msgPackCodecRejectsTextFrames() {
        assertFailsWith<SerializationException> {
            MsgPackWireCodec(Json).decode(Frame.Text("[]"))
        }
    }

    @Test
    fun wireCodecsUseProtocolSubprotocols() {
        assertEquals("obswebsocket.json", JsonWireCodec(Json).subprotocol)
        assertEquals(
            "obswebsocket.msgpack",
            MsgPackWireCodec(Json).subprotocol,
        )
        assertEquals(false, JsonWireCodec(Json).requiresNegotiation)
        assertEquals(true, MsgPackWireCodec(Json).requiresNegotiation)
    }

    private fun assertMessageEquals(
        expected: ObsMessage,
        actual: ObsMessage,
    ) {
        assertEquals(expected.op, actual.op)
        assertEquals(expected.d, actual.d)
    }
}
