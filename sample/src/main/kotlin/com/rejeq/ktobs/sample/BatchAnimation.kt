package com.rejeq.ktobs.sample

import com.rejeq.ktobs.ObsBatchSession
import com.rejeq.ktobs.ObsRequestException
import com.rejeq.ktobs.ObsSession
import com.rejeq.ktobs.RequestBatchExecutionType
import com.rejeq.ktobs.model.Alignment
import com.rejeq.ktobs.model.SceneItemTransform
import com.rejeq.ktobs.request.config.getVideoSettings
import com.rejeq.ktobs.request.general.sleepFrames
import com.rejeq.ktobs.request.inputs.createInput
import com.rejeq.ktobs.request.inputs.getInputDefaultSettings
import com.rejeq.ktobs.request.inputs.getInputKindList
import com.rejeq.ktobs.request.inputs.getInputList
import com.rejeq.ktobs.request.inputs.setInputSettings
import com.rejeq.ktobs.request.sceneitems.createSceneItem
import com.rejeq.ktobs.request.sceneitems.getSceneItemId
import com.rejeq.ktobs.request.sceneitems.getSceneItemTransform
import com.rejeq.ktobs.request.sceneitems.setSceneItemTransform
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.system.measureTimeMillis

private const val ANIMATION_SCENE = "Scene"
private const val COLOR_A = "Color Block"
private const val COLOR_B = "Color Block 2"
private const val STEPS_OUT = 60
private const val STEPS_TOTAL = STEPS_OUT * 2
private const val TRAVEL_PX = 200f
private const val PASSES = 2

// OBS packs colors as ABGR ints: opaque red and blue.
private const val RED = 4278190335L
private const val BLUE = 4294901760L

/**
 * Plays a mirrored red/blue cross-and-return across
 * [ANIMATION_SCENE], twice. Blocks are sized to a quarter
 * of the canvas and centered before the first pass.
 */
suspend fun ObsSession.batchAnimationDemo() {
    // One canvas snapshot for both blocks: a mid-setup change
    // must not size them from different canvases.
    val canvas = getVideoSettings()
    val (redItem, redStart) =
        ensureColorBlock(
            sceneName = ANIMATION_SCENE,
            sourceName = COLOR_A,
            color = RED,
            canvasW = canvas.baseWidth,
            canvasH = canvas.baseHeight,
        )
    val (blueItem, blueStart) =
        ensureColorBlock(
            sceneName = ANIMATION_SCENE,
            sourceName = COLOR_B,
            color = BLUE,
            canvasW = canvas.baseWidth,
            canvasH = canvas.baseHeight,
        )

    // Client-side countdown, outside any batch block: motion
    // starts right after setup, so give the viewer a moment.
    println("Watch '$ANIMATION_SCENE': two ~2s passes, starting in:")
    for (count in 3 downTo 1) { println("$count..."); delay(1000) }

    val batcher = ObsBatchSession(this)
    repeat(PASSES) { pass ->
        playPass(
            batcher = batcher,
            pass = pass,
            sceneName = ANIMATION_SCENE,
            redItem = redItem,
            blueItem = blueItem,
            redStart = redStart,
            blueStart = blueStart,
        )
        if (pass + 1 < PASSES) delay(750)
    }
}

private suspend fun playPass(
    batcher: ObsBatchSession,
    pass: Int,
    sceneName: String,
    redItem: Int,
    blueItem: Int,
    redStart: SceneItemTransform,
    blueStart: SceneItemTransform,
) {
    println("Pass ${pass + 1}/$PASSES: one SerialFrame flush...")
    val elapsed =
        measureTimeMillis {
            enqueueMirrorPass(
                batcher = batcher,
                sceneName = sceneName,
                redItem = redItem,
                blueItem = blueItem,
                redStart = redStart,
                blueStart = blueStart,
            )

            // The flush IS the playback: the server steps one
            // [pair + frame-sleep] per video frame (~2s).
            batcher.send(
                haltOnFailure = false,
                executionType = RequestBatchExecutionType.SerialFrame,
            )
        }
    println(
        "Pass ${pass + 1}/$PASSES completed in ${elapsed}ms: " +
            "${STEPS_TOTAL * 3} requests, 1 round-trip.",
    )
}

