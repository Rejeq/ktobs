package com.rejeq.ktobs

import com.rejeq.ktobs.event.ui.StudioModeStateChangedEvent
import com.rejeq.ktobs.event.ui.StudioModeStateChangedEventData
import com.rejeq.ktobs.request.general.getVersion
import com.rejeq.ktobs.request.general.sleep
import com.rejeq.ktobs.request.scenes.GetSceneListResponse
import com.rejeq.ktobs.request.scenes.createScene
import com.rejeq.ktobs.request.scenes.getSceneList
import com.rejeq.ktobs.request.scenes.removeScene
import com.rejeq.ktobs.request.ui.getStudioModeEnabled
import com.rejeq.ktobs.request.ui.setStudioModeEnabled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Integration tests for the batched request API ([ObsBatchSession]).
 *
 * Requires a running OBS instance with the obs-websocket server enabled and
 * the password "12345678" (same environment as the other request tests).
 */
class BatchTest {
    companion object {
        const val SCENE_NAME = "Batch Test Scene"
        const val SCENE_NEW_NAME = "Batch Test Scene 2"
        const val PURGE_ATTEMPTS = 5
        const val PURGE_RETRY_DELAY_MS = 100L
    }

    /**
     * Removes every scene carrying a test name, including duplicates left
     * behind by an interrupted earlier run.
     */
    private suspend fun ObsSession.removeTestScenes() {
        val names = setOf(SCENE_NAME, SCENE_NEW_NAME)

        repeat(PURGE_ATTEMPTS) { _ ->
            val leftovers = getSceneList().scenes.filter { it.name in names }
            if (leftovers.isEmpty()) {
                return
            }

            leftovers.forEach { scene ->
                tryObsRequest {
                    val uuid = scene.uuid
                    if (uuid != null) {
                        removeScene(uuid = uuid)
                    } else {
                        removeScene(name = scene.name)
                    }
                }
            }

            // OBS can briefly report a freshly created scene as canvas-less;
            // give it a moment to settle before retrying.
            withDefaultDispatcher {
                delay(PURGE_RETRY_DELAY_MS)
            }
        }

        val leftovers = getSceneList().scenes.filter { it.name in names }
        check(leftovers.isEmpty()) {
            "Test scenes were not removed: ${leftovers.map { it.name }}"
        }
    }

    suspend fun ObsSession.setup() {
        removeTestScenes()
    }

    suspend fun ObsSession.cleanup() {
        removeTestScenes()
    }

    @Test
    fun testBatchRequests() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            val batcher = ObsBatchSession(this)
            val sceneList = CompletableDeferred<GetSceneListResponse>()

            batcher.batch {
                createScene(SCENE_NAME)
                sceneList.complete(getSceneList())
            }

            // Sequential sends are deterministic: the first send flushes the
            // first request of the block, the second send flushes the request
            // re-enqueued when the block resumed.
            assertTrue(batcher.send())
            assertTrue(batcher.send())

