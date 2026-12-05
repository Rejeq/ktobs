@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.rejeq.ktobs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.coroutines.CoroutineContext

/**
 * OBS-free unit tests for the batch flush state machine in
 * [ObsBatchSession]/[BatchWsSession], driving a fake server over the
 * [MockClientWsSession] transport. The quiescence and requestId-correlation
 * behavior is fully covered here; the OBS-backed integration coverage lives
 * in the tests module's `BatchTest`.
 */
class BatchSessionTest {
    @Test
    fun testFlushTwoRequestsFromOneBlock() =
        mockBatchApplication { batcher, session ->
            val first = CompletableDeferred<String>()
            val second = CompletableDeferred<Unit>()

            val server = MockServerWsSession(session)
            val serverJob =
                launch {
                    // First flush: only the block's first request.
                    server.handleBatch(session) { requests ->
                        assertEquals(1, requests.size)
                        listOf(requests[0].okResult(JsonPrimitive("one")))
                    }
                    // Second flush: the request re-enqueued after the first
                    // response — guaranteed by the IN_FLIGHT quiescence wait.
                    server.handleBatch(session) { requests ->
                        assertEquals(1, requests.size)
                        listOf(requests[0].okResult(JsonPrimitive("two")))
                    }
                }

            batcher.batch {
                first.complete(callMethod<String>("GetVersion"))
                second.complete(callUnitMethod("Sleep"))
            }

            assertTrue(batcher.send())
            assertTrue(batcher.send())

            assertEquals("one", first.await())
            second.await()

            serverJob.join()
        }

    @Test
    fun testHaltTruncationFailsUnprocessedRequests() =
        mockBatchApplication { batcher, session ->
            val first = CompletableDeferred<Unit>()
            val failing = CompletableDeferred<ObsRequestException>()
            val halted = CompletableDeferred<ObsRequestHaltedException>()

            val server = MockServerWsSession(session)
            val serverJob =
                launch {
                    server.handleBatch(session) { requests ->
                        assertEquals(3, requests.size)
                        // The server halts on the second request: the failing
                        // request is reported, the third is absent from
                        // results.
                        listOf(
                            requests[0].okResult(),
                            requests[1].failedResult(
                                RequestCode.ResourceAlreadyExists,
                            ),
                        )
                    }
                }

            batcher.batch {
                first.complete(callUnitMethod("CreateScene"))
            }
            batcher.batch {
                try {
                    callUnitMethod("CreateScene")
                } catch (e: ObsRequestException) {
                    failing.complete(e)
                }
            }
            batcher.batch {
                try {
                    callUnitMethod("GetVersion")
                } catch (e: ObsRequestHaltedException) {
                    halted.complete(e)
                }
            }

            assertTrue(batcher.send(haltOnFailure = true))

            first.await()
            assertEquals(
                RequestCode.ResourceAlreadyExists,
                failing.await().code,
            )
            halted.await()

            serverJob.join()
        }

    @Test
    fun testParallelCompletionOrderCorrelation() =
        mockBatchApplication { batcher, session ->
            val results = (1..3).map { CompletableDeferred<String>() }

            val server = MockServerWsSession(session)
            val serverJob =
                launch {
                    server.handleBatch(session) { requests ->
                        assertEquals(3, requests.size)
                        // Parallel results arrive in completion order, here
                        // reversed — correlation by requestId must route
                        // every result to its own request.
                        listOf(
                            requests[2].okResult(JsonPrimitive("c")),
                            requests[1].okResult(JsonPrimitive("b")),
                            requests[0].okResult(JsonPrimitive("a")),
                        )
                    }
                }

            batcher.batch { results[0].complete(callMethod<String>("ReqA")) }
            batcher.batch { results[1].complete(callMethod<String>("ReqB")) }
            batcher.batch { results[2].complete(callMethod<String>("ReqC")) }

            assertTrue(
                batcher.send(
                    executionType = RequestBatchExecutionType.Parallel,
                ),
            )
            assertEquals("a", results[0].await())
            assertEquals("b", results[1].await())
            assertEquals("c", results[2].await())

            serverJob.join()
        }

    @Test
    fun testEmptyFlushSendsNothing() =
        mockBatchApplication { batcher, session ->
            batcher.batch { }

            assertFalse(batcher.send())
            assertTrue(session.clientToServer.isEmpty)
        }

