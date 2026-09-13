package com.rejeq.ktobs.request

import com.rejeq.ktobs.ObsSession
import com.rejeq.ktobs.RequestCode
import com.rejeq.ktobs.model.MonitorType
import com.rejeq.ktobs.request.inputs.*
import com.rejeq.ktobs.request.scenes.createScene
import com.rejeq.ktobs.request.scenes.getSceneList
import com.rejeq.ktobs.request.scenes.removeScene
import com.rejeq.ktobs.requestCanFailWith
import com.rejeq.ktobs.runObsTest
import com.rejeq.ktobs.tryObsRequest
import com.rejeq.ktobs.waitUntil
import kotlinx.serialization.json.*
import kotlin.test.*

class InputsTest {
    companion object {
        private const val SCENE_NAME = "input-test-scene"
        private const val SOURCE_NAME = "input-test-source"
        private const val NEW_SOURCE_NAME = "input-renamed-source"
    }

    suspend fun ObsSession.setup() {
        tryObsRequest {
            createScene(SCENE_NAME)

            waitUntil {
                val res = getSceneList()
                val exist = res.scenes.any { it.name == SCENE_NAME }
                println("Im exist: $exist")

                return@waitUntil exist
            }
        }
    }

    suspend fun ObsSession.cleanup() {
        tryObsRequest {
            removeInput(SOURCE_NAME)
        }

        tryObsRequest {
            removeInput(NEW_SOURCE_NAME)
        }

        tryObsRequest {
            removeScene(SCENE_NAME)
        }
    }

    private suspend fun ObsSession.createTestInput() {
        createInput(
            sceneName = SCENE_NAME,
            name = SOURCE_NAME,
            kind = "ffmpeg_source",
        )
    }

    @Test
    fun testInputCreation() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            val inputKinds = getInputKindList()
            println("Available input kinds: $inputKinds")

            val specialInputs = getSpecialInputs()
            println("Special inputs: $specialInputs")

            val defaultSettings =
                getInputDefaultSettings(
                    kind = "ffmpeg_source",
                )
            println("Default settings: $defaultSettings")

            createTestInput()

            val inputs = getInputList()
            assertTrue(inputs.any { it.name == SOURCE_NAME })
        }

    @Test
    fun testInputSettings() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            createTestInput()

            val settings = getInputSettings(SOURCE_NAME).settings
            setInputSettings(
                name = SOURCE_NAME,
                settings = settings,
            )
        }

    @Test
    fun testInputAudio() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            createTestInput()

            setInputMute(
                name = SOURCE_NAME,
                muted = true,
            )
            assertTrue(getInputMute(SOURCE_NAME))

            toggleInputMute(SOURCE_NAME)
            assertFalse(getInputMute(SOURCE_NAME))

            setInputVolume(
                name = SOURCE_NAME,
                mul = 0.5,
            )
            assertEquals(0.5, getInputVolume(SOURCE_NAME).mul)

            setInputAudioBalance(
                name = SOURCE_NAME,
                balance = 0.75,
            )
            assertEquals(0.75, getInputAudioBalance(SOURCE_NAME))

            setInputAudioSyncOffset(
                name = SOURCE_NAME,
                offset = 100,
            )
            assertEquals(100, getInputAudioSyncOffset(SOURCE_NAME))

            setInputAudioMonitorType(
                name = SOURCE_NAME,
                type = MonitorType.MonitorAndOutput,
            )
            assertEquals(
                MonitorType.MonitorAndOutput,
                getInputAudioMonitorType(SOURCE_NAME),
            )

            setInputAudioTracks(
                name = SOURCE_NAME,
                audioTracks =
                    JsonObject(
                        mapOf(
                            "1" to JsonPrimitive(true),
                            "2" to JsonPrimitive(false),
                        ),
                    ),
            )
            val audioTracks = getInputAudioTracks(SOURCE_NAME)
            println("Audio tracks: $audioTracks")
        }

    @Test
    fun testInputProperties() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            createTestInput()

            requestCanFailWith(RequestCode.ResourceNotFound) {
                getInputPropertiesListPropertyItems(
                    inputName = SOURCE_NAME,
                    propertyName = "some_property",
                )
            }

            requestCanFailWith(RequestCode.ResourceNotFound) {
                pressInputPropertiesButton(
                    inputName = SOURCE_NAME,
                    propertyName = "some_button",
                )
            }
        }

    @Test
    fun testInputRename() =
        runObsTest(setup = { setup() }, cleanup = { cleanup() }) {
            createTestInput()

            setInputName(
                inputName = SOURCE_NAME,
                newInputName = NEW_SOURCE_NAME,
            )

            val updatedInputs = getInputList()
            assertTrue(updatedInputs.any { it.name == NEW_SOURCE_NAME })

            removeInput(NEW_SOURCE_NAME)
        }
}
