package com.rejeq.ktobs

import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.serializer

/**
 * Base interface for all OBS WebSocket operation codes (OpCodes).
 * All message types that can be sent or received must implement this interface.
 */
@Serializable
sealed interface OpCode

/**
 * Represents a raw message exchanged with the OBS WebSocket server.
 *
 * @property op Operation code identifying the message type
 * @property d The message data as a JSON element
 */
@Serializable
class ObsMessage(
    val op: Int,
    val d: JsonElement,
)

/**
 * A batched request ([RequestBatchOpCode]): several requests executed
 * by the server in a single run, flushed by [ObsBatchSession].
 *
 * Sub-requests use the normal [RequestOpCode] shape; their `requestId` is
 * optional for the server, but [ObsBatchSession] always stamps one so
 * results can be correlated by id.
 *
 * @property requestId Unique id echoed back at the top level of the
 *         [RequestBatchResponseOpCode].
 * @property haltOnFailure Whether the server stops executing the batch at
 *         the first failed request (ignored by the server under
 *         [RequestBatchExecutionType.Parallel]).
 * @property executionType How the server executes the batch.
 * @property requests The batched sub-requests, in flush order.
 */
@Serializable
class RequestBatchOpCode(
    val requestId: String,
    val haltOnFailure: Boolean = false,
    val executionType: RequestBatchExecutionType =
        RequestBatchExecutionType.SerialRealtime,
    val requests: List<RequestOpCode> = emptyList(),
) : OpCode

/**
 * Response to a batched request ([RequestBatchOpCode]).
 *
 * @property requestId The batch-level request id sent in the op-8 envelope.
 * @property results Per-request results, in server-defined order.
 */
@Serializable
class RequestBatchResponseOpCode(
    val requestId: String,
    val results: List<RequestResponseOpCode> = emptyList(),
) : OpCode

/**
 * Receives and deserializes an [OpCode] from the WebSocket connection.
 *
 * @return The deserialized operation code of type [T]
 * @throws SerializationException if failed to deserialize the incoming data
 */
suspend inline fun <reified T : OpCode> WsSession.receiveOpCode(): T {
    val data = receiveOpCodeBase()

    return data as? T ?: throw SerializationException(
        "Deserialized data is not of expected type. " +
            "Expected: ${T::class.simpleName}, Got: ${data::class.simpleName}",
    )
}

/**
 * Receives and deserializes a base message from the WebSocket connection.
 *
 * @return The deserialized message as an [OpCode]
 * @throws SerializationException if failed to deserialize the incoming data
 */
suspend fun WsSession.receiveOpCodeBase(): OpCode {
    val msg = receiveMessage()
    val serializer = getSerializer(msg.op)

    try {
        return json.decodeFromJsonElement(serializer, msg.d)
    } catch (e: IllegalArgumentException) {
        throw SerializationException(
            "Failed to decode to specific OpCode",
            e,
        )
    }
}

/**
 * Serializes and sends a message over the WebSocket connection.
 *
 * @param data The message to send
 */
@OptIn(InternalSerializationApi::class)
suspend inline fun <reified T : OpCode> WsSession.sendMessage(data: T) =
    sendMessage(data, T::class.serializer())

/**
 * Serializes and sends a message over the WebSocket connection.
 *
 * @param data The message to send
 */
suspend fun <T : OpCode> WsSession.sendMessage(
    data: T,
    serializer: KSerializer<T>,
) = sendMessage(
    ObsMessage(
        getOpCode(data),
        json.encodeToJsonElement(serializer, data),
    ),
)

/**
 * Gets the appropriate serializer for a given operation code.
 *
 * @param op The operation code to get the serializer for
 * @return The serializer for the specified operation code
 * @throws SerializationException if the operation code is not recognized
 */
fun getSerializer(op: Int): KSerializer<out OpCode> =
    when (op) {
        0 -> HelloOpCode.serializer()
        1 -> IdentifyOpCode.serializer()
        2 -> IdentifiedOpCode.serializer()
        3 -> ReidentifyOpCode.serializer()
        5 -> EventOpCode.serializer()
        6 -> RequestOpCode.serializer()
        7 -> RequestResponseOpCode.serializer()
        8 -> RequestBatchOpCode.serializer()
        9 -> RequestBatchResponseOpCode.serializer()
        else -> {
            throw SerializationException("'$op' OpCode is not expected")
        }
    }

/**
 * Gets the numeric operation code for a given [OpCode] instance.
 *
 * @param data The [OpCode] instance to get the operation code for
 * @return The numeric operation code
 */
fun getOpCode(data: OpCode): Int =
    when (data) {
        is HelloOpCode -> 0
        is IdentifyOpCode -> 1
        is IdentifiedOpCode -> 2
        is ReidentifyOpCode -> 3
        is EventOpCode -> 5
        is RequestOpCode -> 6
        is RequestResponseOpCode -> 7
        is RequestBatchOpCode -> 8
        is RequestBatchResponseOpCode -> 9
    }
