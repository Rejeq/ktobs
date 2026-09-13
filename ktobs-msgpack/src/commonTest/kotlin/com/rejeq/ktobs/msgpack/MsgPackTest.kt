package com.rejeq.ktobs.msgpack

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MsgPackTest {
    @Test
    fun decodesSpecVectors() {
        assertEquals(JsonPrimitive(0L), parseMsgPack(hex("00")))
        assertEquals(JsonPrimitive(127L), parseMsgPack(hex("7f")))
        assertEquals(JsonPrimitive(128L), parseMsgPack(hex("cc80")))
        assertEquals(JsonPrimitive(255L), parseMsgPack(hex("ccff")))
        assertEquals(JsonPrimitive(256L), parseMsgPack(hex("cd0100")))
        assertEquals(JsonPrimitive(65535L), parseMsgPack(hex("cdffff")))
        assertEquals(
            JsonPrimitive(65536L),
            parseMsgPack(hex("ce00010000")),
        )
        assertEquals(
            JsonPrimitive(4294967295L),
            parseMsgPack(hex("ceffffffff")),
        )
        assertEquals(
            JsonPrimitive(4294967296L),
            parseMsgPack(hex("d30000000100000000")),
        )
        assertEquals(JsonPrimitive(-1L), parseMsgPack(hex("ff")))
        assertEquals(JsonPrimitive(-32L), parseMsgPack(hex("e0")))
        assertEquals(JsonPrimitive(-33L), parseMsgPack(hex("d0df")))
        assertEquals(JsonPrimitive(-128L), parseMsgPack(hex("d080")))
        assertEquals(JsonPrimitive(-129L), parseMsgPack(hex("d1ff7f")))
        assertEquals(JsonPrimitive(-32768L), parseMsgPack(hex("d18000")))
        assertEquals(JsonPrimitive(-32769L), parseMsgPack(hex("d2ffff7fff")))
        assertEquals(
            JsonPrimitive(Int.MIN_VALUE.toLong()),
            parseMsgPack(hex("d280000000")),
        )
        assertEquals(
            JsonPrimitive(Long.MAX_VALUE),
            parseMsgPack(hex("d37fffffffffffffff")),
        )
        assertEquals(
            JsonPrimitive(Long.MIN_VALUE),
            parseMsgPack(hex("d38000000000000000")),
        )
        assertEquals(JsonNull, parseMsgPack(hex("c0")))
        assertEquals(JsonPrimitive(false), parseMsgPack(hex("c2")))
        assertEquals(JsonPrimitive(true), parseMsgPack(hex("c3")))
        assertEquals(JsonPrimitive(1.0), parseMsgPack(hex("ca3f800000")))
        assertEquals(
            JsonPrimitive(1.5),
            parseMsgPack(hex("cb3ff8000000000000")),
        )
        assertEquals(
            JsonPrimitive("hello"),
            parseMsgPack(hex("a568656c6c6f")),
        )
        assertEquals(
            JsonArray(listOf(JsonPrimitive(1L), JsonPrimitive(2L))),
            parseMsgPack(hex("920102")),
        )
        assertEquals(
            JsonObject(mapOf("a" to JsonPrimitive(true))),
            parseMsgPack(hex("81a161c3")),
        )
    }

    @Test
    fun decodesExtendedStringAndContainerHeaders() {
        assertEquals(
            JsonPrimitive("a".repeat(32)),
            parseMsgPack(hex("d920") + "a".repeat(32).encodeToByteArray()),
        )
        assertEquals(
            JsonPrimitive("b".repeat(256)),
            parseMsgPack(hex("da0100") + "b".repeat(256).encodeToByteArray()),
        )
        assertEquals(
            JsonArray(List(16) { JsonPrimitive(it.toLong()) }),
            parseMsgPack(
                hex("dc0010") + ByteArray(16) { it.toByte() },
            ),
        )
        assertEquals(map16, parseMsgPack(map16Bytes))
    }

    @Test
    fun rejectsNonJsonTypes() {
        assertFailsWith<SerializationException> { parseMsgPack(hex("c1")) }
        assertFailsWith<SerializationException> {
            parseMsgPack(hex("c401ff"))
        }
        assertFailsWith<SerializationException> {
            parseMsgPack(hex("d40001"))
        }
        assertFailsWith<SerializationException> {
            parseMsgPack(hex("cfffffffffffffffff"))
        }
        assertFailsWith<SerializationException> {
            parseMsgPack(hex("8101c3"))
        }
    }

    @Test
    fun rejectsTruncatedAndTrailingData() {
        assertFailsWith<SerializationException> {
            parseMsgPack(hex("a568"))
        }
        assertFailsWith<SerializationException> {
            parseMsgPack(hex("9201"))
        }
        assertFailsWith<SerializationException> {
            parseMsgPack(hex("c0c0"))
        }
    }

    @Test
    fun encodesSpecVectors() {
        val longString32 = hex("d920") + "a".repeat(32).encodeToByteArray()
        val longString256 =
            hex("da0100") + "b".repeat(256).encodeToByteArray()
        val vectors =
            listOf<Pair<JsonElement, ByteArray>>(
                JsonPrimitive(0L) to hex("00"),
                JsonPrimitive(127L) to hex("7f"),
                JsonPrimitive(128L) to hex("cc80"),
                JsonPrimitive(255L) to hex("ccff"),
                JsonPrimitive(256L) to hex("cd0100"),
                JsonPrimitive(65535L) to hex("cdffff"),
                JsonPrimitive(65536L) to hex("ce00010000"),
                JsonPrimitive(4294967295L) to hex("ceffffffff"),
                JsonPrimitive(4294967296L) to hex("d30000000100000000"),
                JsonPrimitive(Long.MAX_VALUE) to hex("d37fffffffffffffff"),
                JsonPrimitive(-1L) to hex("ff"),
                JsonPrimitive(-32L) to hex("e0"),
                JsonPrimitive(-33L) to hex("d0df"),
                JsonPrimitive(-128L) to hex("d080"),
                JsonPrimitive(-129L) to hex("d1ff7f"),
                JsonPrimitive(-32768L) to hex("d18000"),
                JsonPrimitive(-32769L) to hex("d2ffff7fff"),
                JsonPrimitive(Int.MIN_VALUE.toLong()) to hex("d280000000"),
                JsonPrimitive(Long.MIN_VALUE) to hex("d38000000000000000"),
                JsonNull to hex("c0"),
                JsonPrimitive(true) to hex("c3"),
                JsonPrimitive(false) to hex("c2"),
                JsonPrimitive(1.5) to hex("cb3ff8000000000000"),
                JsonPrimitive("hello") to hex("a568656c6c6f"),
                JsonPrimitive("é") to hex("a2c3a9"),
                JsonPrimitive("1") to hex("a131"),
                JsonPrimitive("a".repeat(32)) to longString32,
                JsonPrimitive("b".repeat(256)) to longString256,
                JsonArray(listOf(JsonPrimitive(1L), JsonPrimitive(2L))) to
                    hex("920102"),
                JsonObject(mapOf("a" to JsonPrimitive(true))) to
                    hex("81a161c3"),
            )

        vectors.forEach { (element, bytes) ->
            assertContentEquals(bytes, writeMsgPack(element))
        }
    }

    @Test
    fun encodesExtendedContainerHeaders() {
        assertContentEquals(
            hex("dc0010") + ByteArray(16) { it.toByte() },
            writeMsgPack(JsonArray(List(16) { JsonPrimitive(it.toLong()) })),
        )
        assertContentEquals(map16Bytes, writeMsgPack(map16))
    }

    @Test
    fun roundTripsAllJsonTypes() {
        val element =
            buildJsonObject {
                put("str", "value")
                put("int", 42)
                put("negative", -42)
                put("long", Long.MAX_VALUE)
                put("double", 3.5)
                put("bool", true)
                put("false", false)
                put("null", JsonNull)
                putJsonArray("array") {
                    add(JsonPrimitive(1L))
                    add(JsonPrimitive("two"))
                    add(JsonNull)
                }
                putJsonObject("object") {
                    put("nested", "")
                    putJsonObject("deep") {}
                }
            }

        assertEquals(element, parseMsgPack(writeMsgPack(element)))
    }

    @Test
    fun roundTripsEmptyContainers() {
        val emptyObject = JsonObject(emptyMap())
        val emptyArray = JsonArray(emptyList())

        assertEquals(emptyObject, parseMsgPack(writeMsgPack(emptyObject)))
        assertEquals(emptyArray, parseMsgPack(writeMsgPack(emptyArray)))
    }

    /** Map with 16 single char keys, requiring the `map16` header */
    private val map16 =
        JsonObject(
            ('a'..'p').mapIndexed { i, c ->
                c.toString() to JsonPrimitive(i.toLong())
            }.toMap(),
        )

    private val map16Bytes: ByteArray =
        hex("de0010") +
            ('a'..'p').mapIndexed { i, c ->
                byteArrayOf(
                    0xa1.toByte(),
                    c.code.toByte(),
                    i.toByte(),
                )
            }.fold(ByteArray(0)) { acc, part -> acc + part }

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
