package com.hinnka.mycamera.utils

import android.app.ActivityManager
import android.content.Context
import android.opengl.GLES20
import android.os.Build
import java.io.File
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.opengles.GL10

/**
 * One-shot device stability audit (SmoothCam-style).
 * Runs once at app start from [MyCameraApplication.onCreate]; results are cached.
 * The GL renderer probe runs on a worker thread so app start is never blocked.
 */
object DeviceTier {

    enum class Tier { ENTRY, MID, FLAGSHIP }
    enum class UiEffects { FULL, BALANCED, LIGHT }

    @Volatile
    private var audited = false

    @Volatile
    var tier: Tier = Tier.MID
        private set

    @Volatile
    var lowRam: Boolean = false
        private set

    @Volatile
    var totalRamMb: Long = 0L
        private set

    @Volatile
    var cpuCores: Int = 0
        private set

    @Volatile
    var glRenderer: String = ""
        private set

    @Volatile
    var socId: String = ""
        private set

    fun audit(context: Context) {
        if (audited) return
        synchronized(this) {
            if (audited) return
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memoryInfo = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
            totalRamMb = memoryInfo.totalMem / (1024L * 1024L)
            lowRam = am?.isLowRamDevice == true
            cpuCores = Runtime.getRuntime().availableProcessors()
            socId = readSocId()
            glRenderer = readGlRenderer()

            tier = classify()
            audited = true
        }
    }

    fun recommendedUiEffects(): UiEffects = when (tier) {
        Tier.FLAGSHIP -> UiEffects.FULL
        Tier.MID -> UiEffects.BALANCED
        Tier.ENTRY -> UiEffects.LIGHT
    }

    /** True when heavy bitmap work should lower its internal processing resolution. */
    fun shouldReduceProcessingResolution(bitmapBytes: Long): Boolean {
        if (tier != Tier.ENTRY) return false
        val maxHeap = Runtime.getRuntime().maxMemory()
        return bitmapBytes > maxHeap * 0.25
    }

    // ---- classification ----

    private fun classify(): Tier {
        val soc = socId
        // Resolve known silicon first: a GPU name must never override an explicit
        // low/mid-tier SoC match (for example, devices with reused GPU branding).
        when {
            matchesAny(soc, FLAGSHIP_SOCS) -> return Tier.FLAGSHIP
            matchesAny(soc, MID_SOCS) -> return Tier.MID
            matchesAny(soc, ENTRY_SOCS) -> return Tier.ENTRY
        }

        // Some vendors expose an opaque SoC identifier. In that case, modern GPU
        // families provide a useful positive signal before falling back to RAM.
        if (matchesAny(glRenderer.lowercase(), FLAGSHIP_GPU_RENDERERS)) {
            return Tier.FLAGSHIP
        }

        // Fallback on RAM + cores.
        return when {
            totalRamMb < 4_000 -> Tier.ENTRY
            totalRamMb <= 5_500 -> Tier.MID
            totalRamMb > 5_500 && cpuCores >= 8 -> Tier.FLAGSHIP
            else -> Tier.MID
        }
    }

    private fun matchesAny(value: String, patterns: Set<String>): Boolean {
        for (pattern in patterns) {
            val token = pattern.removeSuffix("*")
            if (value.contains(token)) return true
        }
        return false
    }

    // Whitelists (lowercase substrings matched against the combined SoC string).
    private val ENTRY_SOCS = setOf(
        "sdm429", "sdm439", "sdm450", "sdm632", "sdm636",
        "sm4250", "msm8909", "msm8916", "msm8937", "msm8940", "msm8953",
        "msm82", "msm86", "qm215", "mt65", "mt673", "mt675",
        "mt6761", "mt6762", "mt6763", "mt6765", "mt6768", "mt6769t", "mt6771",
        "helio a", "helio p", "helio g2", "helio g3", "helio g70", "helio g80",
        "sc9863", "sc9832", "sc7731", "t310",
        "exynos7870", "exynos7884", "exynos850",
    )
    private val MID_SOCS = setOf(
        "sdm660", "sm6115", "sm6125", "sm6225", "sm6250",
        "sdm670", "sdm710", "sdm712", "sda660", "trinket",
        "helio g85", "helio g88",
        "g90", "g91", "g92", "g93", "g94", "g95", "g96",
        "mt6781", "mt6785",
        "t606", "t607", "t608", "t609", "t610", "t612", "t614", "t615", "t616", "t617", "t618",
        "ums512",
    )
    private val FLAGSHIP_SOCS = setOf(
        "mt6789", "helio g99", "helio g100", "helio g200", "g99", "g100", "g200", "mt68", "mt69",
        "sm71", "sm72", "sm73", "sm74", "sm75", "sm76", "sm77", "sm80", "sm81", "sm82",
        "sm83", "sm84", "sm85", "sm86", "sm87", "sm88",
        "sm7x50", "sdm845", "sdm855", "msm8996", "msm8998", "sm8150",
    )
    private val FLAGSHIP_GPU_RENDERERS = setOf("mali-g720", "immortalis", "xclipse", "maleoon")

    // ---- data sources ----

    private fun readSocId(): String {
        val parts = mutableListOf<String>()
        parts += Build.HARDWARE
        parts += Build.BOARD
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.takeIf { it.isNotBlank() }?.let { parts += it }
        }
        parts += readCpuinfoHardware()
        parts += (SystemPropertiesUtil.get("ro.board.platform") ?: "")
        parts += (SystemPropertiesUtil.get("ro.soc.model") ?: "")
        return parts.joinToString(" ").lowercase().trim()
    }

    private fun readCpuinfoHardware(): String = try {
        File("/proc/cpuinfo").bufferedReader().useLines { lines ->
            lines.firstOrNull { it.startsWith("Hardware") }
                ?.substringAfter(':')?.trim() ?: ""
        }
    } catch (_: Exception) {
        ""
    }

    /**
     * Probes the GL renderer string via a tiny EGL pbuffer context on a worker thread.
     * Returns "" when the probe fails; never blocks the caller for long.
     */
    private fun readGlRenderer(): String = try {
        var renderer = ""
        val thread = Thread {
            try {
                val egl = EGLContext.getEGL() as EGL10
                val display = egl.eglGetDisplay(EGL10.EGL_DEFAULT_DISPLAY)
                egl.eglInitialize(display, IntArray(2))
                val configs = arrayOfNulls<EGLConfig>(1)
                egl.eglChooseConfig(
                    display,
                    intArrayOf(
                        EGL10.EGL_SURFACE_TYPE, EGL10.EGL_PBUFFER_BIT,
                        EGL10.EGL_NONE,
                    ),
                    configs, 1, IntArray(1),
                )
                val context = egl.eglCreateContext(
                    display, configs[0], EGL10.EGL_NO_CONTEXT,
                    intArrayOf(EGL10.EGL_NONE),
                )
                val surface = egl.eglCreatePbufferSurface(
                    display, configs[0],
                    intArrayOf(EGL10.EGL_WIDTH, 1, EGL10.EGL_HEIGHT, 1, EGL10.EGL_NONE),
                )
                if (egl.eglMakeCurrent(display, surface, surface, context)) {
                    renderer = GLES20.glGetString(GL10.GL_RENDERER) ?: ""
                }
                egl.eglMakeCurrent(
                    display, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_CONTEXT,
                )
                egl.eglDestroySurface(display, surface)
                egl.eglDestroyContext(display, context)
                egl.eglTerminate(display)
            } catch (_: Throwable) {
            }
        }
        thread.start()
        thread.join(1_500)
        renderer
    } catch (_: Throwable) {
        ""
    }
}