private suspend fun enqueueMirrorPass(
    batcher: ObsBatchSession,
    sceneName: String,
    redItem: Int,
    blueItem: Int,
    redStart: SceneItemTransform,
    blueStart: SceneItemTransform,
) {
    for (step in 0 until STEPS_TOTAL) {
        val offset = TRAVEL_PX * pingPongEnvelope(step, STEPS_OUT)
        batcher.batch {
            setSceneItemTransform(
                sceneName = sceneName,
                sceneItemId = redItem,
                transform = redStart.copy(posX = redStart.posX + offset),
            )
        }
        batcher.batch {
            setSceneItemTransform(
                sceneName = sceneName,
                sceneItemId = blueItem,
                transform = blueStart.copy(posX = blueStart.posX - offset),
            )
        }
        batcher.batch { sleepFrames(1) }
    }
}

private suspend fun ObsSession.ensureColorBlock(
    sceneName: String,
    sourceName: String,
    color: Long,
    canvasW: Int,
    canvasH: Int,
): Pair<Int, SceneItemTransform> {
    // The kind name is versioned ("color_source_v3"), so match
    // whatever the server reports instead of hardcoding it.
    val kind =
        getInputKindList().firstOrNull {
            it.contains("color_source")
        } ?: "color_source"

    // Quarter-canvas blocks: small enough to cross visibly on
    // any canvas without fixed-pixel assumptions.
    val blockW = canvasW / 4
    val blockH = canvasH / 4

    // Overlay onto the server's own defaults, key by key, so an
    // unknown schema still falls back to plain defaults.
    val defaults = getInputDefaultSettings(kind)
    val settings =
        if (defaults is JsonObject && "color" in defaults) {
            buildJsonObject {
                defaults.forEach { (key, value) -> put(key, value) }
                put("color", color)
                if ("width" in defaults) put("width", blockW)
                if ("height" in defaults) put("height", blockH)
            }
        } else {
            null
        }
    val itemId = ensureSceneItem(sceneName, sourceName, kind, settings)
    if (settings != null) {
        setInputSettings(
            name = sourceName,
            settings = settings,
            overlay = true,
        )
    }

    // Position is relative to the alignment point, so pin
    // top-left first (a stale alignment would silently move the
    // math), normalize scale (a stale zoom would silently resize
    // the layout), then center the corner on the canvas. Plain
    // request: this is setup, not animation.
    val centered =
        sanitizeForSet(
            getSceneItemTransform(
                sceneName = sceneName,
                sceneItemId = itemId,
            ),
        ).copy(
            scaleX = 1f,
            scaleY = 1f,
            alignment = Alignment.LEFT or Alignment.TOP,
            posX = (canvasW - blockW) / 2f,
            posY = (canvasH - blockH) / 2f,
        )
    setSceneItemTransform(
        sceneName = sceneName,
        sceneItemId = itemId,
        transform = centered,
    )
    println(
        "Block '$sourceName': ${blockW}x${blockH} centered " +
            "at (${centered.posX}, ${centered.posY}) " +
            "on ${canvasW}x${canvasH} canvas.",
    )
    return itemId to centered
}

private suspend fun ObsSession.ensureSceneItem(
    sceneName: String,
    sourceName: String,
    inputKind: String,
    settings: JsonObject?,
): Int {
    val existing =
        try {
            getSceneItemId(
                sceneName = sceneName,
                sourceName = sourceName,
            )
        } catch (_: ObsRequestException) {
            null
        }
    existing?.let { return it }

    val inputExists = getInputList().any { it.name == sourceName }
    if (!inputExists) {
        createInput(
            sceneName = sceneName,
            name = sourceName,
            kind = inputKind,
            settings = settings,
        )
    } else {
        createSceneItem(
            sceneName = sceneName,
            sourceName = sourceName,
        )
    }

    return getSceneItemId(
        sceneName = sceneName,
        sourceName = sourceName,
    )
}

// SetSceneItemTransform requires bounds >= 1 even when Get reports
// less, so clamp once; everything else passes through untouched.
internal fun sanitizeForSet(transform: SceneItemTransform): SceneItemTransform =
    transform.copy(
        boundsWidth = maxOf(transform.boundsWidth, 1f),
        boundsHeight = maxOf(transform.boundsHeight, 1f),
    )

// Ends exactly at 0 so the animation restores the scene by itself.
internal fun pingPongEnvelope(
    step: Int,
    stepsOut: Int,
): Float =
    if (step < stepsOut) {
        (step + 1).toFloat() / stepsOut
    } else {
        (2 * stepsOut - step - 1).toFloat() / stepsOut
    }
