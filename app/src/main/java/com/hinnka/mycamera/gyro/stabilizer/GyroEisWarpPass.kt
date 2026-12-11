package com.hinnka.mycamera.gyro.stabilizer

import android.content.Context
import android.opengl.GLES30
import com.hinnka.mycamera.utils.PLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * GPU warp pass for real-time gyro EIS (Fase 2).
 *
 * Renders the camera texture through a strip mesh using projective rotation
 * warps sampled at the top, center, and bottom of the rolling-shutter frame.
 * A crop scale from the bound engine ([StabilizationEngine.cropScale], tier
 * dependent) guarantees the warp never samples outside the source frame. Everything runs on the GPU; no
 * CPU pixel copies.
 *
 * Frame pacing / efficiency (anti-jank):
 *  - The strip mesh is uploaded once (GL_STATIC_DRAW) and never rebuilt per
 *    frame; only the three rolling-shutter matrices change per frame.
 *  - The output mesh resolution is configurable ([configureStripCount]); on
 *    ENTRY/MID devices the pass starts with 6 strips instead of 12.
 *  - [efficiencyMode] (default on for non-flagship tiers): when the measured
 *    render loop fps drops below [EFFICIENCY_MIN_FPS], the warp is skipped
 *    (callers fall back to a plain blit) rather than dropping whole frames.
 */
