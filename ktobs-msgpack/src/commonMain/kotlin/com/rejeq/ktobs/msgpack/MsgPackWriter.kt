package com.rejeq.ktobs.msgpack

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Growable byte buffer for MsgPack value writing.
 */
internal class ByteWriter {
    private var buffer = ByteArray(256)
    private var pos = 0

    fun writeValue(element: JsonElement) {
        when (element) {
            is JsonNull -> u8(0xc0)
            is JsonArray -> {
                writeHeader(0x90, 0xdc, element.size)
                for (item in element) {
                    writeValue(item)
                }
            }
            is JsonObject -> {
                writeHeader(0x80, 0xde, element.size)
                for ((key, value) in element) {
                    writeString(key)
                    writeValue(value)
                }
            }
            is JsonPrimitive -> writePrimitive(element)
        }
    }

    fun toByteArray(): ByteArray = buffer.copyOf(pos)

    private fun writePrimitive(value: JsonPrimitive) {
        if (value.isString) {
            writeString(value.content)
            return
        }

        when (value.content) {
            "true" -> u8(0xc3)
            "false" -> u8(0xc2)
            else -> writeNumber(value)
        }
    }

    private fun writeNumber(value: JsonPrimitive) {
        val long = value.longOrNull
        if (long != null) {
            writeLong(long)
            return
        }

        val double = value.doubleOrNull
            ?: throw SerializationException(
                "Cannot encode '$value' as a MsgPack number",
            )

        u8(0xcb)
        uint(double.toRawBits(), 8)
    }

    private fun writeLong(value: Long) {
        when (value) {
            in 0..0x7f -> u8(value.toInt())
            in 0x80..0xff -> {
                u8(0xcc)
                uint(value, 1)
            }
            in 0x100..0xffff -> {
                u8(0xcd)
                uint(value, 2)
            }
            in 0x10000..0xffffffffL -> {
                u8(0xce)
                uint(value, 4)
            }
            in 0x100000000..Long.MAX_VALUE -> {
                u8(0xd3)
                uint(value, 8)
            }
            in -32..-1 -> u8(value.toInt() and 0xff)
            in -128..-33 -> {
                u8(0xd0)
                uint(value, 1)
            }
            in -32768..-129 -> {
                u8(0xd1)
                uint(value, 2)
            }
            in Int.MIN_VALUE..-32769 -> {
                u8(0xd2)
                uint(value, 4)
            }
            else -> {
                u8(0xd3)
                uint(value, 8)
            }
        }
    }

    private fun writeString(value: String) {
        val data = value.encodeToByteArray()
        when (data.size) {
            in 0..31 -> u8(0xa0 or data.size)
            in 32..255 -> {
                u8(0xd9)
                uint(data.size.toLong(), 1)
            }
            in 256..65535 -> {
                u8(0xda)
                uint(data.size.toLong(), 2)
            }
            else -> {
                u8(0xdb)
                uint(data.size.toLong(), 4)
            }
        }

        ensure(data.size)
        data.copyInto(buffer, pos)
        pos += data.size
    }

    /** Writes an array or map header for [size] elements */
    private fun writeHeader(fixMarker: Int, extMarker: Int, size: Int) {
        when {
            size < 16 -> u8(fixMarker or size)
            size <= 0xffff -> {
                u8(extMarker)
                uint(size.toLong(), 2)
            }
            else -> {
                u8(extMarker + 1)
                uint(size.toLong(), 4)
            }
        }
    }

    /** Writes [size] bytes of the unsigned big endian [value] */
    private fun uint(value: Long, size: Int) {
        for (i in size - 1 downTo 0) {
            u8((value ushr (i * 8)).toInt() and 0xff)
        }
    }

    private fun u8(value: Int) {
        ensure(1)
        buffer[pos] = value.toByte()
        pos++
    }

    private fun ensure(count: Int) {
        val required = pos + count
        if (required <= buffer.size) {
            return
        }

        var size = buffer.size
        while (size < required) {
            size = size * 2
        }

        buffer = buffer.copyOf(size)
    }
}