    @Test
    fun testNestedBatchersShareOneQueue() =
        mockBatchApplication { batcher, session ->
            val nested = ObsBatchSession(batcher)
            val outerDone = CompletableDeferred<Unit>()
            val innerDone = CompletableDeferred<Unit>()

            val server = MockServerWsSession(session)
            val serverJob =
                launch {
                    // Requests from both levels flush together.
                    server.handleBatch(session) { requests ->
                        assertEquals(2, requests.size)
                        listOf(
                            requests[0].okResult(),
                            requests[1].okResult(),
                        )
                    }
                }

            batcher.batch { outerDone.complete(callUnitMethod("Outer")) }
            nested.batch { innerDone.complete(callUnitMethod("Inner")) }

            assertTrue(batcher.send())
            outerDone.await()
            innerDone.await()

            // Everything is flushed: a send from the nested level is empty.
            assertFalse(nested.send())

            serverJob.join()
        }

    @Test
    fun testSendInsideBatchBlock() =
        mockBatchApplication { batcher, session ->
            val midFlush = CompletableDeferred<Boolean>()
            val secondDone = CompletableDeferred<Unit>()

            val server = MockServerWsSession(session)
            val serverJob =
                launch {
                    // Flush 1 (outer send): both first requests.
                    server.handleBatch(session) { requests ->
                        assertEquals(2, requests.size)
                        requests.map { it.okResult() }
                    }
                    // Flush 2 (mid-block send): the second block's
                    // re-enqueued request.
                    server.handleBatch(session) { requests ->
                        assertEquals(1, requests.size)
                        requests.map { it.okResult() }
                    }
                    // Flush 3 (outer send): the first block's request
                    // enqueued after its own mid-block flush.
                    server.handleBatch(session) { requests ->
                        assertEquals(1, requests.size)
                        requests.map { it.okResult() }
                    }
                }

            batcher.batch {
                callUnitMethod("First")
                midFlush.complete(batcher.send())
                callUnitMethod("Last")
            }
            batcher.batch {
                callUnitMethod("Second")
                secondDone.complete(callUnitMethod("SecondAgain"))
            }

            assertTrue(batcher.send())
            assertTrue(midFlush.await())
            assertTrue(batcher.send())
            secondDone.await()

            serverJob.join()
        }

    @Test
    fun testCancelledBlockRequestIsDropped() =
        mockBatchApplication { batcher, session ->
            val blockFailure = CompletableDeferred<CancellationException>()

            // Unconfined: the block runs eagerly inside batch(), so its
            // request is queued (and the block suspended pre-flush) before
            // cancel() runs.
            val blockJob: Job = launchUnconfined {
                    batcher.batch {
                        try {
                            callUnitMethod("CreateScene")
                        } catch (e: CancellationException) {
                            blockFailure.complete(e)
                            throw e
                        }
                    }
                }

            blockJob.cancel()

            assertIs<CancellationException>(blockFailure.await())

            // The queued entry of the cancelled block is dropped: the flush
            // finds nothing and nothing ever reaches the server.
            assertFalse(batcher.send())
            assertTrue(session.clientToServer.isEmpty)
        }

    @Test
    fun testDrainQueueDropsRequestsOfInactiveJobs() =
        runTest {
            val state = BatchState()
            val handle = BlockHandle()
            val gate = CompletableDeferred<Unit>()
            val blockJob = launch { gate.await() }
            state.addBlock(handle, blockJob)

            state.enqueue(
                RequestOpCode("Test", "request", JsonPrimitive("data")),
                handle,
            )
            state.markInFlight(handle)
            assertTrue(handle.active)

            // The handle is still tracked (no completion cleanup has run),
            // but the block's job is no longer active: its request must not
            // be flushed anyway.
            blockJob.cancel()

            assertFalse(handle.active)
            assertTrue(state.drainQueue().isEmpty())
        }

