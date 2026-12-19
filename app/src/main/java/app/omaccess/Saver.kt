package app.omaccess

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import app.omaccess.core.Camera
import app.omaccess.core.Entry
import java.io.File
import java.time.ZoneId

/**
 * saving to the phone, through Android's media store: no storage permission is needed for files the app adds, and
 * they show up in every gallery app at once. everything goes to DCIM/OM-Access (the one folder Android lets both
 * photos and videos into), with the date the camera took it.
 *
 * the file streams straight from the camera into the new file; until it is complete the store keeps it hidden
 * (IS_PENDING), and a failed or stopped save is deleted, never left half-written.
 *
 * what has been saved is kept in a small list of its own (files/saved.txt), so "get new" knows without reading the
 * phone's whole media library.
 */
class Saver(private val ctx: Context) {
    private val list = File(ctx.filesDir, "saved.txt")
    private val got = HashSet<String>().apply {
        if (list.isFile) list.forEachLine { if (it.isNotBlank()) add(it) }
    }

    @Synchronized
    fun has(e: Entry) = e.key in got

    /** saves [e] from [cam]; runs on the camera thread. throws on failure (nothing is left behind) */
    fun save(cam: Camera, e: Entry, buf: ByteArray, cancelled: () -> Boolean, progress: (Long, Long) -> Unit) {
        val cr = ctx.contentResolver
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, e.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime(e))
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/OM-Access")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            e.taken?.let { put(MediaStore.MediaColumns.DATE_TAKEN, it.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()) }
        }
        val uri = runCatching { cr.insert(collection(e), v) }.getOrNull()
            // a phone whose media store won't take this kind of file as a photo (some refuse RAW) gets it in Downloads
            ?: cr.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v.apply {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/OM-Access")
            })
            ?: throw java.io.IOException("the phone wouldn't make a file for ${e.name}")
        try {
            val out = cr.openOutputStream(uri, "w") ?: throw java.io.IOException("couldn't write ${e.name}")
            out.use { cam.download(e.path, it, buf, cancelled, progress) }
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (t: Throwable) {
            runCatching { cr.delete(uri, null, null) }
            throw t
        }
        mark(e)
    }

    @Synchronized
    private fun mark(e: Entry) {
        if (got.add(e.key)) runCatching { list.appendText(e.key + "\n") }
    }

    private fun collection(e: Entry): Uri =
        if (e.isVideo) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    private fun mime(e: Entry) = when (e.ext) {
        "JPG", "JPEG" -> "image/jpeg"
        "ORF", "ORI" -> "image/x-olympus-orf"
        "MOV" -> "video/quicktime"
        "MP4" -> "video/mp4"
        "AVI" -> "video/x-msvideo"
        else -> "application/octet-stream"
    }
}
