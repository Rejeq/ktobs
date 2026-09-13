package com.rejeq.ktobs

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Execution mode of a request batch (field `executionType` of the op-8
 * envelope).
 *
 * Quirks verified against obs-websocket:
 * - [Parallel] appends results in *completion* order, not request order.
 * - [Parallel] silently ignores `haltOnFailure` (the halt check exists only
 *   in the serial execution paths).
 * - [Parallel] is rejected by the server with a connection close on machines
 *   with fewer than 2 cores.
 *
 * @property value The numeric value sent on the wire
 */
@Serializable(with = RequestBatchExecutionTypeSerializer::class)
enum class RequestBatchExecutionType(
    val value: Int,
) {
    /**
     * Requests are executed serially, in the order they appear in the batch,
     * immediately.
     */
    SerialRealtime(0),

    /**
     * Requests are executed serially, in order, in sync
     * with the graphics thread.
     *
     * Its per-frame callback drains the whole queue each tick and only pauses
     * on a Sleep request (see
     * [sleepFrames][com.rejeq.ktobs.request.general.sleepFrames]).
     */
    SerialFrame(1),

    /**
     * Requests are executed in parallel on a thread pool. Results arrive in
     * completion order, `haltOnFailure` is ignored by the server, and the
     * server closes the connection if the machine has fewer than 2 cores.
     */
    Parallel(2),
}

/**
 * Serializes [RequestBatchExecutionType] as its numeric protocol value
 * (see [RequestBatchExecutionType.value]), not as the enum name.
 */
internal object RequestBatchExecutionTypeSerializer :
    KSerializer<RequestBatchExecutionType> {
    override val descriptor =
        PrimitiveSerialDescriptor(
            "RequestBatchExecutionType",
            PrimitiveKind.INT,
        )

    override fun serialize(
        encoder: Encoder,
        value: RequestBatchExecutionType,
    ) {
        encoder.encodeInt(value.value)
    }

    override fun deserialize(decoder: Decoder): RequestBatchExecutionType {
        val value = decoder.decodeInt()

        return RequestBatchExecutionType.entries.firstOrNull {
            it.value == value
        } ?: throw SerializationException(
            "Unknown request batch execution type: $value",
        )
    }
}
