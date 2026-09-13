package com.rejeq.ktobs

import com.rejeq.ktobs.ktor.MsgPackWireCodec
import com.rejeq.ktobs.request.general.getVersion
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Live smoke test for the MsgPack wire encoding.
 *
 * Proves subprotocol negotiation and binary frame exchange against a real
 * OBS server. Codec correctness itself is covered by unit tests, so this
 * suite stays at one request.
 */
class MsgPackTest {
    @Test
    fun testMsgPackGetVersion() =
        runObsTest(codec = MsgPackWireCodec()) {
            val version = getVersion()
            assertTrue(version.obsWebSocketVersion.isNotBlank())
        }
}
