package com.hinnka.mycamera.livephoto

import com.hinnka.mycamera.utils.PLog
import java.io.File
import java.io.FileInputStream
import java.io.FilterOutputStream
import java.io.FileOutputStream
import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.charset.StandardCharsets

/**
 * Live Photo creator using Google's Motion Photo format.
 *
 * Emits DUAL-GENERATION XMP in a single APP1 segment so both old and new
 * Google Photos readers recognize the file:
 *  - Legacy GCamera v1: MicroVideo / MicroVideoVersion / MicroVideoOffset
 *  - Modern GContainer: MotionPhoto / MotionPhotoVersion / Container:Directory
 *    with a Primary + MotionPhoto video item.
 *
 * The video is appended at the tail, so the byte-verified relationship is:
 *   MicroVideoOffset = fileEndPos - videoStartPos = appended video bytes
 * The offset is recomputed from actual byte counts after the final JPEG
 * (with injected XMP) is written and verified against the appended length.
 */
class GoogleLivePhotoCreator : LivePhotoCreator {
    private val TAG = "GoogleLivePhotoCreator"

    /** Counts every byte that flows through to the underlying stream. */
    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }
    }

    override fun create(
        jpegPath: String,
        videoPath: String,
        outputPath: String,
        presentationTimestampUs: Long
    ): Boolean {
        try {
            val jpegFile = File(jpegPath)
            val videoFile = File(videoPath)
            if (!jpegFile.exists() || !videoFile.exists()) return false

            val expectedVideoLength = videoFile.length()
            if (expectedVideoLength <= 0L) return false

            // 1. Generate XMP Metadata.
            //    MicroVideoOffset == video length because the MP4 is appended
            //    as the very last bytes of the file; the value is verified
            //    against actual byte counts below before we report success.
            val xmpData = buildMotionPhotoXmp(expectedVideoLength, presentationTimestampUs)

            return atomicWriteOutput(outputPath) { target ->
                FileOutputStream(target).use { output ->
                    val counting = CountingOutputStream(output)
                    var videoStartPos = 0L

                    FileInputStream(jpegPath).use { jpegInput ->
                        // 2. Inject dual-generation XMP and write the final JPEG
                        //    (EXIF/quality re-encode already happened upstream, so
                        //    the injected segment is computed on the final bytes).
                        if (!injectXmpToStream(jpegInput, counting, xmpData)) {
                            PLog.e(TAG, "Failed to inject XMP")
                            return@atomicWriteOutput false
                        }
                        videoStartPos = counting.count
                    }

                    // 3. Append MP4 video, counting every byte actually written.
                    var appended = 0L
                    FileInputStream(videoPath).use { videoInput ->
                        val buffer = ByteArray(8192)
                        var bytesRead: Int
                        while (videoInput.read(buffer).also { bytesRead = it } != -1) {
                            counting.write(buffer, 0, bytesRead)
                            appended += bytesRead
                        }
                    }

                    // 4. Byte-verify the offset relationship:
                    //    offset = end-of-file - start-of-video, and it must equal
                    //    the full MP4 length. Any mismatch means a truncated or
                    //    corrupted embed -> reject the file entirely.
                    if (appended != expectedVideoLength) {
                        PLog.e(
                            TAG,
                            "Video append mismatch: expected=$expectedVideoLength appended=$appended"
                        )
                        return@atomicWriteOutput false
                    }
                    if (videoStartPos + appended != counting.count) {
                        PLog.e(
                            TAG,
                            "Offset verification failed: videoStart=$videoStartPos " +
                                "appended=$appended total=${counting.count}"
                        )
                        return@atomicWriteOutput false
                    }
                    PLog.d(
                        TAG,
                        "Motion photo verified: offset=$appended " +
                            "(fileEnd=${counting.count} - videoStart=$videoStartPos)"
                    )
                }
                true
            }
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to create Google Motion Photo", e)
            return false
        }
    }

    private fun injectXmpToStream(input: FileInputStream, output: CountingOutputStream, xmpData: ByteArray): Boolean {
        val bis = BufferedInputStream(input)

        // 1. Verify SOI (FF D8)
        val b1 = bis.read()
        val b2 = bis.read()
        if (b1 != 0xFF || b2 != 0xD8) {
            PLog.e(TAG, "Invalid JPEG: missing SOI marker")
            return false
        }
        output.write(b1)
        output.write(b2)

        // 2. Inject XMP APP1 segment (first APP1, so every reader sees it).
        val xmpNamespace = "http://ns.adobe.com/xap/1.0/\u0000"
        val namespaceBytes = xmpNamespace.toByteArray(StandardCharsets.UTF_8)
        val segmentLength = 2 + namespaceBytes.size + xmpData.size

        if (segmentLength > 65535) {
            PLog.e(TAG, "XMP data too large")
            return false
        }

        output.write(0xFF)
        output.write(0xE1)
        output.write((segmentLength shr 8) and 0xFF)
        output.write(segmentLength and 0xFF)
        output.write(namespaceBytes)
        output.write(xmpData)

        // 3. Copy remaining JPEG data
        val buffer = ByteArray(8192)
        var len: Int
        while (bis.read(buffer).also { len = it } != -1) {
            output.write(buffer, 0, len)
        }
        return true
    }

    private fun buildMotionPhotoXmp(videoLength: Long, presentationTimestampUs: Long): ByteArray {
        val xmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
                <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                    <rdf:Description
                        xmlns:Camera="http://ns.google.com/photos/1.0/camera/"
                        xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                        xmlns:OpCamera="http://ns.oppo.com/photo/1.0/camera/"
                        Camera:MotionPhoto="1"
                        Camera:MotionPhotoVersion="1"
                        Camera:MotionPhotoPresentationTimestampUs="$presentationTimestampUs"
                        GCamera:MotionPhoto="1"
                        GCamera:MotionPhotoVersion="1"
                        GCamera:MotionPhotoPresentationTimestampUs="$presentationTimestampUs"
                        GCamera:MicroVideo="1"
                        GCamera:MicroVideoVersion="1"
                        GCamera:MicroVideoOffset="$videoLength"
                        GCamera:MicroVideoPresentationTimestampUs="$presentationTimestampUs"
                        OpCamera:MotionPhotoPrimaryPresentationTimestampUs="$presentationTimestampUs"
                        OpCamera:MotionPhotoOwner="AzxCam"
                        OpCamera:OLivePhotoVersion="1"
                        OpCamera:VideoLength="$videoLength"/>
                    <rdf:Description
                        xmlns:Container="http://ns.google.com/photos/1.0/container/"
                        xmlns:Item="http://ns.google.com/photos/1.0/container/item/">
                        <Container:Directory>
                            <rdf:Seq>
                                <rdf:li rdf:parseType="Resource">
                                    <Container:Item
                                        Item:Mime="image/jpeg"
                                        Item:Semantic="Primary"
                                        Item:Length="0"
                                        Item:Padding="0"/>
                                </rdf:li>
                                <rdf:li rdf:parseType="Resource">
                                    <Container:Item
                                        Item:Mime="video/mp4"
                                        Item:Semantic="MotionPhoto"
                                        Item:Length="$videoLength"/>
                                </rdf:li>
                            </rdf:Seq>
                        </Container:Directory>
                    </rdf:Description>
                </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
        return xmp.toByteArray(Charsets.UTF_8)
    }
}
