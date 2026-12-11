package com.hinnka.mycamera.gyro.stabilizer

import android.opengl.EGL14
import android.opengl.GLES30
import com.hinnka.mycamera.utils.PLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * GPU warp pass that applies a single static [GyroWarpPose] (Fase 2b).
 *
 * Runs inside the off-screen photo pipeline EGL context (LutImageProcessor) to
 * apply the exact gyro correction the viewfinder showed at shutter time, so
 * the saved photo matches the stabilized preview. Uses the same projective ray
 * warp as [GyroEisWarpPass] with one frozen pose, so no live gyro engine or
 * sample history is required here.
 */
class GyroWarpPosePass private constructor() {
    companion object {
        private const val TAG = "GyroWarpPosePass"
        private const val STRIP_COUNT = GyroEisWarpPass.STRIP_COUNT
        private const val VERTEX_SHADER = """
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
uniform int uUseProjectiveWarp;
uniform vec3 uPoseAngles;
uniform vec2 uTanHalfFov;
uniform vec3 uAffinePose;
uniform float uCropScale;
in vec2 vNdc;
out vec4 fragColor;
void main() {
    vec2 uv;
    if (uUseProjectiveWarp != 0) {
        float yaw = uPoseAngles.x;
        float pitch = uPoseAngles.y;
        float roll = uPoseAngles.z;
        float cy = cos(yaw), sy = sin(yaw);
        float cx = cos(pitch), sx = sin(pitch);
        float cz = cos(roll), sz = sin(roll);
        mat3 warp = mat3(
            cy * cz + sy * sx * sz, -cy * sz + sy * sx * cz, sy * cx,
            cx * sz, cx * cz, -sx,
            -sy * cz + cy * sx * sz, sy * sz + cy * sx * cz, cy * cx
        );
        vec3 ray = vec3(
            vNdc.x * uTanHalfFov.x / uCropScale,
            -vNdc.y * uTanHalfFov.y / uCropScale,
            1.0
        );
        vec3 projected = warp * ray;
        vec2 q = projected.xy / max(projected.z, 0.2);
        uv = vec2(
            q.x / (2.0 * uTanHalfFov.x) + 0.5,
            0.5 - q.y / (2.0 * uTanHalfFov.y)
        );
    } else {
        float ca = cos(uAffinePose.z), sa = sin(uAffinePose.z);
        vec2 centered = vNdc * 0.5 / uCropScale;
        vec2 rotated = vec2(
            centered.x * ca - centered.y * sa,
            centered.x * sa + centered.y * ca
        );
        uv = rotated - uAffinePose.xy + 0.5;
    }
    uv = clamp(uv, vec2(0.0), vec2(1.0));
    fragColor = texture(uTexture, uv);
}
"""
        private const val FLOATS_PER_VERTEX = 3
        private const val COORDS_PER_VERTEX = 2

        /** Renders [pose] applied to [sourceTextureId] into [targetFramebuffer]. */
        fun draw(
            sourceTextureId: Int,
            targetFramebuffer: Int,
            width: Int,
            height: Int,
            pose: GyroWarpPose,
        ): Boolean {
            if (!pose.isValid || width <= 0 || height <= 0) return false
            synchronized(this) {
                val pass = holder?.takeIf { it.belongsToCurrentContext() }
                    ?: GyroWarpPosePass().also {
                        // Buang sisa GL objek dari konteks lama (jika ada) sebelum
                        // menggantikan holder, supaya tidak ada kebocoran nama GL.
                        holder?.releaseGl()
                        holder = it
                    }
                return pass.drawInternal(sourceTextureId, targetFramebuffer, width, height, pose)
            }
        }

        /** Must be called when the owning EGL context is torn down. */
        fun release() {
            synchronized(this) {
                holder?.releaseGl()
                holder = null
            }
        }

        @Volatile
        private var holder: GyroWarpPosePass? = null
    }

