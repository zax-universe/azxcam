package com.hinnka.mycamera.lut

import android.content.Context
import com.hinnka.mycamera.raw.AzxPgtmSamplingArea
import com.hinnka.mycamera.raw.RawAdaptiveExposureMode
import com.hinnka.mycamera.raw.RawForwardPreviewEngineGl
import com.hinnka.mycamera.raw.RawMetadata

/** Applies adaptive tone mapping on the GL context that owns the current RAW frame. */
internal class RawAdaptivePreviewGl(context: Context) {
    private data class Stream(
        val id: Long,
        val cameraId: String,
        val mode: RawAdaptiveExposureMode,
        val maxHdrRatio: Float,
        val width: Int,
        val height: Int,
    )

    private val context = context.applicationContext
    private var stream: Stream? = null
    private var renderedTimestampNs = 0L
    private var renderedFrame: RawForwardPreviewEngineGl.PreparedFrame? = null
    private var renderedTexture = 0

    var outputRevision = 0L
        private set

    /** Returns the calibrated, tone-mapped profile texture for this exact input frame. */
    fun prepare(
        timestampNs: Long,
        frame: RawForwardPreviewEngineGl.PreparedFrame,
        width: Int,
        height: Int,
        metadata: RawMetadata,
        faceSamplingArea: AzxPgtmSamplingArea?,
        mode: RawAdaptiveExposureMode,
        streamId: Long,
        cameraId: String,
        maxHdrRatio: Float,
    ): Int {
        if (mode == RawAdaptiveExposureMode.OFF) {
            clearStream()
            return 0
        }
        if (timestampNs <= 0L || frame.textureId == 0 || width <= 0 || height <= 0) return 0
        val current = Stream(streamId, cameraId, mode, maxHdrRatio, width, height)
        if (stream != current) {
            clearStream()
            stream = current
        }
        if (timestampNs == renderedTimestampNs && renderedFrame === frame) return renderedTexture

        // The ML HDRNet/Fast-Moments exposure path was removed with its mgc_* models; adaptive
        // tone mapping falls back to the engine's own (Android default) exposure handling.
        clearStream()
        return 0
    }


    fun clearStream() {
        stream = null
        renderedTimestampNs = 0L
        renderedFrame = null
        renderedTexture = 0
    }

    /** A new GL context owns a new set of names. */
    fun reset() {
        clearStream()
    }

    fun release() {
        clearStream()
    }
}
