package app.ember.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Saves photos and videos to the phone's gallery, in the DCIM/Ember album. */
object MediaSaver {

    fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun insert(ctx: Context, collection: Uri, name: String, mime: String, folder: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return ctx.contentResolver.insert(collection, values) ?: error("Could not create $name")
    }

    private fun finish(ctx: Context, uri: Uri) {
        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        ctx.contentResolver.update(uri, done, null, null)
    }

    fun saveJpegBytes(ctx: Context, bytes: ByteArray, original: Boolean = false): Uri {
        val uri = insert(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            "EMBER_${stamp()}.jpg", "image/jpeg", folder(original))
        ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
        finish(ctx, uri)
        return uri
    }

    /**
     * Saves an edited photo. The camera details (lens, exposure, ISO, date, place) are copied from
     * the original shot so gallery apps still show them.
     */
    fun saveBitmap(ctx: Context, bmp: Bitmap, quality: Int = 100, exifFrom: ByteArray? = null): Uri {
        val tmp = File(ctx.cacheDir, "save_${System.nanoTime()}.jpg")
        try {
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
            // Ultra HDR photos carry an extra brightness map; rewriting the file could drop it.
            val hdr = Build.VERSION.SDK_INT >= 34 && bmp.hasGainmap()
            if (exifFrom != null && !hdr) {
                try { copyExif(exifFrom, tmp) } catch (_: Exception) { }
            }
            return saveFile(ctx, tmp, "image/jpeg", "jpg")
        } finally {
            tmp.delete()
        }
    }

    private val EXIF_TAGS = listOf(
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_SHUTTER_SPEED_VALUE, ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.TAG_EXPOSURE_MODE, ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_FLASH, ExifInterface.TAG_LENS_MAKE,
        ExifInterface.TAG_LENS_MODEL, ExifInterface.TAG_BRIGHTNESS_VALUE, ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
        ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP,
    )

    private fun copyExif(from: ByteArray, to: File) {
        val src = ExifInterface(ByteArrayInputStream(from))
        val dst = ExifInterface(to.absolutePath)
        for (t in EXIF_TAGS) src.getAttribute(t)?.let { dst.setAttribute(t, it) }
        dst.setAttribute(ExifInterface.TAG_SOFTWARE, "Ember")
        // The picture is already turned the right way up.
        dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        dst.saveAttributes()
    }

    /** How many degrees a saved JPEG needs turning, from its EXIF. */
    fun exifRotation(file: File): Int = try {
        when (ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    } catch (e: Exception) { 0 }

    /** Copies any finished file (a JPEG, or a RAW .dng) into the Ember album. */
    fun saveFile(ctx: Context, file: File, mime: String, ext: String, original: Boolean = false): Uri {
        val uri = insert(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            "EMBER_${stamp()}${if (original) "_original" else ""}.$ext", mime, folder(original))
        ctx.contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out, 1 shl 20) } }
        finish(ctx, uri)
        return uri
    }

    fun saveVideo(ctx: Context, file: File, original: Boolean = false): Uri {
        val uri = insert(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            "EMBER_${stamp()}${if (original) "_original" else ""}.mp4", "video/mp4", folder(original))
        ctx.contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out, 1 shl 20) } }
        finish(ctx, uri)
        return uri
    }

    private fun folder(original: Boolean) = if (original) "DCIM/Ember/Originals" else "DCIM/Ember"
}
