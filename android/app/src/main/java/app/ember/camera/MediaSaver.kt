package app.ember.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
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

    fun saveBitmap(ctx: Context, bmp: Bitmap): Uri {
        val uri = insert(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            "EMBER_${stamp()}.jpg", "image/jpeg", folder(false))
        ctx.contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, 97, it) }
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
