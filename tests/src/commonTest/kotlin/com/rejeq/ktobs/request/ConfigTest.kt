package com.rejeq.ktobs.request

import com.rejeq.ktobs.ObsSession
import com.rejeq.ktobs.RequestCode
import com.rejeq.ktobs.isVersionSupported
import com.rejeq.ktobs.model.DataRealm
import com.rejeq.ktobs.request.config.*
import com.rejeq.ktobs.requestCanFailWith
import com.rejeq.ktobs.runObsTest
import com.rejeq.ktobs.tryObsRequest
import com.rejeq.ktobs.waitUntil
import kotlinx.serialization.json.*
import kotlin.test.*

class ConfigTest {
    companion object {
        const val PROFILE_NAME = "config-test-profile"
        const val SCENE_COLLECTION_NAME = "config-test-scene-collection"
    }

    private var oldProfileName: String? = null
    private var oldRecordDir: String? = null

    suspend fun ObsSession.cleanup() {
        oldProfileName?.let {
            tryObsRequest {
                setCurrentProfile(it)
            }
        }

        oldRecordDir?.let {
            tryObsRequest {
                setRecordDirectory(it)
            }
        }

        tryObsRequest {
            removeProfile(PROFILE_NAME)
        }
    }

    @Test
    fun testConfigProfiles() =
        runObsTest(cleanup = { cleanup() }) {
            val profiles = getProfileList()
            oldProfileName = profiles.currentProfileName
            println("Profiles: $profiles")

            // Wait until profile created
            waitUntil {
                val profiles = getProfileList()
                if (profiles.profiles.contains(PROFILE_NAME)) {
                    return@waitUntil true
                }

                println("Creating profile")
                createProfile(PROFILE_NAME)
                return@waitUntil false
            }

            println("Profiles: ${getProfileList()}")

            setCurrentProfile(PROFILE_NAME)

            setProfileParameter(
                category = "Output",
                name = "Mode",
                value = "Simple",
            )

            getProfileParameter(
                category = "Output",
                name = "Mode",
            )
        }

    @Test
    fun testConfigSceneCollections() =
        runObsTest(cleanup = { cleanup() }) {
            val scenes = getSceneCollectionList()
            println("Scene collection: ${scenes.collections}")

            if (!scenes.collections.contains(SCENE_COLLECTION_NAME)) {
                createSceneCollection(SCENE_COLLECTION_NAME)
            }
            setCurrentSceneCollection(SCENE_COLLECTION_NAME)

            val updated = getSceneCollectionList()
            assertTrue(updated.collections.contains(SCENE_COLLECTION_NAME))
        }

    @Test
    fun testConfigPersistentData() =
        runObsTest(cleanup = { cleanup() }) {
            setPersistentData(
                realm = DataRealm.Profile,
                slotName = "test-slot",
                slotValue = JsonPrimitive("test-value"),
            )

            val persistentData =
                getPersistentData(
                    realm = DataRealm.Profile,
                    slotName = "test-slot",
                )
            println("Persistent data: $persistentData")
        }

    @Test
    fun testConfigRecording() =
        runObsTest(cleanup = { cleanup() }) {
            oldRecordDir = getRecordDirectory()

            if (isVersionSupported("5.3.0")) {
                requestCanFailWith(RequestCode.OutputRunning) {
                    setRecordDirectory("test-records")
                }
            }
        }

    @Test
    fun testConfigStreamAndVideo() =
        runObsTest(cleanup = { cleanup() }) {
            val service = getStreamServiceSettings()
            println("service settings: ${service.type} -  ${service.settings}")

            setStreamServiceSettings(
                type = "rtmp_common",
                settings =
                    JsonObject(
                        mapOf(
                            "server" to JsonPrimitive("rtmp://test"),
                            "key" to JsonPrimitive("test-key"),
                        ),
                    ),
            )

            val oldVideoSettings = getVideoSettings()
            println("video settings: $oldVideoSettings")
        }
}
