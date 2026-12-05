package com.rejeq.ktobs

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Tracks one launched batch block through the quiescence state machine.
 *
 * A block is "active" (keeps [BatchWsSession.send] waiting) while it is in
 * one of two states:
 * - `PENDING`: launched, but has not enqueued anything yet. Guards the
 *   pre-start race where `send()` is called before the block coroutine runs.
 * - `IN_FLIGHT`: resumed by result distribution, but has not yet re-enqueued
 *   (and is therefore not visible in the queue) or completed. Guards
 *   sequential `send()` calls from missing re-enqueued requests.
 *
 * A block leaves the active states when it enqueues a request (back to
 * waiting-on-response) and is removed entirely when its coroutine
 * completes.
 *
 * All fields are only touched under the owning [BatchState]'s lock.
 */
internal class BlockHandle {
    /**
     * Job running the block. A handle whose job is no longer active belongs
     * to a dead block: it is excluded from flushes even while its cleanup is
     * still pending.
     */
    internal var job: Job? = null

    internal var pending: Boolean = true

    internal var inFlight: Boolean = false

    /** Whether the job has neither completed nor been cancelled. */
    internal val alive: Boolean
        get() = job?.isActive != false

    internal val active: Boolean
        get() = alive && (pending || inFlight)
}

/**
 * Coroutine context element that attributes outgoing requests to a batch
 * block. Installed on the coroutine launched by [ObsBatchSession.batch];
 * [BatchWsSession.sendMessage] queues only messages sent from a context
 * carrying one of these.
 */
internal class BatchBlockKey(
    val handle: BlockHandle,
) : CoroutineContext.Element {
    override val key: CoroutineContext.Key<*> get() = Key

    companion object Key : CoroutineContext.Key<BatchBlockKey>
}

/**
 * All mutable batching state of a [BatchWsSession]: the request queue, the
 * live block set with its quiescence bookkeeping, and the lock guarding
 * them.
 *
 * One instance backs a whole batch chain: nested batchers constructed over
 * the same parent batcher are two [BatchWsSession] handles over one
 * [BatchState], so requests from both levels flush together.
 */
internal class BatchState {
    private val lock = Mutex()

    /** Pending (RequestOpCode, owning block) pairs, in enqueue order. */
    private val queue = mutableListOf<Pair<RequestOpCode, BlockHandle>>()

    /** Every live block of this batch chain. */
    private val activeBlocks = mutableSetOf<BlockHandle>()

    /**
     * Completion signal for [awaitQuiescence]: completed under [lock] when
     * the last active block deactivates.
     */
    private var quiescenceSignal: CompletableDeferred<Unit>? = null

    /**
     * Queues [request] under its owning block.
     *
     * The block has enqueued: it is no longer PENDING (first enqueue) nor
     * IN_FLIGHT (re-enqueue after being resumed).
     */
    suspend fun enqueue(
        request: RequestOpCode,
        handle: BlockHandle,
    ) {
        lock.withLock {
            queue += request to handle

            handle.pending = false
            handle.inFlight = false
            notifyQuiescence()
        }
    }

    /**
     * Registers a freshly launched block as PENDING and attaches [job], the
     * coroutine that runs it.
     *
     * A job that is already complete is skipped: its completion handler may
     * have run before this call, in which case nothing would ever remove the
     * handle from [activeBlocks]. A lazily started job is not complete yet
     * and is registered normally.
     */
    suspend fun addBlock(handle: BlockHandle, job: Job) {
        lock.withLock {
            if (job.isCompleted) return
            handle.job = job
            activeBlocks += handle
        }
    }

    /** Removes a block whose coroutine has completed (or was cancelled). */
    suspend fun removeBlock(handle: BlockHandle) {
        lock.withLock {
            activeBlocks -= handle
            notifyQuiescence()
        }
    }

    /**
     * Marks the owner of a distributed result as IN_FLIGHT: its deferred was
     * just completed, so the block will resume and may re-enqueue requests
     * that the next snapshot must not miss.
     *
     * No-op if the block is no longer tracked (it completed or was
     * cancelled before its response arrived).
     */
    suspend fun markInFlight(handle: BlockHandle) {
        lock.withLock {
            if (handle in activeBlocks) {
                handle.inFlight = true
            }
        }
    }

    /**
     * Clears the active flags of [handle] if it is still tracked.
     *
     * A block executing send() cannot enqueue anything until send() returns,
     * so waiting for it in quiescence would be waiting for the sender to
     * attend to a state it cannot change.
     * Clearing its pending/in-flight flags is safe: the
     * requests it enqueues after send() returns are caught by the next
     * snapshot, exactly like any other post-send enqueue.
     */
    suspend fun deactivate(handle: BlockHandle) {
        lock.withLock {
            if (handle in activeBlocks) {
                handle.pending = false
                handle.inFlight = false
                notifyQuiescence()
            }
        }
    }

