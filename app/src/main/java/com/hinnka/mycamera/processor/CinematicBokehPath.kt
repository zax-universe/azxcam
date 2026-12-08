package com.hinnka.mycamera.processor

import android.hardware.camera2.CameraCharacteristics
import android.graphics.ImageFormat
import android.util.Size

/**
 * Which bokeh render path a device's camera offers in Cinematic mode.
 *
 * HARDWARE — the camera reports a dual-pixel/stereo or multi-camera depth
 * source: a physical second camera behind a logical multi-camera device, a
 * DEPTH_OUTPUT capability, or an advertised DEPTH16 output. Those devices get
 * the real depth pipeline ([DepthBokehProcessor]) for capture.
 *
 * SOFTWARE — single physical camera without depth hardware: the capture path
 * uses [CinematicSoftwareBokeh] (lightweight person segmentation +
 * distance-falloff blur) instead.
 */
enum class CinematicBokehPath {
    HARDWARE,
    SOFTWARE,
    ;

    companion object {
        /**
         * Inspects [characteristics] and picks the strongest available bokeh
         * path. Any depth-capable signal routes to [HARDWARE]; everything
         * else falls back to the software renderer.
         */
        fun resolve(characteristics: CameraCharacteristics?): CinematicBokehPath {
            if (characteristics == null) return SOFTWARE
            val capabilities = characteristics.get(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
            ) ?: IntArray(0)
            if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT in capabilities) {
                return HARDWARE
            }
            val physicalIds = characteristics.physicalCameraIds ?: emptySet()
            if (
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in capabilities &&
                physicalIds.size >= 2
            ) {
                return HARDWARE
            }
            if (hasDepth16Output(characteristics)) return HARDWARE
            return SOFTWARE
        }

        private fun hasDepth16Output(characteristics: CameraCharacteristics): Boolean {
            val map = characteristics.get(
                CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP,
            ) ?: return false
            return runCatching {
                map.getOutputSizes(ImageFormat.DEPTH16)?.isNotEmpty() == true
            }.getOrDefault(false)
        }

        /** Human-readable summary for logs. */
        fun summarize(characteristics: CameraCharacteristics?): String {
            val path = resolve(characteristics)
            val physicalIds = characteristics?.physicalCameraIds ?: emptySet()
            return "path=$path physicalCameras=${physicalIds.size}"
        }

        /** Sizes advertised for DEPTH16 output, used by the hardware path. */
        fun depth16OutputSizes(characteristics: CameraCharacteristics?): Array<Size> {
            val map = characteristics?.get(
                CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP,
            ) ?: return emptyArray()
            return runCatching {
                map.getOutputSizes(ImageFormat.DEPTH16) ?: emptyArray()
            }.getOrDefault(emptyArray())
        }
    }
}