    @Test
    fun testBlockCancelledBeforeStartDoesNotWedgeSend() =
        mockBatchApplication { batcher, session ->
            // Park the block coroutine in a dispatcher queue, not started,
            // while its parent job is alive — the exact production window
            // between launch and first execution. BlockParkingDispatcher
            // parks only coroutines carrying BatchBlockKey (i.e. batch block
            // coroutines) and runs everything else inline.
            val parking = BlockParkingDispatcher()
            val gate = CompletableDeferred<Unit>()

            // Runs batch() inline (UNDISPATCHED), so the PENDING handle is
            // registered and the inner block coroutine is parked as a child
            // of this caller's job; the gate keeps the caller alive so that
            // cancelling it cancels the parked block.
            val caller: Job =
                CoroutineScope(parking)
                    .launch(start = CoroutineStart.UNDISPATCHED) {
                        batcher.batch { callUnitMethod("CreateScene") }
                        gate.await()
                    }

            // Guard the premise: the block coroutine really is parked,
            // never started.
            assertTrue(parking.parked.isNotEmpty())

            // Cancel the block's parent before the block coroutine ever
            // runs: its body — and any finally — never executes.
            caller.cancel()

            // A real dispatcher would eventually process its queue, which is
            // what delivers the cancellation into the parked coroutine: the
            // queued start runs, sees the cancelled job, and completes the
            // coroutine without executing its body. Play that role here.
            // (If removal were hooked only to the body's finally, this
            // delivery would leak the PENDING handle and wedge send().)
            while (parking.parked.isNotEmpty()) {
                parking.parked.removeFirst().run()
            }

            // The PENDING handle must be released on Job completion;
            // otherwise quiescence is never satisfied and this send() hangs
            // forever (regression: the leaked handle wedges the batcher).
            // Runs on a real dispatcher so the withTimeout is real-time and
            // the test stays bounded even on the buggy path.
            val flushed =
                withDefaultDispatcher {
                    withTimeout<Boolean>(5_000L) { batcher.send() }
                }
            assertFalse(flushed)
            assertTrue(session.clientToServer.isEmpty)
        }

    @Test
    fun testAbandonedFlushFailsAllWaitersAndRecovers() =
        mockBatchApplication { batcher, session ->
            val failures = (1..2).map { CompletableDeferred<Throwable>() }

            batcher.batch {
                try {
                    callUnitMethod("First")
                    failures[0].complete(IllegalStateException("not halted"))
                } catch (e: ObsRequestHaltedException) {
                    failures[0].complete(e)
                }
            }
            batcher.batch {
                try {
                    callUnitMethod("Second")
                    failures[1].complete(IllegalStateException("not halted"))
                } catch (e: ObsRequestHaltedException) {
                    failures[1].complete(e)
                }
            }

            // No server ever answers the flush: it stays in flight until the
            // caller abandons it with a timeout around the bare send.
            val abandoned =
                try {
                    withTimeout(1_000L) { batcher.send() }
                    false
                } catch (_: TimeoutCancellationException) {
                    true
                }
            assertTrue(abandoned)

            // Every waiter of the abandoned snapshot fails with
            // ObsRequestHaltedException instead of stranding. Real-time bound
            // so the test fails fast (rather than hanging) if a waiter is
            // wrongly left stranded.
            failures.forEach { failure ->
                val cause =
                    withDefaultDispatcher {
                        withTimeout<Throwable>(1_000L) { failure.await() }
                    }
                assertIs<ObsRequestHaltedException>(cause)
            }

            // Drain the op-8 the abandoned flush sent (the server that would
            // have answered it was silent) before the recovery flush, so its
            // handler receives the recovery batch, not the stale one.
            assertEquals(8, session.clientToServer.receive().op)

            // The batcher stays fully usable after abandonment: a fresh
            // flush with a responding server succeeds and resolves new
            // blocks, and the flush mutex/quiescence state recovered.
            val recovered = CompletableDeferred<String>()
            val serverJob =
                launch {
                    val server = MockServerWsSession(session)
                    server.handleBatch(session) { requests ->
                        assertEquals(1, requests.size)
                        listOf(requests[0].okResult(JsonPrimitive("recovered")))
                    }
                }

            batcher.batch {
                recovered.complete(callMethod<String>("Recovered"))
            }
            assertTrue(batcher.send())
            assertEquals("recovered", recovered.await())

            serverJob.join()
        }

