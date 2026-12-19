package app.omaccess

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File

/**
 * the phone's media store, as far as the app uses it: insert makes a row and an empty file, openFile writes it,
 * update clears IS_PENDING, delete removes both. Robolectric has none of its own.
 */
class FakeMedia : ContentProvider() {
    class Row(val values: ContentValues, val file: File)

    companion object {
        val rows = LinkedHashMap<Uri, Row>()
        val dir: File = File("build/fake_media/${android.os.Build.VERSION.SDK_INT}").apply { deleteRecursively(); mkdirs() }
        private var next = 1
    }

    override fun onCreate() = true

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        val v = ContentValues(values)
        val path = v.getAsString(MediaStore.MediaColumns.RELATIVE_PATH) + "/" + v.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
        val f = File(dir, path).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(0)) }
        val id = Uri.withAppendedPath(uri, "${next++}")
        synchronized(rows) { rows[id] = Row(v, f) }
        return id
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val r = synchronized(rows) { rows[uri] } ?: throw java.io.FileNotFoundException("$uri")
        return ParcelFileDescriptor.open(r.file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun update(uri: Uri, values: ContentValues?, sel: String?, args: Array<out String>?): Int {
        val r = synchronized(rows) { rows[uri] } ?: return 0
        r.values.putAll(values)
        return 1
    }

    override fun delete(uri: Uri, sel: String?, args: Array<out String>?): Int {
        val r = synchronized(rows) { rows.remove(uri) } ?: return 0
        r.file.delete()
        return 1
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
}
