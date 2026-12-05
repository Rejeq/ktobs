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
    private var oldSceneCollection: String? = null
    private var oldStreamSettings: GetStreamServiceSettingsResponse? = null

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

        oldStreamSettings?.let {
            tryObsRequest {
                setStreamServiceSettings(it.type, it.settings)
            }
        }

        oldSceneCollection?.let {
            tryObsRequest {
                setCurrentSceneCollection(it)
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

            // A stale profile from an interrupted earlier run is fine: the
            // request fails as already-existing and the wait below passes.
            tryObsRequest {
                createProfile(PROFILE_NAME)
            }

            waitUntil {
                PROFILE_NAME in getProfileList().profiles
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
            oldSceneCollection = scenes.currentName
            println("Scene collection: ${scenes.collections}")

            if (!scenes.collections.contains(SCENE_COLLECTION_NAME)) {
                createSceneCollection(SCENE_COLLECTION_NAME)
            }
            setCurrentSceneCollection(SCENE_COLLECTION_NAME)

            val updated = getSceneCollectionList()
            assertEquals(SCENE_COLLECTION_NAME, updated.currentName)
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
            oldStreamSettings = service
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
