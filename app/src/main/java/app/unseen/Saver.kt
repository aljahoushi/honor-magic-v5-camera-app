package app.unseen

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.MediaRecorder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Everything lands in the gallery under an "Unseen" album. */
class Saver(private val context: Context) {
    private val store: ContentResolver = context.contentResolver

    private fun create(folder: String, mime: String, ext: String, tag: String): Uri {
        val video = mime.startsWith("video")
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "Unseen_${tag}_${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"))}.$ext")
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/Unseen")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val into = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        return store.insert(into, v) ?: throw IOException("The gallery refused a new file")
    }

    private fun publish(u: Uri) { store.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) }

    private fun write(u: Uri, block: (java.io.OutputStream) -> Unit) {
        try {
            (store.openOutputStream(u) ?: throw IOException("Can't write to the gallery")).use(block)
            publish(u)
        } catch (e: Exception) { store.delete(u, null, null); throw e }
    }

    fun photo(b: Bitmap, mode: Mode) = write(create("DCIM", "image/jpeg", "jpg", mode.name.lowercase())) {
        if (!b.compress(Bitmap.CompressFormat.JPEG, 96, it)) throw IOException("Couldn't encode the picture")
    }

    fun raw(i: Image, r: TotalCaptureResult, c: CameraCharacteristics, exifOrientation: Int) =
        write(create("DCIM", "image/x-adobe-dng", "dng", "raw")) { out ->
            DngCreator(c, r).use { it.setOrientation(exifOrientation); it.writeImage(out, i) }
        }

    inner class Video(w: Int, h: Int, mode: Mode) {
        private val uri = create("DCIM", "video/mp4", "mp4", mode.name.lowercase())
        private var fd: ParcelFileDescriptor? = null
        @Suppress("DEPRECATION") // the replacement constructor needs API 31
        private val rec = MediaRecorder()
        val surface get() = rec.surface!!

        init {
            try {
                fd = store.openFileDescriptor(uri, "rw")
                rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                rec.setVideoSize(w, h)
                rec.setVideoFrameRate(30)
                rec.setVideoEncodingBitRate(24_000_000)
                rec.setOutputFile(fd!!.fileDescriptor)
                rec.prepare()
                rec.start()
            } catch (e: Exception) { rec.release(); fd?.close(); store.delete(uri, null, null); throw e }
        }

        /** False when nothing usable was recorded. */
        fun finish(): Boolean {
            val ok = try { rec.stop(); true } catch (_: RuntimeException) { false } // thrown when no frame arrived
            rec.release(); fd?.close()
            if (ok) publish(uri) else store.delete(uri, null, null)
            return ok
        }
    }
}
