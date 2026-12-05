package com.hinnka.mycamera.lut

import com.hinnka.mycamera.utils.PLog
import java.util.Locale

/**
 * Always-on frame pacing meter for logcat diagnosis of jank (patah-patah).
 *
 * Counts frames per source (preview renderer loop, encoder output, etc.) over
 * a fixed window and logs one `FramePace` line per window. Cheap: two fields
 * per tick, no allocation on the hot path beyond the log line.
 */
class FramePaceMeter(private val source: String, private val targetFps: Int = 30) {

    companion object {
        private const val TAG = "FramePace"
        private const val WINDOW_NS = 2_000_000_000L
    }

    private var windowStartNs = 0L
    private var windowFrames = 0
    private var lastTimestampNs = 0L
    private var maxFrameGapMs = 0f

    /** Call once per rendered/submitted frame. [timestampNs] defaults to wall clock. */
    fun onFrame(timestampNs: Long = System.nanoTime()) {
        windowFrames++
        if (lastTimestampNs != 0L) {
            val gapMs = (timestampNs - lastTimestampNs) / 1_000_000f
            if (gapMs > maxFrameGapMs) maxFrameGapMs = gapMs
        }
        lastTimestampNs = timestampNs
        if (windowStartNs == 0L) {
            windowStartNs = timestampNs
            return
        }
        val windowNs = timestampNs - windowStartNs
        if (windowNs >= WINDOW_NS) {
            val fps = windowFrames * 1_000_000_000f / windowNs
            val status = when {
                fps >= targetFps * 0.9f -> "smooth"
                fps >= targetFps * 0.6f -> "mild-jank"
                else -> "janky"
            }
            PLog.i(
                TAG,
                "source=$source fps=${String.format(Locale.US, "%.1f", fps)} " +
                    "targetFps=$targetFps frames=$windowFrames " +
                    "maxGapMs=${String.format(Locale.US, "%.1f", maxFrameGapMs)} status=$status",
            )
            windowStartNs = timestampNs
            windowFrames = 0
            maxFrameGapMs = 0f
        }
    }

    fun reset() {
        windowStartNs = 0L
        windowFrames = 0
        lastTimestampNs = 0L
        maxFrameGapMs = 0f
    }
}