    @Test
    fun testPartialDistributionFailsRemainingWaiters() =
        mockBatchApplication { batcher, session ->
            val answered = CompletableDeferred<String>()
            val stranded = CompletableDeferred<Throwable>()

            val serverJob =
                launch {
                    val server = MockServerWsSession(session)
                    server.handleBatch(session) { requests ->
                        assertEquals(2, requests.size)
                        // Answer request A normally; answer B with a non-UUID
                        // requestId, which distribution rejects mid-way
                        // (ReceivedUnexpectedUuid) after A was already
                        // delivered — the flush aborts with a partial
                        // distribution.
                        listOf(
                            requests[0].okResult(JsonPrimitive("a")),
                            RequestResponseOpCode(
                                requestType =
                                    requests[1].jsonObject
                                        .getValue("requestType")
                                        .jsonPrimitive.content,
                                requestId = "not-a-uuid",
                                requestStatus =
                                    RequestStatus(
                                        result = true,
                                        code = RequestCode.Success,
                                    ),
                            ),
                        )
                    }
                }

            batcher.batch {
                answered.complete(callMethod<String>("RequestA"))
            }
            batcher.batch {
                try {
                    callUnitMethod("RequestB")
                    stranded.complete(IllegalStateException("not halted"))
                } catch (e: ObsRequestHaltedException) {
                    stranded.complete(e)
                }
            }

            // Distribution rejects the malformed second result: send() fails
            // loudly, and the cleanup must still fail the un-answered waiter
            // instead of stranding it.
            assertFailsWith<ReceivedUnexpectedUuid> { batcher.send() }

            // The answered request completed normally...
            val answeredValue =
                withDefaultDispatcher {
                    withTimeout<String>(1_000L) { answered.await() }
                }
            assertEquals("a", answeredValue)
            // ...and the un-answered one failed with ObsRequestHaltedException.
            val strandedCause =
                withDefaultDispatcher {
                    withTimeout<Throwable>(1_000L) { stranded.await() }
                }
            assertIs<ObsRequestHaltedException>(strandedCause)

            serverJob.join()
        }

    @Test
    fun testAbandonedFlushWithDeadBlockDoesNotCrash() =
        mockBatchApplication { batcher, session ->
            // A block whose Job is cancelled while its request is in flight:
            // the request is already inside the flush snapshot, but the
            // block's acquireUuid finally removes the store entry without
            // ever completing the deferred. Abandoning the flush must still
            // be able to fail that orphaned waiter (captured from the
            // snapshot) without an unhandled exception and without a hang.
            val blockJob =
                launch { batcher.batch { callUnitMethod("CreateScene") } }
            runCurrent()

            val sendJob = launch { batcher.send() }
            runCurrent()

            // Kill the block while its waiter is in the flush snapshot...
            blockJob.cancel()
            runCurrent()
            runCurrent()

            // ...then abandon the flush: the cleanup fails the orphaned
            // waiter. An unhandled exception would have failed the runTest
            // scope already.
            sendJob.cancel()
            runCurrent()
            runCurrent()

            assertTrue(blockJob.isCompleted)
            assertTrue(sendJob.isCompleted)

            // Exactly one op-8 was sent; nothing else leaked to the wire.
            assertEquals(8, session.clientToServer.receive().op)
            assertTrue(session.clientToServer.isEmpty)
        }

    @Test
    fun testNonBatchResponseOpcodeFailsTyped() =
        mockBatchApplication { batcher, session ->
            val stranded = CompletableDeferred<Throwable>()
            val server = MockServerWsSession(session)

            val serverJob =
                launch {
                    val msg = session.clientToServer.receive()
                    assertEquals(8, msg.op)
                    val envelope =
                        Json.decodeFromJsonElement(
                            JsonObject.serializer(),
                            msg.d,
                        )

                    // An op-7 carrying the BATCH's requestId: it completes
                    // the batch-level deferred with the wrong opcode type.
                    server.sendMessage(
                        RequestResponseOpCode(
                            requestType = "CreateScene",
                            requestId =
                                envelope
                                    .getValue("requestId")
                                    .jsonPrimitive
                                    .content,
                            requestStatus =
                                RequestStatus(
                                    result = true,
                                    code = RequestCode.Success,
                                ),
                        ),
                    )
                }

            batcher.batch {
                try {
                    callUnitMethod("CreateScene")
                    stranded.complete(IllegalStateException("not halted"))
                } catch (e: ObsRequestHaltedException) {
                    stranded.complete(e)
                }
            }

            assertFailsWith<ReceivedUnexpectedOpCode> { batcher.send() }

            // The flush's cleanup still failed its snapshot waiter instead
            // of stranding it.
            assertIs<ObsRequestHaltedException>(
                withDefaultDispatcher {
                    withTimeout<Throwable>(1_000L) { stranded.await() }
                },
            )

            serverJob.join()
        }
}

