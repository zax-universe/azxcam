package com.hinnka.mycamera.ui.gallery

import android.content.Context
import android.media.MediaMetadataRetriever
import com.hinnka.mycamera.gallery.MediaData
import com.hinnka.mycamera.livephoto.MotionPhotoWriter
import com.hinnka.mycamera.utils.PLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

/**
 * Lightweight on-demand Motion Photo video extraction for the gallery detail
 * player. Only called when the app has no internally generated video sidecar
 * (system-tab photos from Google / OPPO / Samsung cameras). The extracted
 * video is cached in the app cache dir so repeated holds on the same photo
 * do not re-parse the JPEG.
 */
object MotionPhotoPlayback {

    private const val TAG = "MotionPhotoPlayback"
    private const val CACHE_DIR = "motion_photo_video"

    data class ExtractedVideo(
        val file: File,
        val presentationTimestampUs: Long
    )

    fun cachedVideo(context: Context, photoId: String): File? {
        val file = File(File(context.cacheDir, CACHE_DIR), "$photoId.mp4")
        return file.takeIf { it.exists() && it.length() > 0L }
    }

    /**
     * Extracts the embedded video from a motion photo JPEG into the cache dir.
     * Returns null when the JPEG carries no recognizable motion photo payload.
     */
    suspend fun extract(context: Context, photo: MediaData): ExtractedVideo? = withContext(Dispatchers.IO) {
        val cacheDir = File(context.cacheDir, CACHE_DIR).apply { mkdirs() }
        val outputFile = File(cacheDir, "${photo.id}.mp4")

        // Resolve a readable source JPEG. Prefer a real file path so the parser
        // can seek; otherwise copy the content stream to a temp file.
        val sourceFile = resolveSourceFile(context, photo)
            ?: return@withContext null.also {
                PLog.d(TAG, "No readable source JPEG for motion photo ${photo.id}")
            }

        val ok = try {
            MotionPhotoWriter.extractVideo(sourceFile.absolutePath, outputFile.absolutePath)
        } catch (e: Exception) {
            PLog.w(TAG, "Motion photo extraction failed for ${photo.id}", e)
            false
        }
        if (!ok || !outputFile.exists() || outputFile.length() <= 0L) {
            outputFile.delete()
            return@withContext null
        }

        val timestamp = try {
            MotionPhotoWriter.getPresentationTimestampUs(sourceFile.absolutePath)
        } catch (_: Exception) {
            -1L
        }

        ExtractedVideo(
            file = outputFile,
            presentationTimestampUs = timestamp.coerceAtLeast(0L)
        )
    }

    /**
     * Best-effort fps probe on the extracted motion video. Runs only when the
     * info bar is expanded so it costs nothing during normal browsing.
     */
    suspend fun probeVideoFps(videoFile: File?): Int? = withContext(Dispatchers.IO) {
        if (videoFile == null || !videoFile.exists()) return@withContext null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoFile.absolutePath)
            val captureFps = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE
            )?.toFloatOrNull()
            if (captureFps != null && captureFps > 0f) {
                return@withContext captureFps.roundToInt()
            }
            val frameCount = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT
            )?.toIntOrNull() ?: 0
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toFloatOrNull() ?: 0f
            if (frameCount > 0 && durationMs > 0f) {
                ((frameCount / durationMs) * 1000f).roundToInt().takeIf { it in 1..240 }
            } else {
                null
            }
        } catch (e: Exception) {
            PLog.d(TAG, "fps probe failed: ${e.message}")
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveSourceFile(context: Context, photo: MediaData): File? {
        val candidates = listOfNotNull(photo.uri, photo.sourceUri)
        for (uri in candidates) {
            if (uri.scheme == null || uri.scheme == "file") {
                val file = uri.path?.let(::File)
                if (file != null && file.exists()) return file
            }
        }
        for (uri in candidates) {
            if (uri.scheme == "content") {
                val temp = File(File(context.cacheDir, CACHE_DIR), "${photo.id}_source.jpg")
                try {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(temp).use { output ->
                            input.copyTo(output, 64 * 1024)
                        }
                    } ?: continue
                    if (temp.length() > 0L) return temp
                } catch (e: Exception) {
                    PLog.d(TAG, "content copy failed for ${photo.id}: ${e.message}")
                }
                temp.delete()
            }
        }
        return null
    }
}
