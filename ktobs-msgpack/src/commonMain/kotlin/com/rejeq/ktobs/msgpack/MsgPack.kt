package com.rejeq.ktobs.msgpack

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement

/**
 * Parses a MsgPack value into a [JsonElement] tree.
 *
 * The OBS WebSocket protocol uses MsgPack only as an alternate wire
 * encoding of its JSON data model, so every value must be representable
 * as JSON. The `bin`, `ext` and timestamp types are rejected, as are
 * non-string map keys and `uint64` values exceeding [Long.MAX_VALUE].
 *
 * Integer values decode to `Long` backed primitives and floats to `Double`
 * primitives, regardless of their encoded width.
 *
 * @param data The MsgPack encoded value
 * @return The decoded element tree
 * @throws SerializationException if [data] is not a valid MsgPack value or
 *         contains types not representable as JSON
 */
fun parseMsgPack(data: ByteArray): JsonElement {
    val reader = ByteReader(data)
    val result = reader.readValue()

    if (reader.remaining != 0) {
        throw SerializationException(
            "Unexpected trailing bytes after MsgPack value",
        )
    }

    return result
}

/**
 * Encodes a [JsonElement] tree as a MsgPack value.
 *
 * Booleans, strings, nulls, arrays and objects map directly onto their
 * MsgPack counterparts. Numeric primitives are inspected by their content:
 * integers use the minimal representable MsgPack int type and floats are
 * always encoded as `float64`.
 *
 * @param element The element tree to encode
 * @return The MsgPack encoded value
 * @throws SerializationException if [element] contains a primitive that is
 *         neither a string, boolean nor number
 */
fun writeMsgPack(element: JsonElement): ByteArray {
    val writer = ByteWriter()
    writer.writeValue(element)

    return writer.toByteArray()
}