            // Serial order is observable: getSceneList was enqueued after
            // createScene and reflects it.
            val scenes = sceneList.await()
            assertTrue(scenes.scenes.any { it.name == SCENE_NAME })
        }

    @Test
    fun testStagedBatches() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            val batcher = ObsBatchSession(this)
            val sceneList = CompletableDeferred<GetSceneListResponse>()

            batcher.batch {
                createScene(SCENE_NAME)
            }
            batcher.batch {
                getSceneList()
                sceneList.complete(getSceneList())
            }

            // First send executes both first requests serially server-side:
            // createScene, then getSceneList — the second block's dependency
            // is satisfied because the batch is the boundary.
            assertTrue(batcher.send())
            // Second send executes the request the second block re-enqueued
            // after its first response.
            assertTrue(batcher.send())

            assertTrue(sceneList.await().scenes.any { it.name == SCENE_NAME })
        }

    @Test
    fun testDrain() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            val batcher = ObsBatchSession(this)
            val firstScene = CompletableDeferred<String?>()
            val secondScene = CompletableDeferred<String?>()

            batcher.batch {
                firstScene.complete(createScene(SCENE_NAME))
            }
            batcher.batch {
                secondScene.complete(createScene(SCENE_NEW_NAME))
            }

            batcher.drain()

            assertNotNull(firstScene.await())
            assertNotNull(secondScene.await())

            // Nothing left: a flush on an empty queue is a no-op.
            assertFalse(batcher.send())
        }

    @Test
    fun testHaltOnFailure() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            val batcher = ObsBatchSession(this)
            val failed = CompletableDeferred<ObsRequestException>()
            val halted = CompletableDeferred<ObsRequestHaltedException>()
            val tailFinished = CompletableDeferred<Unit>()

            batcher.batch {
                createScene(SCENE_NAME)
            }
            batcher.batch {
                try {
                    // Duplicate: guaranteed to fail and halt the batch.
                    createScene(SCENE_NAME)
                } catch (e: ObsRequestException) {
                    failed.complete(e)
                }
            }
            batcher.batch {
                try {
                    getVersion()
                } catch (e: ObsRequestHaltedException) {
                    halted.complete(e)
                }
                tailFinished.complete(Unit)
            }

            assertTrue(batcher.send(haltOnFailure = true))

            // The failing request is reported normally...
            assertEquals(RequestCode.ResourceAlreadyExists, failed.await().code)
            // ...and every request after it was never processed server-side.
            assertIs<ObsRequestHaltedException>(halted.await())
            tailFinished.await()

            // Without haltOnFailure every request gets a real response: the
            // duplicate still fails, but the tail still runs.
            val noHaltBatcher = ObsBatchSession(this)
            val failedNoHalt = CompletableDeferred<ObsRequestException>()
            val tailVersion = CompletableDeferred<String>()

            noHaltBatcher.batch {
                try {
                    createScene(SCENE_NAME)
                } catch (e: ObsRequestException) {
                    failedNoHalt.complete(e)
                }
            }
            noHaltBatcher.batch {
                tailVersion.complete(getVersion().obsWebSocketVersion)
            }
            noHaltBatcher.drain()

            assertEquals(
                RequestCode.ResourceAlreadyExists,
                failedNoHalt.await().code,
            )
            assertTrue(tailVersion.await().isNotEmpty())
        }

    @Test
    fun testBatchExecutionTypes() =
        runObsTest(setup = { setup() }) {
            // SerialFrame: everything succeeds.
            val frameBatcher = ObsBatchSession(this)
            val frameVersions = (1..3).map { CompletableDeferred<String>() }

            frameVersions.forEach { version ->
                frameBatcher.batch {
                    version.complete(getVersion().obsWebSocketVersion)
                }
            }
            assertTrue(
                frameBatcher.send(
                    executionType = RequestBatchExecutionType.SerialFrame,
                ),
            )
            assertTrue(frameVersions.all { it.await().isNotEmpty() })

            // Parallel: needs >= 2 cores (CI machines qualify). Results arrive
            // in completion order and are correlated by requestId.
            val parallelBatcher = ObsBatchSession(this)
            val parallelVersions = (1..3).map { CompletableDeferred<String>() }

            parallelVersions.forEach { version ->
                parallelBatcher.batch {
                    version.complete(getVersion().obsWebSocketVersion)
                }
            }
            assertTrue(
                parallelBatcher.send(
                    executionType = RequestBatchExecutionType.Parallel,
                ),
            )
            assertTrue(parallelVersions.all { it.await().isNotEmpty() })
        }

    @Test
    fun testNestedBlocks() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            val batcher = ObsBatchSession(this)
            val innerVersion = CompletableDeferred<String>()
            val sceneList = CompletableDeferred<GetSceneListResponse>()

            batcher.batch {
                createScene(SCENE_NAME)
                batch {
                    innerVersion.complete(getVersion().obsWebSocketVersion)
                }
                sceneList.complete(getSceneList())
            }

            batcher.drain()

            assertTrue(innerVersion.await().isNotEmpty())
            assertTrue(sceneList.await().scenes.any { it.name == SCENE_NAME })
        }

    @Test
    fun testNestedBatchers() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            val batcher = ObsBatchSession(this)
            val nested = ObsBatchSession(batcher)

            val outerVersion = CompletableDeferred<String>()
            val innerVersion = CompletableDeferred<String>()

            batcher.batch {
                outerVersion.complete(getVersion().obsWebSocketVersion)
            }
            nested.batch {
                innerVersion.complete(getVersion().obsWebSocketVersion)
            }

            // Nested batchers share one queue: a send from either level
            // flushes requests from both.
            assertTrue(batcher.send())
            assertEquals(outerVersion.await(), innerVersion.await())
            assertFalse(nested.send())
        }

    @Test
    fun testSendInsideBatchBlock() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            val batcher = ObsBatchSession(this)
            val midFlushResult = CompletableDeferred<Boolean>()
            val secondRequestResult = CompletableDeferred<String>()
            val finalSceneList = CompletableDeferred<GetSceneListResponse>()

            batcher.batch {
                createScene(SCENE_NAME)
                // Mid-block flush: drives the pipeline from inside a block.
                midFlushResult.complete(batcher.send())
                finalSceneList.complete(getSceneList())
            }
            batcher.batch {
                getVersion()
                secondRequestResult.complete(getVersion().obsVersion)
            }

            // First send: both first requests. The mid-block flush then picks
            // up the second block's re-enqueued request — no deadlock with
            // the outer send that already completed.
            assertTrue(batcher.send())
            assertTrue(midFlushResult.await())
            assertTrue(secondRequestResult.await().isNotEmpty())

            // The first block's request enqueued after its own flush:
            // picked up by the next send.
            assertTrue(batcher.send())
            assertTrue(
                finalSceneList.await().scenes.any { it.name == SCENE_NAME },
            )
        }

    @Test
    fun testEventsDuringBatch() {
        val events = Channel<String>(Channel.UNLIMITED)

        runObsTest(
            // StudioModeStateChanged is a Ui event (eventIntent 1<<10) —
            // General alone would filter it out server-side.
            subs = ObsEventSubs.General + ObsEventSubs.Ui,
            eventHandler = { event ->
                if (event.eventType == StudioModeStateChangedEvent) {
                    events.send(
                        event.get<StudioModeStateChangedEventData>()
                            .studioModeEnabled.toString(),
                    )
                }
            },
            setup = { setup() },
            cleanup = { cleanup() },
        ) {
            val batcher = ObsBatchSession(this)

            // Normalize to a known starting state (studio mode ON) so that
            // every toggle below changes the state and fires exactly one
            // StudioModeStateChanged event. SetStudioModeEnabled to the
            // current state is a server-side no-op that fires no event.
            if (!getStudioModeEnabled()) {
                setStudioModeEnabled(true)
                // Consume the normalization event before the phases below.
                assertEquals("true", events.receive())
            }

            // Phase 1 — batch queued, not yet flushed: a normal request
            // fires an event through the parent session's handler (studio
            // mode is ON from normalization, so this ON->OFF toggle fires).
            setStudioModeEnabled(false)

            // A long-running batch (server-side sleep) opens an in-flight
            // window during which the next event must still arrive. The two
            // requests sit in SEPARATE blocks: a batch block pauses at each
            // request, so a single block could only enqueue the toggle after
            // the sleep response — a second flush. Two blocks enqueue both
            // before the flush, so the toggle executes server-side while the
            // batch is still in flight.
            batcher.batch {
                sleep(1000)
            }
            batcher.batch {
                setStudioModeEnabled(true)
            }

            // Phase 2 — the event fired by the batched request arrives while
            // the batch is in flight.
            assertTrue(batcher.send())

            // Phase 3 — after the flush.
            setStudioModeEnabled(false)

            // None swallowed, none reordered by the op-9 handling.
            val received = (1..3).map { events.receive() }
            assertEquals(listOf("false", "true", "false"), received)
        }
    }

    @Test
    fun testReidentifyDelegation() =
        runObsTest {
            val batcher = ObsBatchSession(this)

            // Must not hang: reidentify delegates to the root session, whose
            // receiver pump completes the identification.
            val version = batcher.reidentify(ObsEventSubs.General)
            assertNotNull(version)

            // A second reidentify also works (the first one completed).
            val secondVersion = batcher.reidentify(ObsEventSubs.None)
            assertNotNull(secondVersion)
        }

    @Test
    fun testBlockCancellation() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            val batcher = ObsBatchSession(this)
            val blockFailure = CompletableDeferred<CancellationException>()

            // Unconfined: the batch block runs eagerly inside batch(), so its
            // request is queued (and the block suspended pre-flush) before
            // cancel() below runs.
            val blockJob =
                launchUnconfined {
                    batcher.batch {
                        try {
                            createScene(SCENE_NAME)
                        } catch (e: CancellationException) {
                            blockFailure.complete(e)
                            throw e
                        }
                    }
                }

            blockJob.cancel()

            // The block fails fast with cancellation...
            assertIs<CancellationException>(blockFailure.await())

            // ...its queued entry is dropped — a flush finds nothing...
            assertFalse(batcher.send())

            // ...and the never-flushed request never executed server-side.
            val scenes = getSceneList()
            assertFalse(scenes.scenes.any { it.name == SCENE_NAME })
        }

    @Test
    fun testAbandonedFlushWhileBatchInFlight() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            val batcher = ObsBatchSession(this)
            val halted = CompletableDeferred<ObsRequestHaltedException>()

            // A long-running batch (server-side sleep) opens an in-flight
            // window: the flush is still executing server-side when it is
            // abandoned. The block catches the halt so the enclosing scope
            // survives the abandonment (see ObsBatchSession.batch/send KDoc
            // for the consequence chain).
            batcher.batch {
                try {
                    sleep(1000)
                } catch (e: ObsRequestHaltedException) {
                    halted.complete(e)
                }
            }

            // Abandon the flush mid-flight with a real-time timeout around a
            // bare send (real-time so the timeout cannot race ahead of the
            // op-8 actually reaching the server). The batch keeps running
            // server-side; its late op-9 is dropped silently when it arrives.
            val abandoned =
                withDefaultDispatcher {
                    try {
                        withTimeout(500L) { batcher.send() }
                        false
                    } catch (_: TimeoutCancellationException) {
                        true
                    }
                }
            assertTrue(abandoned)

            // The snapshot's waiter failed instead of stranding.
            assertIs<ObsRequestHaltedException>(halted.await())

            // Wait out the abandoned batch's server-side sleep (1000ms): its
            // late op-9 arrives while this session is still alive and must be
            // dropped silently as an unknown uuid without disturbing anything.
            withDefaultDispatcher { delay(1200L) }

            // The batcher stays usable: a follow-up batch flushes and
            // succeeds, and the late op-9 of the abandoned batch did not
            // disturb it.
            val version = CompletableDeferred<String>()
            batcher.batch {
                version.complete(getVersion().obsWebSocketVersion)
            }
            assertTrue(batcher.send())
            assertTrue(version.await().isNotEmpty())

            // The parent session is undisturbed by the dropped op-9 either.
            assertTrue(getVersion().obsWebSocketVersion.isNotEmpty())
        }
}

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