class GyroEisWarpPass(
    private val engine: StabilizationEngine,
    private val ownsEngine: Boolean = true,
) {
    companion object {
        private const val TAG = "GyroEisWarpPass"
        const val STRIP_COUNT = 12
        const val ECO_STRIP_COUNT = 6

        /** Below this measured fps, efficiency mode skips warp draws. */
        const val EFFICIENCY_MIN_FPS = 24f

        private fun vertexShaderSource(): String = """
#version 300 es
precision highp float;
uniform mat4 uMvpMatrix;
in vec2 aPos;
out vec2 vNdc;

void main() {
    vNdc = aPos;
    gl_Position = uMvpMatrix * vec4(aPos, 0.0, 1.0);
}
"""

        private const val FRAGMENT_SHADER = """
#version 300 es
precision highp float;
uniform highp sampler2D uTexture;
uniform mat3 uWarpTop;
uniform mat3 uWarpMid;
uniform mat3 uWarpBottom;
uniform vec2 uTanHalfFov;
uniform float uCropScale;
in vec2 vNdc;
out vec4 fragColor;
void main() {
    float rowT = clamp(vNdc.y, -1.0, 1.0);
    mat3 warp = rowT >= 0.0
        ? uWarpMid * (1.0 - rowT) + uWarpTop * rowT
        : uWarpMid * (1.0 + rowT) + uWarpBottom * (-rowT);
    vec3 ray = vec3(
        vNdc.x * uTanHalfFov.x / uCropScale,
        -vNdc.y * uTanHalfFov.y / uCropScale,
        1.0
    );
    vec3 projected = warp * ray;
    vec2 q = projected.xy / max(projected.z, 0.2);
    vec2 uv = vec2(
        q.x / (2.0 * uTanHalfFov.x) + 0.5,
        0.5 - q.y / (2.0 * uTanHalfFov.y)
    );
    uv = clamp(uv, vec2(0.0), vec2(1.0));
    fragColor = texture(uTexture, uv);
}
"""
        private const val FLOATS_PER_VERTEX = 3 // x, y, strip index
        private const val COORDS_PER_VERTEX = 2

        /**
         * Creates a pass bound to [sharedEngine] (when supplied) or to a fresh
         * engine, when the device has a gyroscope; returns null when real-time
         * EIS cannot run so callers can fall back.
         */
        fun create(context: Context, sharedEngine: StabilizationEngine? = null): GyroEisWarpPass? {
            val engine = sharedEngine ?: StabilizationEngine.create(context)
            if (!engine.hasGyroSensor) {
                if (sharedEngine == null) engine.release()
                PLog.i("GyroEisWarpPass", "No gyroscope; real-time EIS disabled")
                return null
            }
            return GyroEisWarpPass(engine, ownsEngine = sharedEngine == null)
        }
    }

    private var programId = 0
    private var programStripCount = 0
    private var positionBufferId = 0
    private var positionBufferStripCount = 0
    private var mvpMatrixLocation = 0
    private var warpTopLocation = 0
    private var warpMidLocation = 0
    private var warpBottomLocation = 0
    private var tanHalfFovLocation = 0
    private var cropScaleLocation = 0
    private var textureLocation = 0
    private var aPosLocation = 0

    @Volatile
    private var activeStripCount: Int = initialStripCount()

    @Volatile
    var efficiencyMode: Boolean = initialEfficiencyMode()

    private val warpMatrices = FloatArray(27)
    private val tanHalfFov = FloatArray(2)
    private val identityMatrix = FloatArray(16).apply { this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f }

    private var vertexData: FloatBuffer = newVertexData(activeStripCount)

    // ---- frame pacing (fps of the caller's render loop, measured at draw()) ----
    private var lastDrawElapsedNs = 0L
    private var paceWindowStartNs = 0L
    private var paceWindowFrames = 0
    private var paceWindowSkips = 0
    private var measuredFps = 0f
    private var efficiencySkipActive = false

    /** Last measured render-loop fps (EMA over a 2 s window); 0 until enough frames. */
    val currentMeasuredFps: Float get() = measuredFps

    /** True when efficiency mode is currently suppressing the warp draw. */
    val isEfficiencySkipping: Boolean get() = efficiencySkipActive

    private fun initialStripCount(): Int = try {
        if (com.hinnka.mycamera.utils.DeviceTier.tier !=
            com.hinnka.mycamera.utils.DeviceTier.Tier.FLAGSHIP
        ) {
            ECO_STRIP_COUNT
        } else {
            STRIP_COUNT
        }
    } catch (_: Throwable) {
        STRIP_COUNT
    }

    // Default OFF. Skipping the warp swaps a 1.3x-zoomed frame for an unzoomed plain blit, so
    // when fps hovered around 24 the picture "pumped" in and out of zoom every ~2 s window
    // (and skipping lowered load -> fps recovered -> warp resumed -> repeat). The pass costs
    // the same with zeroed strips, so there is nothing to gain from skipping.
    private fun initialEfficiencyMode(): Boolean = false

    /** True when the engine reports no gyroscope; the pass then stays idle. */
    val isEnabled: Boolean
        get() = engine.isRunning

    fun start(): Boolean {
        val ok = engine.start()
        PLog.i(
            "GyroEis",
            "warp pass START -> " + if (ok) "running (tier=${engine.orientationTier}, " +
                "sensor=${engine.primarySensorName}, crop=${engine.effectiveCropScale})"
            else "FAILED (no usable orientation sensor or listener rejected)",
        )
        return ok
    }

    fun stop() {
        if (ownsEngine) {
            PLog.i("GyroEis", "warp pass STOP requested (was running=${engine.isRunning})")
            engine.stop()
        } else {
            PLog.i(
                "GyroEis",
                "warp pass STOP requested on shared engine (ownsEngine=false); " +
                    "leaving engine running (was running=${engine.isRunning})",
            )
        }
    }

    fun release() {
        if (ownsEngine) {
            engine.release()
        }
        releaseGl()
    }

    /** Must be called on the GL thread after a context loss/recreation. */
    fun resetAfterContextLoss() {
        programId = 0
        programStripCount = 0
        positionBufferId = 0
        positionBufferStripCount = 0
    }

    /**
     * Changes the strip resolution (rolling-shutter granularity). Recreates the
     * program/mesh on the next draw; cheap and safe to call per recording session.
     */
    fun configureStripCount(count: Int) {
        val clamped = count.coerceIn(ECO_STRIP_COUNT, STRIP_COUNT)
        if (clamped == activeStripCount) return
        activeStripCount = clamped
        vertexData = newVertexData(clamped)
        // Force re-creation on the GL thread at the next draw.
        programId = 0
        programStripCount = 0
        positionBufferId = 0
        positionBufferStripCount = 0
        PLog.i(TAG, "Strip count set to $clamped")
    }

    private fun newVertexData(stripCount: Int): FloatBuffer {
        val buffer = ByteBuffer
            .allocateDirect(stripCount * 6 * FLOATS_PER_VERTEX * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        val vertex = FloatArray(stripCount * 6 * FLOATS_PER_VERTEX)
        var i = 0
        for (strip in 0 until stripCount) {
            val t0 = strip * 2f / stripCount - 1f
            val t1 = (strip + 1) * 2f / stripCount - 1f
            val s = strip.toFloat()
            val quad = floatArrayOf(
                -1f, t0, s, 1f, t0, s, 1f, t1, s,
                -1f, t0, s, 1f, t1, s, -1f, t1, s,
            )
            System.arraycopy(quad, 0, vertex, i, quad.size)
            i += quad.size
        }
        buffer.put(vertex).position(0)
        return buffer
    }

    private fun ensureProgram(): Boolean {
        if (programId != 0 && programStripCount == activeStripCount &&
            positionBufferId != 0 && positionBufferStripCount == activeStripCount
        ) {
            return true
        }
        releaseGl()
        val vertexShader = compileShader(GLES30.GL_VERTEX_SHADER, vertexShaderSource().trimIndent())
        val fragmentShader = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER.trimIndent())
        if (vertexShader == 0 || fragmentShader == 0) return false
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vertexShader)
        GLES30.glAttachShader(program, fragmentShader)
        GLES30.glLinkProgram(program)
        val status = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
        GLES30.glDeleteShader(vertexShader)
        GLES30.glDeleteShader(fragmentShader)
        if (status[0] == 0) {
            PLog.e(TAG, "Warp program link failed: ${GLES30.glGetProgramInfoLog(program)}")
            GLES30.glDeleteProgram(program)
            return false
        }
        programId = program
        programStripCount = activeStripCount
        mvpMatrixLocation = GLES30.glGetUniformLocation(program, "uMvpMatrix")
        warpTopLocation = GLES30.glGetUniformLocation(program, "uWarpTop")
        warpMidLocation = GLES30.glGetUniformLocation(program, "uWarpMid")
        warpBottomLocation = GLES30.glGetUniformLocation(program, "uWarpBottom")
        tanHalfFovLocation = GLES30.glGetUniformLocation(program, "uTanHalfFov")
        cropScaleLocation = GLES30.glGetUniformLocation(program, "uCropScale")
        textureLocation = GLES30.glGetUniformLocation(program, "uTexture")
        aPosLocation = GLES30.glGetAttribLocation(program, "aPos")
        buildStripMesh()
        return positionBufferId != 0 && positionBufferStripCount == activeStripCount
    }

    /** Uploaded once per strip-count change with GL_STATIC_DRAW; never rebuilt per frame. */
    private fun buildStripMesh() {
        val buffer = IntArray(1)
        GLES30.glGenBuffers(1, buffer, 0)
        vertexData.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffer[0])
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            vertexData.capacity() * 4,
            vertexData,
            GLES30.GL_STATIC_DRAW,
        )
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        positionBufferId = buffer[0]
        positionBufferStripCount = activeStripCount
    }

    private fun updatePacing(nowElapsedNs: Long, skipped: Boolean) {
        paceWindowFrames++
        if (skipped) paceWindowSkips++
        if (paceWindowStartNs == 0L) {
            paceWindowStartNs = nowElapsedNs
            lastDrawElapsedNs = nowElapsedNs
            return
        }
        val windowNs = nowElapsedNs - paceWindowStartNs
        if (windowNs >= 2_000_000_000L) {
            val fps = paceWindowFrames * 1_000_000_000f / windowNs
            measuredFps = if (measuredFps <= 0f) fps else measuredFps + (fps - measuredFps) * 0.5f
            PLog.i(
                TAG,
                "frame pace: fps=${"%.1f".format(measuredFps)} frames=$paceWindowFrames " +
                    "warpSkips=$paceWindowSkips strips=$activeStripCount " +
                    "efficiency=$efficiencyMode targetFps=30",
            )
            paceWindowStartNs = nowElapsedNs
            paceWindowFrames = 0
            paceWindowSkips = 0
        }
        lastDrawElapsedNs = nowElapsedNs
    }

    private fun shouldSkipForEfficiency(nowElapsedNs: Long): Boolean {
        if (!efficiencyMode) {
            if (efficiencySkipActive) {
                efficiencySkipActive = false
                PLog.i(TAG, "Efficiency mode off; warp resumed")
            }
            return false
        }
        if (measuredFps > 0f && measuredFps < EFFICIENCY_MIN_FPS) {
            if (!efficiencySkipActive) {
                efficiencySkipActive = true
                PLog.w(
                    TAG,
                    "Measured fps ${"%.1f".format(measuredFps)} < $EFFICIENCY_MIN_FPS: " +
                        "skipping warp draws (unstabilized output) to preserve frame rate",
                )
            }
            return true
        }
        if (efficiencySkipActive) {
            efficiencySkipActive = false
            PLog.i(TAG, "Fps recovered to ${"%.1f".format(measuredFps)}; warp resumed")
        }
        return false
    }

    /**
     * Draws the warp of [sourceTextureId] (a TEXTURE_2D, e.g. the pipeline FBO
     * result) onto the current framebuffer. Returns false when the pass could
     * not run (no program, no gyro data, efficiency skip) so the caller can
     * fall back to a plain draw.
     */
    fun draw(
        sourceTextureId: Int,
        width: Int,
        height: Int,
        frameTimestampNs: Long,
        targetFramebuffer: Int = 0,
    ): Boolean {
        if (width <= 0 || height <= 0) return false
        val nowElapsedNs = System.nanoTime()
        try {
            if (!engine.isRunning) {
                updatePacing(nowElapsedNs, skipped = true)
                return false
            }
            if (shouldSkipForEfficiency(nowElapsedNs)) {
                updatePacing(nowElapsedNs, skipped = true)
                return false
            }
            if (!ensureProgram()) {
                updatePacing(nowElapsedNs, skipped = true)
                return false
            }
            if (!engine.computeRollingShutterWarpMatrices(
                    frameTimestampNs,
                    width.toFloat() / height.coerceAtLeast(1),
                    warpMatrices,
                )
            ) {
                for (matrix in 0..2) {
                    java.util.Arrays.fill(warpMatrices, matrix * 9, matrix * 9 + 9, 0f)
                    warpMatrices[matrix * 9] = 1f
                    warpMatrices[matrix * 9 + 4] = 1f
                    warpMatrices[matrix * 9 + 8] = 1f
                }
            }
        } catch (e: Throwable) {
            PLog.e(TAG, "Gyro EIS warp prep failed; caller will fall back", e)
            updatePacing(nowElapsedNs, skipped = true)
            return false
        }

        return try {
            val drew = drawWarp(sourceTextureId, width, height, targetFramebuffer)
            updatePacing(nowElapsedNs, skipped = !drew)
            drew
        } catch (e: Throwable) {
            PLog.e(TAG, "Gyro EIS warp draw failed; caller will fall back", e)
            updatePacing(nowElapsedNs, skipped = true)
            false
        } finally {
            // Selalu kembalikan binding default supaya pipeline downstream
            // tidak menggambar ke target warp atau menemukan GL error lama.
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
            GLES30.glUseProgram(0)
            var err = GLES30.glGetError()
            while (err != GLES30.GL_NO_ERROR) {
                PLog.w(TAG, "drained glError $err after warp draw")
                err = GLES30.glGetError()
            }
        }
    }

    private fun drawWarp(sourceTextureId: Int, width: Int, height: Int, targetFramebuffer: Int): Boolean {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFramebuffer)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(programId)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sourceTextureId)
        GLES30.glUniform1i(textureLocation, 0)
        GLES30.glUniformMatrix4fv(mvpMatrixLocation, 1, false, identityMatrix, 0)
        GLES30.glUniformMatrix3fv(warpTopLocation, 1, false, warpMatrices, 0)
        GLES30.glUniformMatrix3fv(warpMidLocation, 1, false, warpMatrices, 9)
        GLES30.glUniformMatrix3fv(warpBottomLocation, 1, false, warpMatrices, 18)
        val tanHalfX = engine.tanHalfHorizontalFov
        tanHalfFov[0] = tanHalfX
        tanHalfFov[1] = tanHalfX * height / width.coerceAtLeast(1)
        GLES30.glUniform2fv(tanHalfFovLocation, 1, tanHalfFov, 0)
        GLES30.glUniform1f(cropScaleLocation, engine.effectiveCropScale)

        val aPos = aPosLocation
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, positionBufferId)
        val stride = FLOATS_PER_VERTEX * 4
        GLES30.glEnableVertexAttribArray(aPos)
        GLES30.glVertexAttribPointer(aPos, COORDS_PER_VERTEX, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, activeStripCount * 6)
        GLES30.glDisableVertexAttribArray(aPos)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glUseProgram(0)
        return true
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            PLog.e(TAG, "Warp shader compile failed: ${GLES30.glGetShaderInfoLog(shader)}")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun releaseGl() {
        if (positionBufferId != 0) {
            GLES30.glDeleteBuffers(1, intArrayOf(positionBufferId), 0)
            positionBufferId = 0
            positionBufferStripCount = 0
        }
        if (programId != 0) {
            GLES30.glDeleteProgram(programId)
            programId = 0
            programStripCount = 0
        }
    }
}