    private var programId = 0
    private var positionBufferId = 0
    private var mvpMatrixLocation = 0
    private var useProjectiveWarpLocation = 0
    private var poseAnglesLocation = 0
    private var tanHalfFovLocation = 0
    private var affinePoseLocation = 0
    private var cropScaleLocation = 0
    private var textureLocation = 0
    private val poseAngles = FloatArray(3)
    private val tanHalfFov = FloatArray(2)
    private val identityMatrix = FloatArray(16).apply {
        this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f
    }
    private val vertexData: FloatBuffer = ByteBuffer
        .allocateDirect(STRIP_COUNT * 6 * FLOATS_PER_VERTEX * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    private fun drawInternal(
        sourceTextureId: Int,
        targetFramebuffer: Int,
        width: Int,
        height: Int,
        pose: GyroWarpPose,
    ): Boolean {
        try {
            return drawGl(sourceTextureId, targetFramebuffer, width, height, pose)
        } catch (e: Throwable) {
            PLog.e(TAG, "Gyro warp pose draw failed; caller will fall back", e)
            return false
        } finally {
            // Selalu kembalikan binding default dan buang GL error tertunda,
            // supaya pipeline downstream tidak menggambar ke target warp atau
            // menemukan GL error lama (pola yang sama dengan GyroEisWarpPass).
            runCatching {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
                GLES30.glUseProgram(0)
                var err = GLES30.glGetError()
                while (err != GLES30.GL_NO_ERROR) {
                    PLog.w(TAG, "drained glError $err after pose warp draw")
                    err = GLES30.glGetError()
                }
            }
        }
    }

    private fun drawGl(
        sourceTextureId: Int,
        targetFramebuffer: Int,
        width: Int,
        height: Int,
        pose: GyroWarpPose,
    ): Boolean {
        if (!ensureProgram()) return false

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
        GLES30.glUniform1i(useProjectiveWarpLocation, if (pose.hasProjectiveData) 1 else 0)
        poseAngles[0] = pose.yaw
        poseAngles[1] = pose.pitch
        poseAngles[2] = pose.rotation
        GLES30.glUniform3fv(poseAnglesLocation, 1, poseAngles, 0)
        val tanHalfX = pose.tanHalfHorizontalFov
        tanHalfFov[0] = tanHalfX
        tanHalfFov[1] = tanHalfX * height / width.coerceAtLeast(1)
        GLES30.glUniform2fv(tanHalfFovLocation, 1, tanHalfFov, 0)
        GLES30.glUniform3f(affinePoseLocation, pose.dx, pose.dy, pose.rotation)
        GLES30.glUniform1f(cropScaleLocation, pose.scale)

        val aPos = GLES30.glGetAttribLocation(programId, "aPos")
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, positionBufferId)
        val stride = FLOATS_PER_VERTEX * 4
        GLES30.glEnableVertexAttribArray(aPos)
        GLES30.glVertexAttribPointer(aPos, COORDS_PER_VERTEX, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, STRIP_COUNT * 6)
        GLES30.glDisableVertexAttribArray(aPos)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glUseProgram(0)
        return true
    }

    private fun ensureProgram(): Boolean {
        if (programId != 0) return true
        val vertexShader = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER.trimIndent())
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
        mvpMatrixLocation = GLES30.glGetUniformLocation(program, "uMvpMatrix")
        useProjectiveWarpLocation = GLES30.glGetUniformLocation(program, "uUseProjectiveWarp")
        poseAnglesLocation = GLES30.glGetUniformLocation(program, "uPoseAngles")
        tanHalfFovLocation = GLES30.glGetUniformLocation(program, "uTanHalfFov")
        affinePoseLocation = GLES30.glGetUniformLocation(program, "uAffinePose")
        cropScaleLocation = GLES30.glGetUniformLocation(program, "uCropScale")
        textureLocation = GLES30.glGetUniformLocation(program, "uTexture")
        buildStripMesh()
        return positionBufferId != 0
    }

    private fun buildStripMesh() {
        val buffer = IntArray(1)
        GLES30.glGenBuffers(1, buffer, 0)
        vertexData.clear()
        val vertex = FloatArray(STRIP_COUNT * 6 * FLOATS_PER_VERTEX)
        var i = 0
        for (strip in 0 until STRIP_COUNT) {
            val t0 = strip * 2f / STRIP_COUNT - 1f
            val t1 = (strip + 1) * 2f / STRIP_COUNT - 1f
            val s = strip.toFloat()
            val quad = floatArrayOf(
                -1f, t0, s, 1f, t0, s, 1f, t1, s,
                -1f, t0, s, 1f, t1, s, -1f, t1, s,
            )
            System.arraycopy(quad, 0, vertex, i, quad.size)
            i += quad.size
        }
        vertexData.put(vertex).position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffer[0])
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            vertexData.capacity() * 4,
            vertexData,
            GLES30.GL_STATIC_DRAW,
        )
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        positionBufferId = buffer[0]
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
        }
        if (programId != 0) {
            GLES30.glDeleteProgram(programId)
            programId = 0
        }
    }

    /**
     * True when this pass's GL objects were created in the EGL context that is
     * current on the calling thread. GL names are context-scoped: after the
     * photo pipeline EGL context is torn down and rebuilt (release/re-init of
     * LutImageProcessor), the stale program/buffer names must not be reused,
     * otherwise every warp call fails (and can surface as a crash further
     * downstream when a poisoned GL state reaches an unguarded check()).
     */
    private val createdAtEglContextId: Long =
        EGL14.eglGetCurrentContext().let {
            if (it == EGL14.EGL_NO_CONTEXT) 0L else it.nativeHandle
        }

    private fun belongsToCurrentContext(): Boolean {
        if (createdAtEglContextId == 0L) return false
        val current = EGL14.eglGetCurrentContext()
        return current != EGL14.EGL_NO_CONTEXT &&
            current.nativeHandle == createdAtEglContextId
    }
}
