package com.hinnka.mycamera.ml

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import com.google.ai.edge.litert.support.common.FileUtil
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * MediaPipe Selfie Segmenter (square 256x256, float16 weights, 249 KB asset)
 * running directly on LiteRT CPU — the same integration pattern as
 * [BlazeFaceDetector]. Inputs are RGB floats in [0, 1] (mean 0, std 255
 * normalization per the model's embedded TFLite metadata); the output is a
 * [1, 256, 256, 1] person confidence map in [0, 1].
 *
 * Zero-alloc inference: input buffer, output array and the 256x256 staging
 * bitmap are allocated once and reused for every call. Not thread-safe; call
 * from a single inference thread.
 */
class SelfieSegmenter(
    context: Context,
    modelAsset: String = DEFAULT_MODEL_ASSET,
) : Closeable {

    companion object {
        /** 249,537 bytes; sha256 191ac9529ae506ee0beefa6b2c945a172dab9d07d1e802a290a4e4038226658b. */
        const val DEFAULT_MODEL_ASSET = "cinematic/selfie_segmenter.tflite"
        const val INPUT_SIZE = 256
        private const val RGB_CHANNELS = 3
    }

    private val interpreter = Interpreter(
        FileUtil.loadMappedFile(context.applicationContext, modelAsset),
        Interpreter.Options().apply {
            setNumThreads(2)
            setUseXNNPACK(true)
        },
    )

    private val inputBuffer = ByteBuffer
        .allocateDirect(INPUT_SIZE * INPUT_SIZE * RGB_CHANNELS * 4)
        .order(ByteOrder.nativeOrder())

    private val outputPixels = FloatArray(INPUT_SIZE * INPUT_SIZE)

    private val inputBitmap = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
    private val inputCanvas = Canvas(inputBitmap)
    private val inputRect = Rect(0, 0, INPUT_SIZE, INPUT_SIZE)
    private val inputPixels = IntArray(INPUT_SIZE * INPUT_SIZE)

    init {
        val input = interpreter.getInputTensor(0)
        check(input.dataType() == DataType.FLOAT32) { "Selfie segmenter input type changed" }
        check(input.shape().contentEquals(intArrayOf(1, INPUT_SIZE, INPUT_SIZE, RGB_CHANNELS))) {
            "Selfie segmenter input shape changed"
        }
        val output = interpreter.getOutputTensor(0)
        check(output.shape().contentEquals(intArrayOf(1, INPUT_SIZE, INPUT_SIZE, 1))) {
            "Selfie segmenter output shape changed"
        }
    }

    /**
     * Runs one segmentation pass on [bitmap]. Returns the internal person
     * confidence map in row-major order ([INPUT_SIZE]x[INPUT_SIZE]); the array
     * is reused between calls, so callers must consume or copy it before the
     * next [segment] invocation.
     */
    fun segment(bitmap: Bitmap): FloatArray {
        val drawable = if (bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IllegalStateException("Unable to convert selfie segmenter input bitmap")
        } else {
            bitmap
        }
        try {
            inputCanvas.drawBitmap(drawable, null, inputRect, null)
            inputBitmap.getPixels(inputPixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
            inputBuffer.rewind()
            var index = 0
            while (index < inputPixels.size) {
                val pixel = inputPixels[index]
                inputBuffer.putFloat(((pixel shr 16) and 0xFF) / 255f)
                inputBuffer.putFloat(((pixel shr 8) and 0xFF) / 255f)
                inputBuffer.putFloat((pixel and 0xFF) / 255f)
                index++
            }
            inputBuffer.rewind()
            interpreter.run(inputBuffer, outputPixels)
            return outputPixels
        } finally {
            if (drawable !== bitmap) {
                drawable.recycle()
            }
        }
    }

    override fun close() {
        interpreter.close()
        inputBitmap.recycle()
    }
}
