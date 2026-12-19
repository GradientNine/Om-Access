package app.omaccess

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import app.omaccess.core.Camera
import app.omaccess.core.CameraException
import app.omaccess.core.Entry
import app.omaccess.core.Exif
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * thumbnails: in memory (a bounded cache, 16-bit pixels: the camera's thumbnails are 160 x 120 and gain nothing from
 * 32) and on disk (the camera's own JPEG bytes, so opening the gallery again doesn't ask the camera for them twice).
 * the disk copy is checked first, on the disk thread; only a miss goes to the camera. thumbnails are kept upright
 * (turned as the photo's EXIF says), in memory and on disk.
 */
class Thumbs(ctx: Context) {
    // "thumbs2": the thumbnails kept before 0.7 weren't turned upright
    private val dir = File(ctx.cacheDir, "thumbs2").apply { mkdirs() }
    private val old = File(ctx.cacheDir, "thumbs")
    private val mem = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 16).toInt().coerceAtMost(48 shl 20)) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val pending = HashSet<String>()
    private val failed = HashSet<String>()
    private val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }

    /** each photo file's own EXIF orientation, once read from its start (camera thread) */
    private val turns = ConcurrentHashMap<String, Int>()

    init {
        Jobs.disk.execute {
            old.deleteRecursively()
            trim()
        }
    }

    operator fun get(e: Entry): Bitmap? = mem.get(e.key)

    fun failed(e: Entry) = e.key in failed

    /** how many thumbnails couldn't be had, and why the last one couldn't (for the gallery's status line) */
    val failedCount get() = failed.size
    var why: String? = null
        private set

    /** after a reconnect, thumbnails that failed get another try */
    fun retryFailed() {
        failed.clear()
        why = null
    }

    /**
     * fetches [e]'s thumbnail if it isn't in memory or already on its way; [wanted] is asked again just before the
     * camera is (a tile scrolled off by then isn't fetched); [done] runs on the main thread when it arrives.
     * main thread only.
     */
    fun want(e: Entry, cam: Camera?, wanted: () -> Boolean, done: () -> Unit) {
        val key = e.key
        if (mem.get(key) != null || key in failed || !pending.add(key)) return
        val f = File(dir, name(key))
        Jobs.disk.execute {
            val b = if (f.isFile) runCatching { BitmapFactory.decodeFile(f.path, opts) }.getOrNull() else null
            Jobs.ui {
                if (b != null) {
                    mem.put(key, b)
                    pending.remove(key)
                    done()
                } else if (cam == null) {
                    pending.remove(key)
                } else {
                    fetch(e, cam, f, wanted, done)
                }
            }
        }
    }

    private fun fetch(e: Entry, cam: Camera, f: File, wanted: () -> Boolean, done: () -> Unit) {
        val key = e.key
        Jobs.cam.thumb(ThumbJob(wanted, { pending.remove(key) }) {
            var err: String? = null
            val b = try {
                get(e, cam, f)
            } catch (t: Exception) {
                err = Camera.why(t)
                null
            }
            val reason = err ?: "not a picture"
            if (b == null) Logbook.add("thumbnail ${e.name}: $reason")
            Jobs.ui {
                pending.remove(key)
                if (b != null) mem.put(key, b) else {
                    failed += key
                    why = reason
                }
                done()
            }
        })
    }

    /**
     * the thumbnail, the way that works with this camera (camera thread). first the camera's own (get_thumbnail.cgi).
     * a camera that refuses it (some answer 404 to every one) gets the same picture another way, kept for the rest of
     * the connection: the EXIF preview from the first 64 KB of the photo file itself, or failing that the camera's
     * 1024 px copy, shrunk. what was made is kept on disk, so the camera is asked once per photo.
     */
    private fun get(e: Entry, cam: Camera, f: File): Bitmap? {
        val jpeg = e.name.endsWith(".JPG", true) || e.name.endsWith(".JPEG", true)
        val raw = e.name.endsWith(".ORF", true)
        var how = if (cam === wayFor) way else OWN
        if (how == OWN && !cam.supports("get_thumbnail") && jpeg) how = HEAD
        if (how == OWN || !jpeg) {
            try {
                val bytes = withRetry { cam.thumbnail(e.path) }
                val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
                val o = orientation(cam, e, bytes, bytes.size, b.width, b.height, "thumbnails")
                if (o > 1) return Turn.upright(b, o).also { keep(it, f) }
                Jobs.disk.execute { runCatching { f.writeBytes(bytes) } }
                return b
            } catch (x: CameraException) {
                // refused, not lost: no use asking again the same way. a RAW file keeps a small JPEG preview near
                // its start too, among its maker notes: the first one in its first 64 KB that decodes
                if (raw) {
                    val head = withRetry { cam.head(e.path) }
                    val b = anyJpeg(head) ?: return null
                    return Turn.upright(b, fromFile(e, head)).also { keep(it, f) }
                }
                if (!jpeg) throw x
                if (refusedFor !== cam) {
                    refusedFor = cam
                    Logbook.add("the camera refuses thumbnails (${x.code}): taking them from the photos' EXIF instead")
                }
                how = HEAD
            }
        }
        if (how == HEAD) {
            val head = withRetry { cam.head(e.path) }
            exifPreview(head)?.let { b ->
                remember(cam, HEAD)
                return Turn.upright(b, fromFile(e, head)).also { keep(it, f) }
            }
            fromFile(e, head)
            if (!cam.supports("get_resizeimg")) return null
            Logbook.add("no EXIF preview in ${e.name}: trying the camera's 1024 px copy")
            how = RESIZED
        }
        val bytes = withRetry { cam.resized(e.path, 1024) }
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
            inSampleSize = 4
        }) ?: return null
        remember(cam, RESIZED)
        return Turn.upright(b, orientation(cam, e, bytes, bytes.size, b.width, b.height, "scaled copies"))
            .also { keep(it, f) }
    }

    /**
     * how a picture of [e] must be turned to stand upright (camera thread). [pic] is that picture's bytes (the
     * camera's thumbnail or scaled copy, [kind] for the log): its own EXIF says, if it has any. if not, the photo
     * file's does (its first 4 KB, asked for once per photo), unless that says a quarter turn and the picture is
     * already taller than wide: the camera turned it itself.
     */
    fun orientation(cam: Camera, e: Entry, pic: ByteArray, n: Int, w: Int, h: Int, kind: String): Int {
        val own = Exif.orientation(pic, n)
        if (toldFor !== cam) {
            toldFor = cam
            told.clear()
        }
        if (told.add(kind)) {
            Logbook.add(if (own != 0) "the camera's $kind carry their EXIF orientation" else
                "the camera's $kind carry no EXIF orientation: reading it from the start of each photo file")
        }
        if (own != 0) return own
        val o = turns[e.key] ?: run {
            val name = e.name.uppercase()
            if (!name.endsWith(".JPG") && !name.endsWith(".JPEG") && !name.endsWith(".ORF")) return 1
            val head = runCatching { cam.head(e.path, 4096) }.getOrElse { return 1 }
            fromFile(e, head)
        }
        return if (Exif.sideways(o) && h > w) 1 else o
    }

    /** the orientation in [head], the start of [e]'s file (1 if it says none), remembered for the photo */
    private fun fromFile(e: Entry, head: ByteArray): Int =
        Exif.orientation(head).coerceAtLeast(1).also { turns[e.key] = it }

    @Volatile private var toldFor: Camera? = null
    private val told = HashSet<String>()

    @Volatile private var refusedFor: Camera? = null
    @Volatile private var wayFor: Camera? = null
    @Volatile private var way = OWN

    private fun remember(cam: Camera, how: Int) {
        if (wayFor === cam && way == how) return
        wayFor = cam
        way = how
    }

    /** one more try after a moment for a lost or slow answer (a refusal is thrown at once) */
    private inline fun withRetry(f: () -> ByteArray): ByteArray = try {
        f()
    } catch (x: CameraException) {
        throw x
    } catch (x: java.io.IOException) {
        Thread.sleep(400)
        f()
    }

    /** a picture made here (not the camera's bytes) goes to disk as a small JPEG */
    private fun keep(b: Bitmap, f: File) {
        Jobs.disk.execute { runCatching { f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 85, it) } } }
    }

    /**
     * the preview inside a JPEG's EXIF block (APP1, right after the file's start): a second, small JPEG, found by
     * its start marker. null if there isn't one in [head].
     */
    private fun exifPreview(head: ByteArray): Bitmap? {
        if (head.size < 8 || head[0] != 0xFF.toByte() || head[1] != 0xD8.toByte()) return null
        var i = 2
        // walk the segments before the picture data, looking in each APP1
        while (i + 4 <= head.size && head[i] == 0xFF.toByte()) {
            val m = head[i + 1].toInt() and 0xFF
            if (m == 0xDA || m == 0xD9) break
            val len = ((head[i + 2].toInt() and 0xFF) shl 8) or (head[i + 3].toInt() and 0xFF)
            val end = minOf(head.size, i + 2 + len)
            if (m == 0xE1) {
                var j = i + 4
                while (j + 2 < end) {
                    if (head[j] == 0xFF.toByte() && head[j + 1] == 0xD8.toByte() && head[j + 2] == 0xFF.toByte()) {
                        BitmapFactory.decodeByteArray(head, j, end - j, opts)?.let { return it }
                    }
                    j++
                }
            }
            i += 2 + len
        }
        return null
    }

    /** the first JPEG in [head] that decodes (a few tries at most), wherever it is */
    private fun anyJpeg(head: ByteArray): Bitmap? {
        var tries = 0
        var j = 0
        while (j + 2 < head.size && tries < 8) {
            if (head[j] == 0xFF.toByte() && head[j + 1] == 0xD8.toByte() && head[j + 2] == 0xFF.toByte()) {
                tries++
                BitmapFactory.decodeByteArray(head, j, head.size - j, opts)?.let { return it }
            }
            j++
        }
        return null
    }

    /** the camera's thumbnail bytes from disk, if there (for the viewer's first, soft picture) */
    fun file(e: Entry) = File(dir, name(e.key))

    private fun name(key: String) = key.replace('/', '_').replace('|', '_') + ".jpg"

    /** keeps the disk cache under 40 MB, dropping the oldest first (a few thousand photos' worth) */
    private fun trim() {
        val files = dir.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total < 40L shl 20) return
        files.sortBy { it.lastModified() }
        for (f in files) {
            if (total < 24L shl 20) break
            total -= f.length()
            f.delete()
        }
    }

    private companion object {
        const val OWN = 0
        const val HEAD = 1
        const val RESIZED = 2
    }
}