    /**
     * Suspends until no block is PENDING or IN_FLIGHT.
     *
     * A block that is still active when quiescence is observed cannot enqueue
     * anything before the flush's own distribution resumes it (a PENDING
     * block never ran; an IN_FLIGHT block is only resumed by distribution),
     * so the snapshot taken right after the wait is stable with respect to
     * those blocks. A block suspended outside the active states
     * may enqueue at any time; its request lands after the snapshot and waits
     * for the next flush.
     */
    suspend fun awaitQuiescence() {
        while (true) {
            val signal =
                lock.withLock {
                    if (activeBlocks.none { it.active }) {
                        null
                    } else {
                        quiescenceSignal
                            ?: CompletableDeferred<Unit>().also {
                                quiescenceSignal = it
                            }
                    }
                } ?: return

            signal.await()
        }
    }

    /**
     * Takes everything currently queued, dropping entries whose owning block
     * is no longer alive: either its cleanup already ran, or its job is no
     * longer active (completed or cancelling). Those requests were never
     * sent, and flushing them would execute work nobody is waiting for.
     */
    suspend fun drainQueue(): List<Pair<RequestOpCode, BlockHandle>> =
        lock.withLock {
            val snapshot =
                queue.filter { (_, handle) ->
                    handle in activeBlocks && handle.alive
                }
            queue.clear()

            snapshot
        }

    /** Must be called under [lock]. */
    private fun notifyQuiescence() {
        if (activeBlocks.none { it.active }) {
            quiescenceSignal?.let { signal ->
                quiescenceSignal = null
                signal.complete(Unit)
            }
        }
    }
}

/**
 * A queueing [WsSession] that backs [ObsBatchSession].
 *
 * Wraps the *real* parent session's ws. Typed request messages (op 6) sent
 * from batch-block coroutines are queued instead of sent; every other message
 * (the batch envelope, Identify/Reidentify, any parent-session traffic)
 * passes straight through to the real ws.
 *
 * This session is never used for receiving: [receiveMessage] throws.
 *
 * All mutable batch state (queue, block bookkeeping) lives in the single
 * [BatchState] owned by this session, so nested batchers constructed over
 * the same parent batcher are two handles over one state and one queue.
 *
 * @property real The ws of the parent session at construction time
 */
internal class BatchWsSession(
    private val real: WsSession,
    // InjectDispatcher mandates dispatcher injection; UnusedPrivateProperty
    // cannot see the only use (the cleanupScope initializer below), so the
    // rules conflict on detekt 2.0-alpha, suppress until they stop.
    @Suppress("UnusedPrivateProperty")
    private val cleanupDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : WsSession {
    override val json: Json get() = real.json

    internal val state = BatchState()

    /**
     * Executes handle cleanup for blocks whose coroutine ended.
     *
     * Deliberately owned by this session, not by any caller: cleanup must
     * run even when the caller's scope is already gone (the exact case a
     * never-started block's removal is needed for). Cleanup tasks are tiny
     * and rare.
     */
    private val cleanupScope =
        CoroutineScope(cleanupDispatcher + SupervisorJob())

    /**
     * Serializes whole flushes: the entire send() (quiescence -> snapshot ->
     * send -> await -> distribute) runs under this mutex, so concurrent
     * senders never interleave.
     */
    private val sendMutex = Mutex()

    override suspend fun sendMessage(msg: ObsMessage) {
        val handle = coroutineContext[BatchBlockKey]?.handle
        if (handle != null && isRequestOpCode(msg)) {
            val request =
                json.decodeFromJsonElement(
                    RequestOpCode.serializer(),
                    msg.d,
                )

            state.enqueue(request, handle)
        } else {
            real.sendMessage(msg)
        }
    }

    override suspend fun receiveMessage(): ObsMessage =
        error("Batch session does not support receiving")

    override suspend fun getCloseReason(): ObsCloseReason? =
        real.getCloseReason()

    /**
     * Queues [BatchState.removeBlock] on the chain's cleanup scope.
     *
     * Called from a Job-completion handler, which has no suspend context and
     * must not block: the removal is parked on a scope that is independent
     * of every caller Job, so it still runs when the caller's scope is
     * already gone.
     */
    internal fun removeBlockAsync(handle: BlockHandle) {
        cleanupScope.launch { state.removeBlock(handle) }
    }

    /**
     * Deactivates the block that is calling send(), if any.
     *
     * See [BatchState.deactivate] for the rationale: waiting for the calling
     * block in quiescence would be a self-deadlock for `batch { send() }`.
     */
    internal suspend fun deactivateCallingBlock() {
        val handle = coroutineContext[BatchBlockKey]?.handle ?: return
        state.deactivate(handle)
    }

    /**
     * Runs [block] under the flush mutex. Every send() runs its whole body
     * inside this, so concurrent senders serialize; the loser flushes the
     * leftovers (possibly empty -> returns false).
     */
    internal suspend fun <T> withFlush(
        block: suspend BatchWsSession.() -> T,
    ): T = sendMutex.withLock { block() }

    /**
     * Sends the batch envelope (op 8) through the real ws, bypassing the
     * queue: only the typed path is used, so the envelope is serialized from
     * [RequestBatchOpCode] by the standard [sendMessage] machinery.
     */
    internal suspend fun sendBatch(batch: RequestBatchOpCode) =
        sendMessage(batch, RequestBatchOpCode.serializer())

    private fun isRequestOpCode(msg: ObsMessage): Boolean = msg.op == 6
}
