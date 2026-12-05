package com.hinnka.mycamera.utils

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Global uncaught-exception logger. Writes every crash (any thread, including GL
 * threads that throw through the default dispatcher) to
 * /data/data/<pkg>/files/crash/crash-<timestamp>.txt, keeps the newest 5 files,
 * then delegates to the previous default handler so the app still force-closes
 * (users expect the restart) but the crash is recorded for sharing via
 * Settings > Laporan crash.
 */
object CrashLogger {

    private const val TAG = "CrashLogger"
    private const val KEEP_COUNT = 5
    private const val DIR_NAME = "crash"

    @Volatile
    var lastCameraCondition: String = "not captured yet"
        private set

    /** Live snapshot of camera state; updated from Application preference collector. */
    fun setCameraCondition(condition: String) {
        lastCameraCondition = condition
    }

    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrashFile(context, thread, throwable)
            } catch (e: Throwable) {
                PLog.e(TAG, "Failed to write crash file", e)
            }
            previous?.uncaughtException(thread, throwable)
        }
        PLog.i(TAG, "CrashLogger installed")
    }

    fun crashDir(context: Context): File = File(context.filesDir, DIR_NAME)

    fun listCrashFiles(context: Context): List<File> =
        crashDir(context).listFiles { f -> f.name.startsWith("crash-") && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

    fun readCrashFile(context: Context, name: String): String? =
        File(crashDir(context), name).takeIf { it.exists() && it.name.startsWith("crash-") }?.readText()

    fun clear(context: Context) {
        listCrashFiles(context).forEach { it.delete() }
    }

    private fun writeCrashFile(context: Context, thread: Thread, throwable: Throwable) {
        val dir = crashDir(context)
        if (!dir.exists()) dir.mkdirs()
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "crash-$timestamp.txt")
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val content = buildString {
            appendLine("=== AzxCam crash report ===")
            appendLine("time: $timestamp")
            appendLine("app version: ${try {
                context.packageManager.getPackageInfo(context.packageName, 0).let {
                    "${it.versionName} (${if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode})"
                }
            } catch (e: Exception) { "unknown" }}")
            appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
            appendLine("thread: ${thread.name} (id=${thread.id}, ${if (thread.isDaemon) "daemon" else "user"})")
            appendLine("camera condition: $lastCameraCondition")
            appendLine()
            appendLine("--- stack trace ---")
            appendLine(sw.toString())
        }
        file.writeText(content)
        PLog.i(TAG, "Crash written to ${file.absolutePath}")

        // Keep only the newest KEEP_COUNT files.
        val files = listCrashFiles(context)
        if (files.size > KEEP_COUNT) {
            files.drop(KEEP_COUNT).forEach {
                try { it.delete() } catch (_: Exception) {}
            }
        }
    }
}
