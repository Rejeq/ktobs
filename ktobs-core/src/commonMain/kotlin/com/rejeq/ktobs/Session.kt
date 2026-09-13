package com.rejeq.ktobs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Represents an authenticated session with the OBS WebSocket server.
 * Handles message routing and UUID management for request/response pairs.
 *
 * @property ws The underlying WebSocket session
 * @property onEvent Optional callback for handling incoming events
 */
@OptIn(ExperimentalUuidApi::class)
open class ObsSession internal constructor(
    val ws: WsSession,
    private val onEvent: ObsEventHandler? = null,
) {
    // Retyped from CompletableDeferred<RequestResponseOpCode> so that the
    // same store can hold batch-level deferreds, which complete with a whole
    // RequestBatchResponseOpCode (see ObsBatchSession).
    internal val activeUuids =
        mutableUuidStore<CompletableDeferred<OpCode>>()
    internal val activeUuidLock = Mutex()

    private var identified: CompletableDeferred<Int>? = null

    /**
     * Acquires a unique UUID and executes the provided block with it.
     * Ensures proper cleanup of UUID after block completion. The block runs
     * with this session as receiver, and the uuid is registered in this
     * session's store, see [acquireUuidFor] for the shared implementation.
     *
     * @param block The code block to execute with the acquired UUID and
     *        response handler
     * @return The result of the block execution
     * @throws UnableAcquireUuidException if unable to generate a unique UUID
     */
    open suspend fun <T> acquireUuid(
        block: suspend ObsSession.(
            uuid: Uuid,
            response: Deferred<RequestResponseOpCode>,
        ) -> T,
    ): T = acquireUuidFor(this, activeUuids, activeUuidLock, block)

    /**
     * Reidentifies the session with new event subscriptions.
     *
     * @param subs The new event subscriptions to request
     * @return The negotiated RPC version if reidentification was performed,
     *         null if already in progress
     * @throws Exception if exception is thrown by [WsSession] implementation
     */
    open suspend fun reidentify(subs: ObsEventSubs): Int? {
        if (identified != null) {
            return null
        }

        identified = CompletableDeferred()
        ws.sendMessage(ReidentifyOpCode(subs.value))
        val negotiatedRpcVersion = identified?.await()
        identified = null

        return negotiatedRpcVersion
    }

    /**
     * Cancels all pending request operations by cancelling their associated
     * deferred responses. This is typically called when the session is being
     * terminated or when a critical error occurs.
     *
     * @param e The [CancellationException] that triggered the cancellation.
     *        This exception will be propagated to all pending operations.
     * @throws Nothing This method does not throw exceptions directly, though
     *         the cancellation may trigger exception handlers in coroutines
     *         waiting for responses.
     */
    suspend fun cancelAllUuids(e: CancellationException) =
        activeUuidLock.withLock {
            activeUuids.forEach { it.value.cancel(e) }
        }

    /**
     * Deserializes the [EventOpCode.eventData] into an instance of the
     * specified type [Data].
     *
     * @return The deserialized [Data] object of the expected type.
     * @throws IllegalStateException if [EventOpCode.eventData] is `null`.
     *
     * @see kotlinx.serialization.json.Json.decodeFromJsonElement
     */
    inline fun <reified Data : Any> EventOpCode.get(): Data {
        // Use context parameters in EventOpCode once they become stable.
        checkNotNull(eventData) { "eventData should not be null" }

        return ws.json.decodeFromJsonElement(eventData)
    }

    /**
     * Handles incoming messages from the OBS WebSocket server.
     *
     * Routes messages to appropriate handlers based on their type:
     * - IdentifiedOpCode: Completes the identification process
     * - RequestResponseOpCode: Routes to the corresponding request handler
     * - EventOpCode: Forwards to the event handler if configured
     *
     * @param msg The received OpCode message
     * @throws ReceivedUnexpectedOpCode if an unexpected message type is
     *         received
     * @throws ReceivedUnexpectedUuid if an incorrect uuid that cannot be parsed
     *         is received
     */
    suspend fun onReceiveMessage(msg: OpCode) {
        when (msg) {
            is IdentifiedOpCode -> {
                identified?.complete(msg.negotiatedRpcVersion)
            }
            // Op-7 and op-9 dispatch identically: look up the uuid, complete
            // the deferred. Unknown uuid -> silent drop (existing op-7
            // behavior).
            is RequestResponseOpCode -> {
                completeResponse(msg.requestId, msg)
            }
            is RequestBatchResponseOpCode -> {
                completeResponse(msg.requestId, msg)
            }
            is EventOpCode -> {
                onEvent?.invoke(this, msg)
            }
            else -> {
                // Other OpCodes must be sent from client
                throw ReceivedUnexpectedOpCode(msg)
            }
        }
    }

    private fun completeResponse(
        requestId: String,
        msg: OpCode,
    ) {
        val uuid = tryParseUuid(requestId)
        val response = activeUuids[uuid]
        response?.complete(msg)
    }
}

/**
 * Registers a fresh deferred in [store] under [storeLock], runs [block] with
 * [receiver], the acquired uuid and the deferred (typed as a
 * [RequestResponseOpCode]), and removes the entry afterwards.
 *
 * [receiver] and [store] are separate parameters on purpose: the block's
 * requests must go through the ws of the session the block runs with, while
 * the uuid must live in the store the dispatching pump reads. The two
 * coincide for a plain session; an [ObsBatchSession] runs the block with
 * itself (the queueing ws) but registers into its [ObsBatchSession.root].
 */
@OptIn(ExperimentalUuidApi::class)
internal suspend fun <T> acquireUuidFor(
    receiver: ObsSession,
    store: UuidStore<CompletableDeferred<OpCode>>,
    storeLock: Mutex,
    block: suspend ObsSession.(
        uuid: Uuid,
        response: Deferred<RequestResponseOpCode>,
    ) -> T,
): T {
    val response = CompletableDeferred<OpCode>()

    val uniqueUuid =
        storeLock.withLock {
            store.register(response)
        }

    try {
        @Suppress("UNCHECKED_CAST")
        return receiver.block(
            uniqueUuid,
            response as Deferred<RequestResponseOpCode>,
        )
    } finally {
        // NonCancellable: a cancelled caller must still unregister its uuid.
        // A contended storeLock would otherwise suspend in this finally and
        // rethrow the cancellation, leaking the entry until session close.
        withContext(NonCancellable) {
            storeLock.withLock {
                store.remove(uniqueUuid)
            }
        }
    }
}

@OptIn(ExperimentalUuidApi::class)
private fun tryParseUuid(uuidString: String): Uuid =
    try {
        Uuid.parse(uuidString)
    } catch (e: IllegalArgumentException) {
        throw ReceivedUnexpectedUuid(e)
    }

/**
 * Exception thrown when an unexpected OpCode is received from the server
 *
 * @property op The unexpected OpCode that was received
 */
class ReceivedUnexpectedOpCode(
    op: OpCode,
) : IllegalArgumentException("Received unexpected op code: $op")

/**
 * Exception thrown when an unexpected OpCode is received from the server
 *
 * @property cause The cause of this exception
 */
class ReceivedUnexpectedUuid(
    cause: Exception,
) : IllegalArgumentException(cause)
