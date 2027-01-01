package app.unseen

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Gainmap
import android.media.ExifInterface
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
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

    private fun write(u: Uri, block: (java.io.OutputStream) -> Unit): Uri {
        try {
            (store.openOutputStream(u) ?: throw IOException("Can't write to the gallery")).use(block)
            publish(u)
            return u
        } catch (e: Exception) { store.delete(u, null, null); throw e }
    }

    fun photo(b: Bitmap, mode: Mode) = write(create("DCIM", "image/jpeg", "jpg", mode.name.lowercase())) {
        if (!b.compress(Bitmap.CompressFormat.JPEG, 96, it)) throw IOException("Couldn't encode the picture")
    }

    /** The finished picture, with its HDR layer where the phone supports it, and full camera details. */
    fun print(p: Print, s: Shot): Uri {
        val u = create("DCIM", "image/jpeg", "jpg", "photo")
        try {
            val glow = p.glow
            if (glow != null && Build.VERSION.SDK_INT >= 34) p.bitmap.gainmap = Gainmap(glow).apply {
                setRatioMin(1f, 1f, 1f); setRatioMax(4f, 4f, 4f); setGamma(1f, 1f, 1f)
                setEpsilonSdr(0f, 0f, 0f); setEpsilonHdr(0f, 0f, 0f)
                minDisplayRatioForHdrTransition = 1f; displayRatioForFullHdr = 4f
            }
            (store.openOutputStream(u) ?: throw IOException("Can't write to the gallery")).use {
                if (!p.bitmap.compress(Bitmap.CompressFormat.JPEG, 97, it)) throw IOException("Couldn't encode the picture")
            }
            store.openFileDescriptor(u, "rw")?.use { fd ->
                ExifInterface(fd.fileDescriptor).apply {
                    setAttribute(ExifInterface.TAG_ORIENTATION, orientation(s.degrees).toString())
                    setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER); setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
                    setAttribute(ExifInterface.TAG_SOFTWARE, "Unseen, ${p.frames} RAW frames merged")
                    val now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss"))
                    setAttribute(ExifInterface.TAG_DATETIME, now); setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, now)
                    setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, s.iso.toString()); setAttribute(ExifInterface.TAG_EXPOSURE_TIME, s.seconds.toString())
                    setAttribute(ExifInterface.TAG_F_NUMBER, s.aperture.toString()); setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(s.focal * 1000).toInt()}/1000")
                }.saveAttributes()
            }
            publish(u)
            return u
        } catch (e: Exception) { store.delete(u, null, null); throw e }
    }

    fun jpeg(bytes: ByteArray) = write(create("DCIM", "image/jpeg", "jpg", "phone")) { it.write(bytes) }

    fun dng(s: Shot, w: Int, h: Int, pixels: ((ByteArray, Int) -> Unit) -> Unit) = write(create("DCIM", "image/x-adobe-dng", "dng", "raw")) {
        DngFile(Build.MANUFACTURER, Build.MODEL).write(it, w, h, s.colorMatrix, s.illuminant, s.neutral, Darkroom.baseline(s),
            orientation(s.degrees), s.iso, s.seconds, s.aperture, s.focal, pixels)
    }

    private fun orientation(degrees: Int) = when (degrees) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    inner class Video(w: Int, h: Int, mode: Mode, sound: Boolean) {
        val uri = create("DCIM", "video/mp4", "mp4", mode.name.lowercase())
        private var fd: ParcelFileDescriptor? = null
        @Suppress("DEPRECATION") // the replacement constructor needs API 31
        private val rec = MediaRecorder()
        val surface get() = rec.surface!!

        init {
            try {
                fd = store.openFileDescriptor(uri, "rw")
                if (sound) rec.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                if (sound) {
                    rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC); rec.setAudioEncodingBitRate(192_000); rec.setAudioSamplingRate(48_000); rec.setAudioChannels(2)
                }
                rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                rec.setVideoSize(w, h)
                rec.setVideoFrameRate(30)
                rec.setVideoEncodingBitRate(w * h * 14)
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
