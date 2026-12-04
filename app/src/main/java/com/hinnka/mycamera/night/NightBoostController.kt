package com.hinnka.mycamera.night

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Orchestrates the Night Boost stacking run. This is the documented integration
 * point for the capture path:
 *
 *  1. Caller (parent capture controller / ViewModel wiring) estimates scene
 *     luminance (0..1) — e.g. from the last preview frame or AE state — and calls
 *     [NightPipeline.planCapture] to get shutter/frame-count parameters.
 *  2. Caller captures the planned frames through the existing burst capture path
 *     (untouched behavior for other modes) and converts each captured frame into
 *     a [NightInputFrame] (down-scaled linear luminance plane).
 *  3. Caller invokes [runStacking] with the base frame and the remaining frames.
 *  4. Progress is reported through the supplied [NightProgressListener] and can be
 *     surfaced on the capture UI as a stacking indicator.
 */
class NightBoostController {

    /**
     * Aligns each frame against [base] and fuses them. Runs on Dispatchers.Default.
     * Frames are processed sequentially to bound memory usage.
     */
    suspend fun runStacking(
        base: NightInputFrame,
        frames: List<NightInputFrame>,
        progress: NightProgressListener? = null,
        denoiseStrength: Float = 0.35f,
    ): NightOutputFrame = withContext(Dispatchers.Default) {
        progress?.onStage(NightStage.ALIGNING, 0, frames.size)
        val aligned = ArrayList<AlignedFrame>(frames.size)
        frames.forEachIndexed { index, frame ->
            aligned.add(AlignedFrame(frame, NightPipeline.align(base, frame)))
            progress?.onStage(NightStage.ALIGNING, index + 1, frames.size)
        }
        val fused = NightPipeline.fuse(base, aligned, progress)
        val denoised = NightPipeline.denoise(fused, denoiseStrength)
        progress?.onStage(NightStage.DONE, frames.size + 1, frames.size + 1)
        denoised
    }
}
