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
    private var fpsEma = 0f

    /** Max inter-frame gap (ms) observed in the last completed window. */
    var lastWindowMaxGapMs: Float = 0f
        private set

    /** FPS of the last completed window (logged value), 0 before the first window. */
    var lastWindowFps: Float = 0f
        private set

    /** Monotonic counter of completed windows; consumers diff it to detect fresh samples. */
    var windowCount: Long = 0L
        private set

    /** EMA of completed window fps; consumer-friendly adaptive-quality input. */
    var currentFps: Float = 0f
        private set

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
            lastWindowFps = fps
            lastWindowMaxGapMs = maxFrameGapMs
            windowCount++
            fpsEma = if (fpsEma <= 0f) fps else fpsEma + (fps - fpsEma) * 0.5f
            currentFps = fpsEma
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
        lastWindowFps = 0f
        currentFps = 0f
        fpsEma = 0f
        lastWindowMaxGapMs = 0f
        // windowCount intentionally NOT reset: consumers key off fresh samples only.
    }
}

/**
 * In-app performance diagnostics snapshot, shown live (1 s poll) on the
 * Sensor/Performance diagnostics screen so the user can see preview fps,
 * frame gaps and Live Photo pipeline status WITHOUT adb/logcat.
 *
 * Producers publish cheaply (once per completed 2 s pace window, or once per
 * state change); the screen only reads. Zero overhead in normal camera use
 * because publishing happens inside code paths that already run.
 */
object PerformanceDiagnostics {
    /** fps preview aktual (EMA dari FramePaceMeter preview, per jendela 2s). */
    @Volatile var previewFps: Float = 0f

    /** Max gap antar frame preview (ms) pada jendela terakhir. */
    @Volatile var previewMaxGapMs: Float = 0f

    /** Level degradasi kualitas preview adaptif (0 normal). */
    @Volatile var previewDegradeLevel: Int = 0

    /** fps frame yang disubmit ke encoder Live Photo (dihitung di LutRenderer). */
    @Volatile var livePhotoSubmitFps: Float = 0f

    /** Jumlah frame Live Photo yang ditolak encoder (dropped). */
    @Volatile var livePhotoDroppedFrames: Long = 0L

    /** fps keluaran encoder Live Photo. */
    @Volatile var livePhotoEncoderFps: Float = 0f

    /** Status jalur warp Live Photo saat ini ("direct-to-slot" / "fbo-copy" / "-"). */
    @Volatile var livePhotoWarpPath: String = "-"

    /** True ketika Live Photo sedang merekam. */
    @Volatile var livePhotoRecording: Boolean = false

    /** Audio timestamp offset is ready for muxing; null when audio is unavailable/idle. */
    @Volatile var livePhotoAudioClockCalibrated: Boolean? = null

    fun reset() {
        previewFps = 0f
        previewMaxGapMs = 0f
        previewDegradeLevel = 0
        livePhotoSubmitFps = 0f
        livePhotoDroppedFrames = 0L
        livePhotoEncoderFps = 0f
        livePhotoWarpPath = "-"
        livePhotoRecording = false
        livePhotoAudioClockCalibrated = null
    }
}
