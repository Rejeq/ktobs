package com.rejeq.ktobs

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * A "batch session" implementing the obs-websocket batched request API.
 *
 * Forked from an existing, already authenticated [ObsSession]; it never
 * reconnects and can be created at any time. Requests issued from [batch]
 * blocks are queued locally instead of being sent, and [send] flushes
 * everything queued so far as one RequestBatch message:
 *
 * ```kotlin
 * session.connect {
 *     val batcher = ObsBatchSession(this)
 *
 *     batcher.batch {
 *         // Runs eagerly until its first request; the request is queued,
 *         // the block pauses until 'batcher.send()' is called.
 *         val scene = getCurrentProgramScene()
 *         println(scene)
 *     }
 *
 *     // Flushes everything queued so far as ONE RequestBatch message.
 *     batcher.send()
 *
 *     // Or run everything queued so far (and re-queued by resumed blocks)
 *     // to completion:
 *     batcher.drain()
 * }
 * ```
 *
 * All mutable batching state lives on the shared internal queueing ws, so
 * nested batchers (`ObsBatchSession(batcher)`) are two handles over one
 * queue: requests from both levels flush together and `send()` works from
 * either level.
 *
 * Events are not part of the batch session: they keep flowing to the parent
 * session's `onEvent` handler exactly as in a plain [ObsSession]. An event
 * caused by a batched request races the batch response the same way it races
 * an individual request today.
 *
 * The enqueue order across *concurrent* blocks is nondeterministic; users
 * who need a strict order use one block or staged sends.
 *
 * @property parent The session this batcher is forked from. May be another
 *           [ObsBatchSession]; the underlying queue/ws is then shared.
 */
