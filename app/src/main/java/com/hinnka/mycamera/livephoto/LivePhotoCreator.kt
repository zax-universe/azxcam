package com.hinnka.mycamera.livephoto

import java.io.File

/**
 * Interface for Live Photo creators for different device manufacturers.
 */
interface LivePhotoCreator {
    /**
     * Creates a Live Photo by combining a JPEG image and a video.
     * @param jpegPath The path to the source JPEG image.
     * @param videoPath The path to the source MP4 video.
     * @param outputPath The path where the combined Live Photo will be saved.
     * @param presentationTimestampUs The presentation timestamp of the primary frame in microseconds.
     * @return true if successful, false otherwise.
     */
    fun create(
        jpegPath: String,
        videoPath: String,
        outputPath: String,
        presentationTimestampUs: Long = 0
    ): Boolean
}

/**
 * Menulis output ke file sementara lalu me-rename ke [outputPath] hanya jika [write] sukses.
 *
 * Sebelumnya semua Creator langsung membuka FileOutputStream(outputPath): kegagalan di tengah
 * (JPEG invalid, XMP > 64 KB, disk penuh) meninggalkan file parsial yang tampak seperti foto
 * valid di galeri, dan bila outputPath == jpegPath (Oppo mendukung ini via salinan sementara)
 * JPEG asli pengguna sudah ter-truncate sebelum kegagalan terdeteksi.
 */
internal inline fun atomicWriteOutput(outputPath: String, write: (File) -> Boolean): Boolean {
    val target = File(outputPath)
    val tmp = File(target.parentFile, target.name + ".tmp")
    var committed = false
    try {
        if (!write(tmp)) return false
        committed = tmp.renameTo(target)
        return committed
    } finally {
        if (!committed) tmp.delete()
    }
}
