package com.rejeq.ktobs

import com.rejeq.ktobs.ktor.JsonWireCodec
import com.rejeq.ktobs.ktor.ObsSessionBuilder
import com.rejeq.ktobs.ktor.ObsWireCodec
import com.rejeq.ktobs.request.general.getVersion
import io.ktor.client.plugins.websocket.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals

fun runObsTest(
    subs: ObsEventSubs = ObsEventSubs.None,
    eventHandler: ObsEventHandler? = null,
    codec: ObsWireCodec = JsonWireCodec(),
    setup: suspend (ObsSession).() -> Unit = {},
    cleanup: suspend (ObsSession).() -> Unit = {},
    test: suspend (ObsSession).() -> Unit,
) {
    runTest {
        val client =
            httpClient {
                install(WebSockets) {
                    pingIntervalMillis = 20_000
                }
            }

        try {
            val session =
                ObsSessionBuilder(client).apply {
                    host = "127.0.0.1"
                    port = 4455
                    password = "12345678"
                    eventSubs = subs
                    onEvent = eventHandler
                    this.codec = codec
                }

            session.connect {
                var testFailure: Throwable? = null
                var cleanupFailure: Throwable? = null
                try {
                    setup()
                    test()
                } catch (e: Throwable) {
                    testFailure = e
                    throw e
                } finally {
                    println("Clean up started")
                    try {
                        cleanup()
                    } catch (e: Throwable) {
                        // Do not mask the original failure with a cleanup
                        // error.
                        if (testFailure != null) {
                            println("Cleanup failed: ${e.message}")
                            println(e.stackTraceToString())
                        } else {
                            cleanupFailure = e
                        }
                    }
                }
                cleanupFailure?.let { throw it }
            }
        } finally {
            client.close()
        }
    }
}

suspend fun tryObsRequest(block: suspend () -> Unit) =
    try {
        block()
    } catch (e: ObsRequestException) {
        println("Ignoring: $e")
    }

inline fun requestCanFailWith(
    code: RequestCode,
    block: () -> Unit,
) {
    try {
        block()
    } catch (e: ObsRequestException) {
        assertEquals(
            e.code,
            code,
            "Request must fail with '$code' code, but got: $e",
        )
    }
}

/**
 * Polls [block] until it returns true or [timeoutMillis] elapses.
 *
 * Runs on [Dispatchers.Default] so the timeout and the interval use real
 * time even when called from `runTest`, whose virtual clock would otherwise
 * skip the delay.
 */
suspend fun waitUntil(
    timeoutMillis: Long = 10_000,
    intervalMillis: Long = 25,
    block: suspend () -> Boolean,
) = withContext(Dispatchers.Default) {
    withTimeout(timeoutMillis) {
        while (!block()) {
            delay(intervalMillis)
        }
    }
}

suspend fun ObsSession.isVersionSupported(version: String): Boolean {
    val wsVersion = getObsWsVersion()
    val supported = isVersionGreater(wsVersion, version)
    println("isVersionSupported($version) -> $supported")

    return supported
}

private fun isVersionGreater(
    version1: String,
    version2: String,
): Boolean {
    val v1Parts = version1.split(".").map { it.toIntOrNull() ?: 0 }
    val v2Parts = version2.split(".").map { it.toIntOrNull() ?: 0 }

    for (i in 0 until maxOf(v1Parts.size, v2Parts.size)) {
        val part1 = v1Parts.getOrElse(i) { 0 }
        val part2 = v2Parts.getOrElse(i) { 0 }

        if (part1 != part2) {
            return part1 > part2
        }
    }

    return false
}

private suspend fun ObsSession.getObsWsVersion(): String {
    if (CACHED_WEBSOCKET_VERSION == null) {
        WEBSCOKET_VERSION_LOCK.withLock {
            if (CACHED_WEBSOCKET_VERSION == null) {
                CACHED_WEBSOCKET_VERSION = getVersion().obsWebSocketVersion
            }
        }
    }

    return CACHED_WEBSOCKET_VERSION!!
}

private val WEBSCOKET_VERSION_LOCK = Mutex()
private var CACHED_WEBSOCKET_VERSION: String? = null