@OptIn(ExperimentalUuidApi::class)
class ObsBatchSession(
    parent: ObsSession,
) : ObsSession(
        (parent as? ObsBatchSession)?.ws ?: BatchWsSession(parent.ws),
    ) {
    /**
     * The outermost real session of this batch chain: the one whose receiver
     * pump reads the socket and whose uuid store serves every request of the
     * chain. Chains: `ObsBatchSession(batcher)` -> `parent.root`.
     */
    internal val root: ObsSession =
        (parent as? ObsBatchSession)?.root ?: parent

    private val batchWs: BatchWsSession
        get() = ws as BatchWsSession

    /**
     * Launches a batch block.
     *
     * Returns immediately (fire-and-forget): the block runs eagerly in a
     * child of the caller's Job until its first request, which is then
     * guaranteed queued before any subsequent [send]. The pre-start race
     * ("send() before the block enqueued") is handled by [send]'s quiescence
     * wait, not by this function.
     *
     * [send] waits until every live block has either enqueued its next
     * request or completed. So a block that suspends on anything other than
     * a request (a `delay`, an event, a long computation) makes every
     * subsequent [send]/[drain] of the chain wait for it.
     * Keep such waits outside the blocks.
     *
     * To bound a batch's duration, wrap the WHOLE lifecycle (the [batch]
     * blocks plus their [send]/[drain]) in `withTimeout`. A timeout around
     * a bare [send] has a twist: it abandons that flush (the snapshot's
     * un-answered requests fail with [ObsRequestHaltedException] instead of
     * being stranded, see [send]), the owning blocks then throw it, and
     * because a block is a child of the caller's Job, that failure cancels
     * the caller's Job a moment later.
     * Wrapping the whole lifecycle cancels the blocks together with the send,
     * which is the clean way to bound a hung batch.
     *
     * An exception thrown inside the block cancels the caller's Job (no
     * isolation), like any structured-concurrency child. A forgotten [send]
     * leaves blocks suspended until the caller's scope ends.
     */
    suspend fun batch(block: suspend ObsBatchSession.() -> Unit) {
        val handle = BlockHandle()
        batchWs.state.addBlock(handle)

        val batcher = this
        val job =
            CoroutineScope(coroutineContext + BatchBlockKey(handle))
                .launch {
                    try {
                        batcher.block()
                    } finally {
                        batchWs.state.removeBlock(handle)
                    }
                }

        // A coroutine cancelled before its first dispatch never runs its
        // body, so the finally above leaks the PENDING handle
        // and wedges every later `send()` into a permanent quiescence hang.
        // invokeOnCompletion fires even when the body never started;
        // A block whose body did run is removed twice, the second removal
        // is a harmless no-op.
        job.invokeOnCompletion { batchWs.removeBlockAsync(handle) }
    }

    /**
     * Flushes everything queued so far as ONE RequestBatch message and waits
     * for the batch to complete server-side.
     *
     * Deterministic under sequential sends: each call first waits until every
     * block resumed by the previous flush has re-enqueued its next request or
     * completed, then snapshots the queue. It does *not* join batch blocks:
     * a block may re-enqueue after the flush, and its request then waits for
     * the next [send] or [drain].
     *
     * Concurrent [send] calls serialize; the loser flushes the leftovers
     * and returns `false` if it found nothing.
     *
     * Abandoning a flush mid-flight fails the snapshot's requests
     * that have not been answered yet with [ObsRequestHaltedException],
     * so nothing strands.
     * The owning blocks then throw [ObsRequestHaltedException]; because
     * blocks are children of the caller's Job, that failure cancels the
     * caller's Job (no isolation) unless a block catches it.
     *
     * @param haltOnFailure If true, the server stops executing the batch at
     *        the first failed request. The failing request is reported
     *        normally ([ObsRequestException]); every subsequent request is
     *        failed client-side with [ObsRequestHaltedException]. Ignored by
     *        the server under [RequestBatchExecutionType.Parallel].
     * @param executionType How the server executes the batch; see
     *        [RequestBatchExecutionType] for the per-mode quirks.
     * @return Whether anything was flushed (false for an empty queue, in
     *         which case no message is sent)
     */
    suspend fun send(
        haltOnFailure: Boolean = false,
        executionType: RequestBatchExecutionType =
            RequestBatchExecutionType.SerialRealtime,
    ): Boolean {
        // A block calling send() cannot enqueue anything until this send()
        // returns, so waiting for it in quiescence would be a self-deadlock
        // (or a deadlock with a concurrent outer flush holding the mutex).
        // Deactivate it BEFORE taking the flush mutex, so concurrent senders
        // never wait on it. Its own send() is the flush boundary for its own
        // requests: anything it enqueues afterwards waits for the next
        // send/drain.
        batchWs.deactivateCallingBlock()

        return batchWs.withFlush {
            batchWs.state.awaitQuiescence()

            val snapshot = batchWs.state.drainQueue()
            if (snapshot.isEmpty()) {
                return@withFlush false
            }

            // Capture every snapshot waiter up front, so the cleanup below
            // can fail them even if the block's entry has meanwhile been
            // removed from the root's store: a block cancelled while its
            // request is in flight removes the entry (acquireUuid's finally)
            // without ever completing the deferred, and the captured
            // reference is the only remaining handle to it.
            val snapshotWaiters =
                snapshot.map { (request, _) ->
                    request to root.activeUuids[Uuid.parse(request.requestId)]
                }

            // Batch-level entry, registered directly in the root's store,
            // bypassing acquireUuid on purpose (it completes with a whole
            // op-9, breaking the acquireUuid invariant otherwise). Registered
            // inside the try so a cancellation on the store-lock wait still
            // lands in the cleanup and fails this snapshot's waiters.
            val batchDeferred = CompletableDeferred<OpCode>()
            var batchUuid: Uuid? = null

            try {
                val uuid =
                    root.activeUuidLock.withLock {
                        root.activeUuids.register(batchDeferred)
                    }
                batchUuid = uuid

                batchWs.sendBatch(
                    RequestBatchOpCode(
                        requestId = uuid.toString(),
                        haltOnFailure = haltOnFailure,
                        executionType = executionType,
                        requests = snapshot.map { it.first },
                    ),
                )

                val response =
                    batchDeferred.await() as? RequestBatchResponseOpCode
                        ?: error("Unexpected opcode completing a batch entry")

                // Distribute per result by requestId, NEVER by index: with
                // haltOnFailure the results array may be shorter than the
                // requests array, and under Parallel results arrive in
                // completion order.
                val ownersByRequestId =
                    snapshot.associate { (request, handle) ->
                        request.requestId to handle
                    }
                response.results.forEach { result ->
                    ownersByRequestId[result.requestId]?.let {
                        batchWs.state.markInFlight(it)
                    }
                    root.onReceiveMessage(result)
                }

                return@withFlush true
            } finally {
                withContext(NonCancellable) {
                    // Fail every snapshot waiter that is still unresolved:
                    // requests the server never answered (haltOnFailure
                    // truncation, the single NotReady result, a request whose
                    // result was never distributed) and the requests of a
                    // flush abandoned mid-flight (the caller cancelled while
                    // awaiting the response). Answered waiters are already
                    // completed and are left untouched. Without this,
                    // abandonment would strand those waiters until the
                    // session closes.
                    snapshotWaiters.forEach { (request, deferred) ->
                        if (deferred != null && !deferred.isCompleted) {
                            deferred.completeExceptionally(
                                ObsRequestHaltedException(request.requestType),
                            )
                        }
                    }

                    batchUuid?.let { uuid ->
                        root.activeUuidLock.withLock {
                            root.activeUuids.remove(uuid)
                        }
                    }
                }
            }
        }
    }

    /**
     * Repeatedly [send]s until a flush finds an empty queue, running every
     * request queued so far to completion.
     * The safe path when blocks must not be left suspended.
     *
     * @param haltOnFailure See [send]
     * @param executionType See [send]
     */
    suspend fun drain(
        haltOnFailure: Boolean = false,
        executionType: RequestBatchExecutionType =
            RequestBatchExecutionType.SerialRealtime,
    ) {
        while (true) {
            if (!send(haltOnFailure, executionType)) break
        }
    }

    /**
     * Register into the ROOT session's store and execute [block] with THIS
     * batcher as receiver, so `ws.sendMessage` hits the queueing ws.
     * Delegating to [ObsSession.acquireUuid] would run requests against the
     * parent's real ws, bypassing the queue; inheriting it would register
     * into the batcher's own store, which no pump ever dispatches on.
     */
    override suspend fun <T> acquireUuid(
        block: suspend ObsSession.(
            uuid: Uuid,
            response: Deferred<RequestResponseOpCode>,
        ) -> T,
    ): T = acquireUuidFor(this, root.activeUuids, root.activeUuidLock, block)

    /**
     * Delegates to the root session. The receiver pump completes the root's
     * private `identified` field, never the batcher's, so reidentifying the
     * batcher directly would hang.
     */
    override suspend fun reidentify(subs: ObsEventSubs): Int? =
        root.reidentify(subs)
}

/**
 * Exception thrown when a request submitted inside a batch was not processed
 * by the server.
 *
 * This happens when the batch was sent with `haltOnFailure = true` and a
 * preceding request failed (the failing request itself is reported with
 * [ObsRequestException], everything after it is halted), or when the server
 * skipped the request entirely (for example the single `NotReady` result OBS
 * returns for a whole batch when it is not ready).
 *
 * @property type The request type that was halted
 */
class ObsRequestHaltedException(
    val type: String,
) : Exception("Request '$type' in a batch was not processed by the server")
