package com.rejeq.ktobs.msgpack

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Incremental MsgPack value reader over a byte buffer.
 *
 * All reads are bounds checked and fail with [SerializationException] on
 * truncated or malformed data, so claimed element counts and string
 * lengths can never cause out of memory errors.
 */
internal class ByteReader(
    private val data: ByteArray,
) {
    private var pos: Int = 0

    /** Count of bytes that are not read yet */
    val remaining: Int
        get() = data.size - pos

    fun readValue(): JsonElement =
        when (val marker = u8()) {
            in 0x00..0x7f -> JsonPrimitive(marker.toLong())
            in 0x80..0x8f -> readMap((marker and 0x0f).toLong())
            in 0x90..0x9f -> readArray((marker and 0x0f).toLong())
            in 0xa0..0xbf -> readStr((marker and 0x1f).toLong())
            in 0xe0..0xff -> JsonPrimitive(marker.toByte().toLong())
            else -> readExtended(marker)
        }

    /** Reads a single unsigned byte without the sign bit extension */
    private fun u8(): Int {
        if (pos >= data.size) {
            throw SerializationException("Unexpected end of MsgPack data")
        }

        val result = data[pos].toInt() and 0xff
        pos++
        return result
    }

    /** Reads [size] bytes as an unsigned big endian integer */
    private fun uint(size: Int): Long {
        var result = 0L
        for (shift in (size - 1) * 8 downTo 0 step 8) {
            result = result or (u8().toLong() shl shift)
        }

        return result
    }

    /** Reads the next [count] bytes, checking the buffer bounds first */
    private fun take(count: Long): ByteArray {
        if (count > remaining) {
            throw SerializationException("Unexpected end of MsgPack data")
        }

        val result = data.copyOfRange(pos, pos + count.toInt())
        pos += count.toInt()
        return result
    }

    private fun readExtended(marker: Int): JsonElement =
        when (marker) {
            0xc0 -> JsonNull
            0xc2 -> JsonPrimitive(false)
            0xc3 -> JsonPrimitive(true)
            0xca -> JsonPrimitive(Float.fromBits(uint(4).toInt()).toDouble())
            0xcb -> JsonPrimitive(Double.fromBits(uint(8)))
            in 0xcc..0xd3 -> readNumber(marker)
            in 0xd9..0xdb -> readStr(uint(1 shl (marker - 0xd9)))
            in 0xdc..0xdd -> readArray(uint(2 shl (marker - 0xdc)))
            in 0xde..0xdf -> readMap(uint(2 shl (marker - 0xde)))
            else -> throw SerializationException(
                "Unsupported MsgPack marker 0x${marker.toString(16)}. " +
                    "The bin, ext and timestamp types are not used by the " +
                    "OBS protocol",
            )
        }

    private fun readNumber(marker: Int): JsonElement =
        when (marker) {
            0xcc -> JsonPrimitive(uint(1))
            0xcd -> JsonPrimitive(uint(2))
            0xce -> JsonPrimitive(uint(4))
            0xcf -> readUint64()
            0xd0 -> JsonPrimitive(uint(1).toByte().toLong())
            0xd1 -> JsonPrimitive(uint(2).toShort().toLong())
            0xd2 -> JsonPrimitive(uint(4).toInt().toLong())
            else -> JsonPrimitive(uint(8))
        }

    private fun readUint64(): JsonElement {
        val value = uint(8)
        if (value < 0) {
            throw SerializationException(
                "MsgPack uint64 value exceeds the Long range",
            )
        }

        return JsonPrimitive(value)
    }

    private fun readStr(count: Long): JsonElement =
        JsonPrimitive(take(count).decodeToString())

    private fun readArray(count: Long): JsonElement {
        val items = ArrayList<JsonElement>()
        var i = 0L
        while (i < count) {
            items.add(readValue())
            i++
        }

        return JsonArray(items)
    }

    private fun readMap(count: Long): JsonElement {
        val content = LinkedHashMap<String, JsonElement>()
        var i = 0L
        while (i < count) {
            val key = readValue()
            if (key !is JsonPrimitive || key is JsonNull || !key.isString) {
                throw SerializationException(
                    "MsgPack map key must be a string",
                )
            }

            content[key.content] = readValue()
            i++
        }

        return JsonObject(content)
    }
}
