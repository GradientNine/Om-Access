package app.omaccess.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.net.URLEncoder

/**
 * An Olympus / OM camera on its own Wi-Fi, spoken to the way OI.Share does: plain HTTP to the camera's address, every
 * request carrying OI.Share's User-Agent (some bodies refuse anything else).
 *
 * Only java.net is used. [open] makes each connection, so the Android app can hand in its camera network's
 * openConnection: traffic then goes over the camera's Wi-Fi even while the phone keeps mobile data as its default.
 *
 * Nothing here holds a whole file in memory: downloads stream through one buffer the caller owns.
 *
 * Every request gets its own connection, closed once it is answered (`Connection: close`, as OI.Share-era clients
 * do): the cameras' small web servers don't all take a second request on a kept-open socket, and one that silently
 * ignores it would leave the app waiting out a timeout per request. On the camera's own Wi-Fi a new connection costs
 * a few milliseconds.
 */
class Camera(
    /** "192.168.0.10", or "host:port" (the fake camera in sim/ listens on a port) */
    val host: String = DEFAULT_HOST,
    private val open: (URL) -> URLConnection = { it.openConnection() },
    /** ms to wait for the camera to answer at all; short while probing networks, longer once it is known */
    var connectTimeoutMs: Int = 4000,
    var readTimeoutMs: Int = 15000,
) {
    /** told one line per request (what was asked, the answer or the error, size and time), for the app's log */
    @Volatile var log: ((String) -> Unit)? = null

    /** the camera's commands (from get_commandlist.cgi), read once by [connect]; empty until then or if it has none */
    @Volatile var commands: Set<String> = emptySet()
        private set

    /** the camera's model (from get_caminfo.cgi), or null if it doesn't say */
    @Volatile var model: String? = null
        private set

    /** what get_connectmode.cgi answered (the camera's Wi-Fi mode: private, one-time...), squashed to one line */
    @Volatile var connectMode: String? = null
        private set

    /** get_commandlist.cgi's answer as it came (its commands' parameters, such as the live view sizes, are in it) */
    @Volatile var commandXml: String? = null
        internal set

    /** "play" (the card can be read) or "rec" (live view and shooting), as the app last switched it; null before */
    @Volatile var mode: String? = null
        private set

    /**
     * the first call: who the camera is and what it can do, then playback mode (where the card can be read).
     * throws IOException if nothing answers at [host].
     */
    fun connect(): CameraInfo {
        // caminfo is the reachability test: if it fails, so does the rest, and the caller learns why
        val info = getText("/get_caminfo.cgi")
        model = Xml.firstText(info, "model")
        commandXml = runCatching { getText("/get_commandlist.cgi") }.getOrNull()
        commands = commandXml?.let { Xml.attrValues(it, "cgi", "name").toSet() } ?: emptySet()
        if (supports("get_connectmode")) connectMode = runCatching { squash(getText("/get_connectmode.cgi")) }.getOrNull()
        // older bodies need playback mode before they list the card; on the rest it does no harm (and may answer an error)
        runCatching { getText("/switch_cammode.cgi?mode=play") }
        mode = "play"
        return CameraInfo(model, commands)
    }

    // ---- live view and shooting (the protocol Olympus published for its OPC / AIR cameras, which OI.Share uses) ----

    /** the live view sizes the camera offers ("0640x0480", ...), smallest first; empty if its command list doesn't say */
    val liveSizes: List<String> get() = liveSizesIn(commandXml ?: "")

    /** shooting mode, its live view [size] ("0640x0480"): the card can't be read until [play] */
    fun rec(size: String) {
        getText("/switch_cammode.cgi?mode=rec&lvqty=$size")
        mode = "rec"
    }

    /** back to playback mode (the card can be read), if the app had left it */
    fun play() {
        if (mode == "play") return
        getText("/switch_cammode.cgi?mode=play")
        mode = "play"
    }

    /**
     * leaves playback and comes back to it, so the camera reads its card again: it seems to list the card as it was
     * when playback began, so a shot still being written as live view closed would be missing until then
     */
    fun replay() {
        getText("/switch_cammode.cgi?mode=rec")
        mode = "rec"
        play()
    }

    /** the camera starts sending its live view to this phone, as RTP packets over UDP to [port] (see [RtpJpeg]) */
    fun startLive(port: Int) {
        getText("/exec_takemisc.cgi?com=startliveview&port=$port")
    }

    fun stopLive() {
        runCatching { getText("/exec_takemisc.cgi?com=stopliveview") }
    }

    /**
     * touch AF: the AF frame to ([x], [y]) in the live view's pixels, then focus there (half press).
     * true if the camera says it focused, false if it couldn't, null if it doesn't say
     */
    fun focus(x: Int, y: Int): Boolean? {
        val p = point(x, y)
        runCatching { getText("/exec_takemotion.cgi?com=assignafframe&point=$p") }
        val r = getText("/exec_takemotion.cgi?com=takeready&point=$p")
        return when (Xml.firstText(r, "affocus")?.lowercase()) {
            "ok" -> true
            "ng" -> false
            else -> null
        }
    }

    /**
     * takes a picture (onto the camera's card), as a full press and release of the shutter button. the camera's
     * answer to the press: with exec_takemotion, `<take>ok|ng</take><affocus>ok|ng</affocus>` (empty otherwise)
     */
    fun shoot(): String {
        return if (supports("exec_takemotion")) {
            val a = getText("/exec_takemotion.cgi?com=starttake")
            runCatching { getText("/exec_takemotion.cgi?com=stoptake") }
            a
        } else {
            val a = getText("/exec_shutter.cgi?com=1st2ndpush")
            runCatching { getText("/exec_shutter.cgi?com=2nd1strelease") }
            a
        }
    }

    /** get_dcffilenum.cgi's answer (the camera's file numbering), squashed to one line; null if it has none */
    fun fileNumber(): String? =
        if (!supports("get_dcffilenum")) null
        else runCatching { getText("/get_dcffilenum.cgi").replace(Regex("\\s+"), " ").trim() }.getOrNull()

    /**
     * the values a command's com parameter takes, from the command list (exec_takemotion's: assignafframe, starttake,
     * ...); empty if the list doesn't say
     */
    fun paramsOf(cgi: String): List<String> {
        val xml = commandXml ?: return emptyList()
        val block = Regex("<cgi\\s+name\\s*=\\s*[\"']" + Regex.escape(cgi) + "[\"'][\\s\\S]*?</cgi>").find(xml)?.value
            ?: return emptyList()
        return Xml.attrValues(block, "param1", "name")
    }

    /**
     * a record command pair, if the command list has one: (cgi, start, stop), a pair of com values with "movie" or
     * "rec" in them under exec_takemisc or exec_takemotion (the E-M1's startmovietake / stopmovietake). on the E-M1 it
     * answers but records nothing in a photo mode, so a movie is always made in takemode movie
     */
    val movieCommand: Triple<String, String, String>? get() = run {
        for (cgi in listOf("exec_takemisc", "exec_takemotion")) {
            val ps = paramsOf(cgi)
            fun find(verb: String) = ps.firstOrNull { p ->
                val l = p.lowercase()
                l.startsWith(verb) && ("movie" in l || "rec" in l)
            }
            val start = find("start") ?: continue
            val stop = find("stop") ?: continue
            return@run Triple(cgi, start, stop)
        }
        null
    }

    /**
     * a movie, with takemode movie: [viaRecord] uses the record command pair ([movieCommand]); otherwise the same
     * press as a picture starts recording onto the card, and the release, sent on its own, stops it ([stopMovie])
     */
    fun startMovie(viaRecord: Boolean = movieCommand != null) {
        val m = movieCommand?.takeIf { viaRecord }
        getText(if (m != null) "/${m.first}.cgi?com=${m.second}" else "/exec_takemotion.cgi?com=starttake")
    }

    fun stopMovie(viaRecord: Boolean = movieCommand != null) {
        val m = movieCommand?.takeIf { viaRecord }
        getText(if (m != null) "/${m.first}.cgi?com=${m.third}" else "/exec_takemotion.cgi?com=stoptake")
    }

    /** the card's free space as the camera words it (get_unusedcapacity), or null: compared before and after a movie */
    fun freeSpace(): String? =
        if (!supports("get_unusedcapacity")) null
        else runCatching { getText("/get_unusedcapacity.cgi").replace(Regex("\\s+"), " ").trim() }.getOrNull()

    /** the shooting settings (mode, aperture, shutter speed, ISO, ...), their values and choices; shooting mode only */
    fun props(): List<Prop> = Prop.parse(getText("/get_camprop.cgi?com=desc&propname=desclist"))

    fun setProp(name: String, value: String) {
        post("/set_camprop.cgi?com=set&propname=" + enc(name), "<?xml version=\"1.0\"?>\r\n<set>\r\n<value>${Xml.escape(value)}</value>\r\n</set>\r\n")
    }

    /** a POST (set_camprop's way), the answer's text */
    fun post(pathAndQuery: String, body: String): String {
        val t0 = System.nanoTime()
        val c = request(pathAndQuery, readTimeoutMs, t0, body.toByteArray(Charsets.UTF_8))
        try {
            val b = c.inputStream.use { readAll(it, c.contentLengthLong) }
            note("POST $pathAndQuery", "200 · ${kb(b.size.toLong())}", t0)
            return String(b, Charsets.UTF_8)
        } finally {
            c.disconnect()
        }
    }

    /**
     * the camera is in One-Time connect mode: it lists the whole card but serves only the photos marked for sharing
     * (share order), answering 404 to the rest, thumbnails included (seen on an E-M1). [listReserved] lists those.
     */
    val oneTime get() = connectMode?.contains("onetime", ignoreCase = true) == true

    /** the photos marked for sharing (share order), the only ones a One-Time connection hands over */
    fun listReserved(): List<Entry> {
        val t = getText("/get_rsvimglist.cgi")
        // its exact form isn't documented: keep the start in the log, to check against a real camera
        log?.invoke("share-order list: " + squash(t).take(160))
        return ImgList.parse(t)
    }

    /** whether the camera lists [cgi] (a camera that sent no list is assumed to have everything) */
    fun supports(cgi: String) = commands.isEmpty() || cgi in commands

    /** one folder's entries (files and sub-folders), in the camera's order */
    fun list(dir: String): List<Entry> = ImgList.parse(getText("/get_imglist.cgi?DIR=" + enc(dir)))

    /**
     * every file on the card under [root] (normally /DCIM): its files, then each folder's (100OLYMP, 101OLYMP, …).
     * a folder that fails to list is skipped rather than ending the whole list.
     */
    fun listAll(root: String = "/DCIM"): List<Entry> {
        val out = ArrayList<Entry>()
        val top = list(root)
        for (e in top) if (!e.isDir) out += e
        for (d in top) if (d.isDir) {
            val files = runCatching { list(d.path) }.getOrNull() ?: continue
            for (e in files) if (!e.isDir) out += e
        }
        return out
    }

    /** the camera's small thumbnail (a JPEG, about 160 x 120): a few KB, so it gets a short wait */
    fun thumbnail(path: String): ByteArray = getBytes("/get_thumbnail.cgi?DIR=" + enc(path), THUMB_TIMEOUT_MS)

    /**
     * the first [max] bytes of a file, then the connection is dropped: a JPEG's start holds its EXIF block, and in
     * it the same small preview get_thumbnail.cgi would give
     */
    fun head(path: String, max: Int = 64 * 1024): ByteArray {
        val t0 = System.nanoTime()
        val c = request(path, THUMB_TIMEOUT_MS, t0)
        try {
            val b = ByteArray(max)
            var n = 0
            c.inputStream.use { input ->
                while (n < max) {
                    val r = input.read(b, n, max - n)
                    if (r < 0) break
                    n += r
                }
            }
            note(path, "200 · first ${kb(n.toLong())}", t0)
            return if (n == max) b else b.copyOf(n)
        } catch (e: IOException) {
            note(path, "200, then ${why(e)}", t0)
            throw e
        } finally {
            c.disconnect()
        }
    }

    /**
     * a JPEG the camera scales down itself: [size] is the long side, the nearest of [RESIZE_SIZES]. far quicker than the
     * original for looking at a photo. RAW files have no resized copy on most bodies: use [thumbnail] for those.
     */
    fun resized(path: String, size: Int = 2048): ByteArray =
        getBytes("/get_resizeimg.cgi?DIR=" + enc(path) + "&size=" + nearestSize(size))

    /**
     * streams the original file into [out] through [buf]. [progress] gets the bytes so far and the total (-1 if unknown).
     * returns the number of bytes written. [cancelled] is checked between reads; a cancel throws [CancelledException].
     */
    fun download(
        path: String,
        out: OutputStream,
        buf: ByteArray = ByteArray(64 * 1024),
        cancelled: () -> Boolean = { false },
        progress: (Long, Long) -> Unit = { _, _ -> },
    ): Long {
        val t0 = System.nanoTime()
        val c = request(path, readTimeoutMs, t0)
        var ok = false
        var n = 0L
        try {
            val total = c.contentLengthLong
            c.inputStream.use { input ->
                while (true) {
                    if (cancelled()) throw CancelledException()
                    val r = input.read(buf)
                    if (r < 0) break
                    out.write(buf, 0, r)
                    n += r
                    progress(n, total)
                }
                if (total >= 0 && n != total) throw IOException("short read: $n of $total bytes")
                ok = true
                note(path, "200 · ${kb(n)}", t0)
                return n
            }
        } catch (e: IOException) {
            note(path, "failed after ${kb(n)}: ${why(e)}", t0)
            throw e
        } finally {
            c.disconnect()
        }
    }

    /** turns the camera off (it ends its Wi-Fi too) */
    fun powerOff() {
        runCatching { getText("/exec_pwoff.cgi") }
    }

    fun getText(pathAndQuery: String): String = String(getBytes(pathAndQuery), Charsets.UTF_8)

    fun getBytes(pathAndQuery: String, readMs: Int = readTimeoutMs): ByteArray {
        val t0 = System.nanoTime()
        val c = request(pathAndQuery, readMs, t0)
        try {
            val b = c.inputStream.use { readAll(it, c.contentLengthLong) }
            note(pathAndQuery, "200 · ${kb(b.size.toLong())}", t0)
            return b
        } catch (e: IOException) {
            note(pathAndQuery, "200, then ${why(e)}", t0)
            throw e
        } finally {
            c.disconnect()
        }
    }

    private fun note(what: String, result: String, t0: Long) {
        log?.invoke("$what : $result · ${(System.nanoTime() - t0) / 1_000_000} ms")
    }

    private fun request(pathAndQuery: String, readMs: Int, t0: Long, body: ByteArray? = null): HttpURLConnection {
        val url = try {
            URI.create("http://$host$pathAndQuery").toURL()
        } catch (e: IllegalArgumentException) {
            throw IOException("not a camera address: $host")
        }
        val c = open(url) as HttpURLConnection
        c.connectTimeout = connectTimeoutMs
        c.readTimeout = readMs
        c.useCaches = false
        c.instanceFollowRedirects = false
        c.setRequestProperty("User-Agent", USER_AGENT)
        c.setRequestProperty("Connection", "close")
        val code = try {
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "text/plain;charset=utf-8")
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            c.responseCode
        } catch (e: IOException) {
            c.disconnect()
            note(pathAndQuery, why(e), t0)
            throw e
        }
        if (code != 200) {
            // the camera's own words, if it sent any (520 comes with an errorcode)
            val said = runCatching { c.errorStream?.use { e -> squash(String(readUpTo(e, 300), Charsets.UTF_8)) } }.getOrNull()
            c.disconnect()
            note(pathAndQuery, if (said.isNullOrEmpty()) "$code" else "$code: $said", t0)
            throw CameraException(code, pathAndQuery)
        }
        return c
    }

    companion object {
        const val DEFAULT_HOST = "192.168.0.10"
        const val USER_AGENT = "OI.Share v2"
        val RESIZE_SIZES = intArrayOf(1024, 1600, 1920, 2048)
        const val THUMB_TIMEOUT_MS = 6000

        /** an error as one short line: the kind of failure and its message */
        fun why(e: Throwable): String {
            val m = e.message?.takeIf { it.isNotBlank() }
            return if (e is CameraException) m!! else e.javaClass.simpleName + (m?.let { ": $it" } ?: "")
        }

        /** text on one line, markup's whitespace collapsed */
        fun squash(t: String) = t.replace(Regex("\\s+"), " ").trim()

        private fun readUpTo(input: InputStream, max: Int): ByteArray {
            val b = ByteArray(max)
            var n = 0
            while (n < max) {
                val r = input.read(b, n, max - n)
                if (r < 0) break
                n += r
            }
            return b.copyOf(n)
        }

        private fun kb(n: Long) = if (n >= 10_000) "${n / 1000} KB" else "$n B"

        fun nearestSize(size: Int) = RESIZE_SIZES.minBy { kotlin.math.abs(it - size) }

        /** the live view sizes in a command list: the WWWWxHHHH values under switch_cammode, smallest first */
        fun liveSizesIn(xml: String): List<String> {
            val block = Regex("<cgi\\s+name\\s*=\\s*[\"']switch_cammode[\"'][\\s\\S]*?</cgi>").find(xml)?.value ?: return emptyList()
            return Regex("\\b\\d{4}x\\d{4}\\b").findAll(block).map { it.value }.distinct()
                .sortedBy { it.substring(0, 4).toInt() }.toList()
        }

        /** a point in the live view's pixels, as the camera writes it: 0320x0240 */
        fun point(x: Int, y: Int) = String.format(java.util.Locale.ROOT, "%04dx%04d", x.coerceIn(0, 9999), y.coerceIn(0, 9999))

        // the camera wants the path's slashes as they are; URLEncoder would turn them into %2F
        private fun enc(path: String) = URLEncoder.encode(path, "UTF-8").replace("%2F", "/")

        private fun readAll(input: InputStream, length: Long): ByteArray {
            if (length in 0..Int.MAX_VALUE) {
                val b = ByteArray(length.toInt())
                var off = 0
                while (off < b.size) {
                    val r = input.read(b, off, b.size - off)
                    if (r < 0) throw IOException("short read: $off of ${b.size} bytes")
                    off += r
                }
                return b
            }
            return input.readBytes()
        }
    }
}

data class CameraInfo(val model: String?, val commands: Set<String>)

class CameraException(val code: Int, val request: String) : IOException("camera answered $code to $request")

class CancelledException : IOException("cancelled")