/**
 * A dispatcher that parks exactly the coroutines it starts while carrying a
 * [BatchBlockKey] — i.e. batch block coroutines — and runs everything else
 * inline. A plain parking dispatcher would park batch() itself too (the
 * caller's context inherits the dispatcher); this one reproduces the
 * production window where a block coroutine sits queued on a real
 * dispatcher, not yet started, when its parent job is cancelled.
 */
private class BlockParkingDispatcher : CoroutineDispatcher() {
    val parked = mutableListOf<Runnable>()

    override fun isDispatchNeeded(context: CoroutineContext): Boolean =
        context[BatchBlockKey] != null

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        parked += block
    }
}

/**
 * Runs [test] over a real [ObsSession]/[ObsBatchSession] pair wired to the
 * mock transport, with a fake receiver pump routing inbound messages (op-9
 * batch responses) into the session.
 */
private fun mockBatchApplication(
    test: suspend TestScope.(
        batcher: ObsBatchSession,
        transport: MockSession,
    ) -> Unit,
) = runTest {
    val transport = MockSession()
    val session = ObsSession(MockClientWsSession(transport))
    val batcher = ObsBatchSession(session)

    val receiver =
        launch {
            while (true) {
                val msg = session.ws.receiveOpCodeBase()
                session.onReceiveMessage(msg)
            }
        }

    try {
        test(this, batcher, transport)
    } finally {
        receiver.cancel()
    }
}

/**
 * Receives one op-8 envelope from the client, decodes it, lets [responder]
 * build the results from the request list, and answers with the op-9
 * response echoing the batch requestId.
 */
private suspend fun MockServerWsSession.handleBatch(
    transport: MockSession,
    responder: (requests: JsonArray) -> List<RequestResponseOpCode>,
) {
    val msg = transport.clientToServer.receive()
    assertEquals(8, msg.op)

    val envelope = Json.decodeFromJsonElement(JsonObject.serializer(), msg.d)
    val results = responder(envelope.getValue("requests").jsonArray)

    sendMessage(
        RequestBatchResponseOpCode(
            requestId = envelope.getValue("requestId").jsonPrimitive.content,
            results = results,
        ),
    )
}

/** Builds a successful response echoing this request's own requestId. */
private fun JsonElement.okResult(
    responseData: JsonElement? = null,
): RequestResponseOpCode =
    RequestResponseOpCode(
        requestType =
            this.jsonObject.getValue("requestType").jsonPrimitive.content,
        requestId =
            this.jsonObject.getValue("requestId").jsonPrimitive.content,
        requestStatus =
            RequestStatus(result = true, code = RequestCode.Success),
        responseData = responseData,
    )

/** Builds a failed response echoing this request's own requestId. */
private fun JsonElement.failedResult(
    code: RequestCode,
): RequestResponseOpCode =
    RequestResponseOpCode(
        requestType =
            this.jsonObject.getValue("requestType").jsonPrimitive.content,
        requestId =
            this.jsonObject.getValue("requestId").jsonPrimitive.content,
        requestStatus = RequestStatus(result = false, code = code),
    )

/**
 * Launches [block] in a scope on an unconfined dispatcher, so the block
 * runs eagerly inside the caller until its first suspension. The dispatcher
 * is a defaulted parameter so the call sites stay explicit about the
 * execution model without hardcoding a dispatcher.
 */
private fun launchUnconfined(
    dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    block: suspend CoroutineScope.() -> Unit,
): Job = CoroutineScope(dispatcher).launch(block = block)

/** Runs [block] on the default dispatcher via [withContext]. */
private suspend fun <T> withDefaultDispatcher(
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    block: suspend CoroutineScope.() -> T,
): T = withContext(dispatcher, block = block)
