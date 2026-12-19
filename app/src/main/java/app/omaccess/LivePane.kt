package app.omaccess

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Process
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import app.omaccess.core.Camera
import app.omaccess.core.LiveReceiver
import app.omaccess.core.Prop
import kotlin.math.abs

/**
 * live view, in its window: the camera's picture, its shooting settings under it (mode, shutter, aperture, ISO,
 * exposure compensation, white balance: tap one, then pick from the row of choices), and the shutter, a small round
 * button low down. [ photo ] [ video ] over it say what it does: a picture, or a movie started and stopped in
 * whatever mode the camera is in (see [film]), a timer on the picture meanwhile. a tap on the picture focuses there;
 * [ rotate ] lays it all sideways.
 *
 * held sideways (its window then fills the screen), the picture takes the whole height, the controls beside it with
 * their own [ close ].
 *
 * the picture comes as JPEG frames over UDP ([LiveReceiver]); a thread of its own decodes the newest into one of
 * three bitmaps that go round (one drawn, one ready, one being decoded), so nothing is allocated per frame and a frame
 * the decoder can't keep up with is skipped rather than queued. it runs only while the window is open and the app is
 * in front; then the camera goes back to playback mode, where the card can be read.
 */
@SuppressLint("ViewConstructor")
class LivePane(ctx: Context, private val act: MainActivity) : View(ctx), Pane {
    // ---- the picture ----
    private val lock = Object()
    private val bmps = arrayOfNulls<Bitmap>(3)
    private var ready = -1 // the newest decoded (under lock)
    private var drawn = -1 // the one drawn last (under lock)

    /** frames decoded since the app started (for the tests) */
    @Volatile var decoded = 0L
        private set
    @Volatile private var frameW = 0
    @Volatile private var frameH = 0

    /** rows cut from the top and bottom of each bitmap: the black bands round a movie's 16:9 picture (see [bands]) */
    private val cuts = IntArray(3)
    @Volatile private var cut = 0

    /** in movie mode (the decoder looks for the bands only then) */
    @Volatile private var filmNow = false
    private val src = Rect()

    private var rx: LiveReceiver? = null
    private var running = false
    private var gen = 0
    private var startedAt = 0L
    private var firstAt = 0L
    private var nudged = 0L
    private var size = ""

    /** started, and should start again when the app comes back to the front */
    private var wanted = false

    // ---- what shows ----
    private var message: String? = null
    private var messageFrames = -1L // a waiting message goes once a frame newer than this is drawn
    private var note: String? = null
    private var noteUntil = 0L
    private val cells = ArrayList<Cell>()
    private var open = -1
    private var pickX = 0f
    private var afX = -1f
    private var afY = 0f
    private var afState = 0
    private var afAt = 0L
    private var flashAt = -1L
    private var shooting = false
    private var pressed = false

    // ---- video ----
    /** the camera can record from here: a record command of its own, or a movie mode the app can set */
    private var canFilm = false
    private var recording = false
    private var recAt = 0L

    /** the card's free space when the recording began ([Camera.freeSpace]), null if the camera can't say */
    private var freeBefore: String? = null
    private var recBusy = false

    /** how the recording under way was started ([Camera.startMovie]'s viaRecord), so it stops the same way */
    private var recVia = false

    /** the recording put the camera into movie mode, and it goes back to [stillMode] when it stops */
    private var flipped = false

    /** the still mode to go back to from movie mode */
    private var stillMode = "P"
    private var modesLogged = false

    /** [ video ] is chosen: the shutter records (the camera stays in its mode; see [film]) */
    private var videoMode = false
    private val photoB = Btn("photo")
    private val videoB = Btn("video")
    private val closeB = Btn("close")
    private val turnB = Btn("rotate")
    private val btnP = Ui.text(Ui.euro, Ui.INK)
    private var downBtn: Btn? = null

    private val recTick = Runnable { invalidate() }

    /** the camera is in movie mode (set on the camera, or for a recording) */
    private val filming get() = cells.firstOrNull { it.name == "takemode" }?.value == "movie"

    private val img = RectF()
    private val pickR = RectF()
    private val shutR = RectF()
    private var itemX = FloatArray(0)
    private var itemW = FloatArray(0)

    private val imgP = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint()
    private val label = Ui.text(Ui.euro, Ui.GREY)
    private val value = Ui.text(Ui.euro, Ui.INK)
    private val small = Ui.text(Ui.euro, Ui.WHITE)
    private val line = Ui.line(Ui.ACC2)
    private val ring = Ui.line(Ui.INK)
    private val path = Path()

    private class Cell(val name: String, val label: String) {
        val r = RectF()
        var value = ""
        var settable = false
        var choices: List<String> = emptyList()
    }

    init {
        contentDescription = "live view"
    }

    // ---- running ----
    override fun shown() {
        wanted = true
        start()
    }

    override fun hidden() {
        wanted = false
        stop()
        open = -1
    }

    /** the app went to the back: the camera stops sending (it comes back with [resume]) */
    fun pause() = stop()

    fun resume() {
        if (wanted) start()
    }

    /** the camera went away */
    fun lost() {
        stop()
        setMessage(act.link.lastError ?: "not connected", false)
    }

    fun back(): Boolean {
        if (open < 0) return false
        open = -1
        invalidate()
        return true
    }

    private fun start() {
        if (running) return
        val cam = act.link.camera ?: return setMessage("not connected", false)
        val r = try {
            LiveReceiver { act.link.bind(it) }
        } catch (e: Exception) {
            return setMessage("couldn't open a port for the picture: ${Camera.why(e)}", false)
        }
        running = true
        val g = ++gen
        rx = r
        r.start()
        Thread({ decodeLoop(r, g) }, "decode").apply { isDaemon = true }.start()
        startedAt = SystemClock.uptimeMillis()
        firstAt = 0
        nudged = 0
        modesLogged = false
        size = act.liveSize(cam)
        setMessage("starting live view…", true)
        act.keepOn("live", true)
        Jobs.cam.now {
            if (g != gen) return@now
            val res = runCatching {
                cam.rec(size)
                val p = runCatching { cam.props() }.getOrNull()
                cam.startLive(r.port)
                p
            }
            Jobs.ui {
                if (g != gen) return@ui
                res.onSuccess { p ->
                    Logbook.add("live view: $size asked for, to port ${r.port}")
                    if (p != null) setProps(p) else say("the camera's settings couldn't be read")
                }.onFailure { setMessage("the camera wouldn't start live view: ${Camera.why(it)}", false) }
            }
        }
        removeCallbacks(watch)
        postDelayed(watch, 1000)
    }

    private fun stop() {
        if (!running) return
        running = false
        gen++
        removeCallbacks(watch)
        // a movie still recording stops first (onto the card), before the camera leaves shooting mode
        val rec = recording
        val via = recVia
        val back = if (flipped) stillMode else null
        recording = false
        recBusy = false
        flipped = false
        val r = rx
        rx = null
        if (r != null) {
            r.stop()
            val s = (SystemClock.uptimeMillis() - startedAt) / 1000f
            Logbook.add(
                "live view: ${r.frames} frames in ${"%.0f".format(s)} s (${"%.1f".format(r.frames / s.coerceAtLeast(.1f))} a second), " +
                    "${r.broken} lost, ${r.slot.skipped} skipped, ${r.packets} packets",
            )
        }
        act.keepOn("live", false)
        if (rec) act.shotTaken()
        val cam = act.link.camera ?: return
        Jobs.cam.now {
            if (rec) runCatching { cam.stopMovie(via) }.onSuccess { Logbook.add("movie: stopped, as live view closed") }
            if (back != null) runCatching { cam.setProp("takemode", back) }
            cam.stopLive()
            runCatching { cam.play() }
        }
    }

    /** checks on the picture once a second: says so if none comes, and asks the camera again */
    private val watch = object : Runnable {
        override fun run() {
            val r = rx ?: return
            val now = SystemClock.uptimeMillis()
            if (r.frames > 0) {
                if (firstAt == 0L) {
                    firstAt = now
                    Logbook.add("live view: first frame after ${now - startedAt} ms, ${frameW}x$frameH; RTP: ${r.firstHeader}")
                }
                val quiet = (System.nanoTime() - r.lastFrameNs) / 1_000_000 > 3000
                if (quiet && now - nudged > 5000) {
                    nudged = now
                    Logbook.add("live view: no frame for 3 s (${r.packets} packets so far), asking again")
                    setMessage("the picture stopped · asking the camera again", true)
                    again(r)
                }
            } else if (now - startedAt > 4000 && now - nudged > 5000) {
                nudged = now
                Logbook.add("live view: no frame after ${(now - startedAt) / 1000} s: ${r.packets} packets, ${r.broken} broken" +
                    (r.error?.let { ", $it" } ?: "") + (r.firstHeader?.let { "; RTP: $it" } ?: ""))
                setMessage(if (r.packets == 0L) "no picture from the camera yet" else "the picture isn't coming through whole", true)
                again(r)
            }
            postDelayed(this, 1000)
        }
    }

    private fun again(r: LiveReceiver) {
        val cam = act.link.camera ?: return
        val g = gen
        Jobs.cam.now { if (g == gen) runCatching { cam.startLive(r.port) } }
    }

    /** the decoder's thread: the newest frame into a bitmap no one is drawing, then it becomes the one to draw */
    private fun decodeLoop(r: LiveReceiver, g: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        val o = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bad = 0
        while (g == gen) {
            val n = r.slot.take(500)
            if (n < 0) continue
            val i = synchronized(lock) { (0..2).first { it != ready && it != drawn } }
            o.inBitmap = bmps[i]
            var b = try {
                BitmapFactory.decodeByteArray(r.slot.frame, 0, n, o)
            } catch (e: IllegalArgumentException) {
                null // the frame's size changed: the old bitmap won't take it
            }
            if (b == null && o.inBitmap != null) {
                o.inBitmap = null
                b = BitmapFactory.decodeByteArray(r.slot.frame, 0, n, o)
            }
            if (b == null) {
                if (bad++ == 0) Logbook.add("live view: a frame wouldn't decode (${n} bytes)")
                continue
            }
            val k = if (filmNow) bands(b) else 0
            synchronized(lock) {
                bmps[i] = b
                cuts[i] = k
                ready = i
            }
            frameW = b.width
            frameH = b.height
            cut = k
            decoded++
            postInvalidateOnAnimation()
        }
    }

    /**
     * in movie mode the camera puts the movie's 16:9 picture in the middle of its 4:3 frames, with black bands above and
     * below: if the bands where they would be are black (16 points on 3 rows of each), how many rows each is, else 0
     */
    private fun bands(b: Bitmap): Int {
        val w = b.width
        val h = b.height
        val band = (h - w * 9 / 16) / 2
        if (band < 6) return 0
        for (y in intArrayOf(1, band / 2, band - 9, h - band + 8, h - band / 2, h - 2)) {
            if (y < 0 || y >= h) continue
            for (k in 0 until 16) {
                val p = b.getPixel((2 * k + 1) * w / 32, y)
                if ((p shr 16 and 0xFF) > DARK || (p shr 8 and 0xFF) > DARK || (p and 0xFF) > DARK) return 0
            }
        }
        return band
    }

    // ---- the settings ----
    private fun setProps(p: List<Prop>) {
        val was = cells.getOrNull(open)?.name
        cells.clear()
        for ((name, lab) in CELLS) {
            val pr = p.firstOrNull { it.name == name } ?: continue
            cells += Cell(name, lab).apply {
                value = pr.value
                choices = if (name == "takemode") pr.choices.filter { it != "movie" } else pr.choices
                settable = pr.settable && choices.isNotEmpty()
            }
        }
        open = cells.indexOfFirst { it.name == was && it.settable }
        val tm = p.firstOrNull { it.name == "takemode" }
        val cam = act.link.camera
        val direct = cam?.movieCommand
        canFilm = tm != null && tm.settable && "movie" in tm.choices && cam?.supports("exec_takemotion") == true
        if (tm != null && tm.value != "movie") stillMode = tm.value
        if (!modesLogged && cam != null) {
            modesLogged = true
            if (tm != null) Logbook.add("live view: the camera's modes: ${tm.choices.joinToString(" ")}")
            Logbook.add("live view: exec_takemotion: ${cam.paramsOf("exec_takemotion").joinToString(" ")}; " +
                "exec_takemisc: ${cam.paramsOf("exec_takemisc").joinToString(" ")}")
            Logbook.add(
                when {
                    canFilm && direct != null -> "live view: records in movie mode (switched to for the recording) with " +
                        if (act.prefs.movieViaRecord) "${direct.first} ${direct.second} / ${direct.third}" else "starttake / stoptake"
                    canFilm -> "live view: records in movie mode (switched to for the recording) with starttake / stoptake"
                    else -> "live view: no way to record a movie from here"
                },
            )
        }
        invalidate()
    }

    private fun choose(cell: Cell, v: String) {
        val cam = act.link.camera ?: return
        if (v == cell.value) return
        val old = cell.value
        cell.value = v
        invalidate()
        val g = gen
        val name = cell.name
        Jobs.cam.now {
            val r = runCatching {
                cam.setProp(name, v)
                cam.props()
            }
            Jobs.ui {
                if (g != gen) return@ui
                r.onSuccess { setProps(it) }.onFailure {
                    cell.value = old
                    say("the camera wouldn't set ${cell.label} to ${show(name, v)}")
                    invalidate()
                }
            }
        }
    }

    // ---- focusing and shooting ----
    private fun focusAt(x: Float, y: Float) {
        val cam = act.link.camera ?: return
        val fw = frameW
        val fh = frameH
        if (fw <= 0 || img.isEmpty) return
        afX = ((x - img.left) / img.width()).coerceIn(0f, 1f)
        afY = ((y - img.top) / img.height()).coerceIn(0f, 1f)
        afState = 0
        afAt = SystemClock.uptimeMillis()
        val k = cut
        val px = (afX * fw).toInt()
        val py = (k + afY * (fh - 2 * k)).toInt()
        val g = gen
        Jobs.cam.now {
            val r = runCatching { cam.focus(px, py) }
            Jobs.ui {
                if (g != gen) return@ui
                afState = r.fold({ if (it == false) 2 else 1 }, { 2 })
                afAt = SystemClock.uptimeMillis()
                if (r.isFailure || r.getOrNull() == false) say("couldn't focus there")
                invalidate()
            }
        }
        invalidate()
    }

    private fun shoot() {
        val cam = act.link.camera ?: return
        if (shooting || !running) return
        if (recording || recBusy) return say("not while recording")
        if (filming) {
            // the camera was left in movie mode: back to a photo mode first
            val cell = cells.firstOrNull { it.name == "takemode" } ?: return
            say("photo mode: $stillMode")
            return choose(cell, stillMode)
        }
        shooting = true
        flashAt = SystemClock.uptimeMillis()
        val g = gen
        Jobs.cam.now {
            val r = runCatching { cam.shoot() }
            val num = if (r.isSuccess) cam.fileNumber() else null
            Jobs.ui {
                shooting = false
                r.onSuccess { a ->
                    // the camera's answer: <take>ok|ng</take><affocus>ok|ng</affocus> (ng: not taken, e.g. no focus)
                    val take = Regex("<take>\\s*(\\w+)").find(a)?.groupValues?.get(1)
                    val af = Regex("<affocus>\\s*(\\w+)").find(a)?.groupValues?.get(1)
                    Logbook.add("photo: the camera answered: ${a.replace(Regex("\\s+"), " ").trim().ifEmpty { "nothing" }}" +
                        (num?.let { "; file number $it" } ?: ""))
                    if (take != null && !take.equals("ok", true)) {
                        say("the camera didn't take it" + if (af != null && !af.equals("ok", true)) " (it couldn't focus)" else "")
                    } else {
                        act.shotTaken()
                        say("taken · on the camera's card")
                    }
                }.onFailure { say("the camera didn't take it: ${Camera.why(it)}") }
                if (g == gen) invalidate()
            }
        }
        invalidate()
    }

    /**
     * [ photo ] or [ video ]: what the shutter does. nothing changes on the camera; a camera left in movie mode goes
     * back to the photo mode it was in for [ photo ]
     */
    private fun setVideo(on: Boolean) {
        if (recording || recBusy) return say("not while recording")
        videoMode = on
        if (!on && filming && !flipped) cells.firstOrNull { it.name == "takemode" }?.let { choose(it, stillMode) }
        invalidate()
    }

    /**
     * in video: the shutter starts a movie and stops it. the E-M1's record command answers but records nothing in a
     * photo mode, so the camera goes into movie mode for the recording and back to the photo mode once it stops. the
     * card's free space is read before and after: unchanged means nothing was saved, and the next movie starts the
     * other way (record command or shutter press), which is remembered
     */
    private fun film() {
        val cam = act.link.camera ?: return
        if (recBusy || !running || shooting || !canFilm) return
        recBusy = true
        val start = !recording
        val g = gen
        val flip = start && !filming
        val back = if (!start && flipped) stillMode else null
        val via = if (start) act.prefs.movieViaRecord && cam.movieCommand != null else recVia
        val before = freeBefore
        Jobs.cam.now {
            var props: List<Prop>? = null
            var free: String? = null
            var saved = true
            val r = runCatching {
                if (start) free = cam.freeSpace()
                if (flip) cam.setProp("takemode", "movie")
                try {
                    if (start) cam.startMovie(via) else cam.stopMovie(via)
                } catch (e: Exception) {
                    if (flip) runCatching { cam.setProp("takemode", stillMode) }
                    throw e
                }
            }
            if (back != null && r.isSuccess) {
                runCatching { cam.setProp("takemode", back) }
                    .onFailure { Logbook.add("movie: couldn't go back to $back: ${Camera.why(it)}") }
            }
            if (!start && r.isSuccess && before != null) {
                // the camera finishes writing the file after it answers the stop
                Thread.sleep(SAVE_WAIT_MS)
                free = cam.freeSpace()
                Logbook.add("movie: the card's free space before: $before; after: $free")
                saved = free == null || free != before
            }
            if (flip || back != null) props = runCatching { cam.props() }.getOrNull()
            Jobs.ui {
                if (g != gen) return@ui
                recBusy = false
                props?.let { setProps(it) }
                r.onSuccess {
                    recording = start
                    if (start) flipped = flip
                    if (!start) flipped = false
                    if (start) {
                        recVia = via
                        freeBefore = free
                        recAt = SystemClock.uptimeMillis()
                        Logbook.add("movie: recording (${if (via) "record command" else "shutter press"})")
                    } else {
                        freeBefore = null
                        Logbook.add("movie: stopped after ${(SystemClock.uptimeMillis() - recAt) / 1000} s")
                        if (saved) {
                            act.shotTaken()
                            say("movie saved · on the camera's card")
                        } else if (cam.movieCommand != null) {
                            act.prefs.movieViaRecord = !via
                            Logbook.add("movie: nothing saved; the next one starts with " +
                                if (via) "the shutter press" else "the record command")
                            say("the camera didn't save it · try again: the app will start it another way")
                        } else {
                            Logbook.add("movie: nothing saved")
                            say("the camera didn't save it")
                        }
                    }
                }.onFailure {
                    Logbook.add("movie: the camera wouldn't ${if (start) "start" else "stop"}: ${Camera.why(it)}")
                    say("the camera didn't ${if (start) "start recording" else "stop recording"}: ${Camera.why(it)}")
                }
                invalidate()
            }
        }
        invalidate()
    }

    private fun setMessage(m: String?, clears: Boolean) {
        message = m
        messageFrames = if (clears) decoded else Long.MAX_VALUE
        invalidate()
    }

    private fun say(t: String) {
        note = t
        noteUntil = SystemClock.uptimeMillis() + 2500
        postInvalidateDelayed(2600)
        invalidate()
    }

    // ---- layout ----
    private fun place() {
        val u = Ui.u
        val w = width.toFloat()
        val h = height.toFloat()
        filmNow = filming || recording
        val aspect = if (frameW > 0) (frameH - 2 * cut) / frameW.toFloat() else .75f
        val side = w > h * 1.15f
        val full = (parent as? Win)?.fullNow == true
        val cols = if (side) 2 else 3
        val rows = (cells.size + cols - 1) / cols
        btnP.textSize = 14 * u
        closeB.visible = full
        turnB.visible = act.canForceTurn
        photoB.visible = canFilm
        videoB.visible = canFilm
        if (full) closeB.place(btnP, w - 6 * u - closeB.width(btnP), 22 * u)
        if (!side) {
            val room = h - (rows * CELL_H + PICK_H + SHUT_SIZE + 44) * u
            var iw = w
            var ih = w * aspect
            if (ih > room) {
                ih = room.coerceAtLeast(h * .35f)
                iw = ih / aspect
            }
            img.set((w - iw) / 2, 0f, (w + iw) / 2, ih)
            controls(0f, img.bottom + 10 * u, w, h, cols)
        } else {
            // the picture as big as it goes: the whole height, unless that leaves the controls too little room
            var ih = h
            var iw = ih / aspect
            if (iw > w - SIDE_MIN * u) {
                iw = w - SIDE_MIN * u
                ih = iw * aspect
            }
            img.set(0f, (h - ih) / 2, iw, (h + ih) / 2)
            controls(iw + 8 * u, if (full) 34 * u else 0f, w, h, cols)
        }
    }

    private fun controls(x0: Float, y0: Float, x1: Float, y1: Float, cols: Int) {
        val u = Ui.u
        val cw = (x1 - x0) / cols
        for ((k, c) in cells.withIndex()) {
            val x = x0 + (k % cols) * cw
            val y = y0 + (k / cols) * CELL_H * u
            c.r.set(x, y, x + cw, y + CELL_H * u)
        }
        val rows = (cells.size + cols - 1) / cols
        pickR.set(x0, y0 + rows * CELL_H * u + 2 * u, x1, y0 + (rows * CELL_H + PICK_H) * u + 2 * u)
        // the shutter, a small circle low down where a thumb is (never over the choices, nor over [ photo ] [ video ])
        val d = SHUT_SIZE * u
        val modes = if (canFilm) 30 * u else 0f
        val cy = (y1 - d / 2 - 22 * u).coerceAtLeast(pickR.bottom + d / 2 + 14 * u + modes)
        val cx = (x0 + x1) / 2
        shutR.set(cx - d / 2, cy - d / 2, cx + d / 2, cy + d / 2)
        if (canFilm) {
            val gap = 10 * u
            val pw = photoB.width(btnP)
            val left = cx - (pw + gap + videoB.width(btnP)) / 2
            val base = shutR.top - 12 * u
            photoB.place(btnP, left, base)
            videoB.place(btnP, left + pw + gap, base)
        }
        // [ rotate ] in the room left of the shutter
        val tw = turnB.width(btnP)
        turnB.place(btnP, ((x0 + shutR.left) / 2 - tw / 2).coerceAtLeast(x0 + 2 * u), cy + 5 * u)
    }

    /** where each of the open setting's choices sits along the row (before scrolling) */
    private fun items(c: Cell) {
        value.textSize = 15 * Ui.u
        val n = c.choices.size
        if (itemX.size != n) {
            itemX = FloatArray(n)
            itemW = FloatArray(n)
        }
        var x = 0f
        for ((k, v) in c.choices.withIndex()) {
            itemW[k] = value.measureText(show(c.name, v)) + 16 * Ui.u
            itemX[k] = x
            x += itemW[k]
        }
    }

    private fun clampPick(c: Cell) {
        val total = if (c.choices.isEmpty()) 0f else itemX.last() + itemW.last()
        pickX = pickX.coerceIn((pickR.width() - total).coerceAtMost(0f), 0f)
    }

    // ---- drawing ----
    override fun onDraw(c: Canvas) {
        val u = Ui.u
        val now = SystemClock.uptimeMillis()
        var k = 0
        val b = synchronized(lock) {
            if (ready >= 0) drawn = ready
            if (drawn >= 0) k = cuts[drawn]
            if (drawn >= 0) bmps[drawn] else null
        }
        place()
        var more = false

        // the picture, or a grey frame where it will be
        if (b != null) {
            src.set(0, k, b.width, b.height - k)
            c.drawBitmap(b, src, img, imgP)
        } else {
            fill.color = Ui.FAINT
            c.drawRect(img, fill)
        }
        if (message != null && decoded > messageFrames) message = null
        small.textSize = 12 * u
        message?.let { m ->
            fill.color = 0x99000000.toInt()
            val y = img.centerY()
            c.drawRect(img.left, y - 16 * u, img.right, y + 12 * u, fill)
            small.color = Ui.WHITE
            c.drawText(m, img.centerX() - small.measureText(m) / 2, y + 2 * u, small)
        }

        // the AF frame: the website's box where the tap was, white while focusing, the highlight once focused
        if (afX >= 0) {
            val age = now - afAt
            val a = if (afState == 0) 1f else (1f - (age - 1400) / 400f).coerceIn(0f, 1f)
            if (a > 0f) {
                val s = img.height() * .16f
                val x = img.left + afX * img.width() - s / 2
                val y = img.top + afY * img.height() - s / 2
                line.color = when (afState) {
                    0 -> Ui.WHITE
                    1 -> Ui.ACC2
                    else -> 0xFFB0B0B0.toInt()
                }
                line.alpha = (255 * a).toInt()
                line.strokeWidth = 2 * u
                path.rewind()
                Ui.chamfer(path, x, y, s)
                c.drawPath(path, line)
                more = true
            } else afX = -1f
        }

        // a white flash as the shutter goes
        if (flashAt >= 0) {
            val a = 1f - (now - flashAt) / 220f
            if (a > 0f) {
                fill.color = Ui.WHITE
                fill.alpha = (200 * a).toInt()
                c.drawRect(img, fill)
                fill.alpha = 255
                more = true
            } else flashAt = -1
        }

        // a short line along the picture's foot
        val nt = note
        if (nt != null && now < noteUntil) {
            fill.color = 0x99000000.toInt()
            c.drawRect(img.left, img.bottom - 22 * u, img.right, img.bottom, fill)
            small.color = Ui.WHITE
            c.drawText(nt, img.centerX() - small.measureText(nt) / 2, img.bottom - 7 * u, small)
        }

        // the settings: a small label, the value under it
        label.textSize = 10.5f * u
        label.color = Ui.GREY
        value.textSize = 17 * u
        for ((k, cell) in cells.withIndex()) {
            val r = cell.r
            if (k == open) c.drawRect(r.left + 2 * u, r.top + 2 * u, r.right - 2 * u, r.bottom - 2 * u, Ui.backing)
            c.drawText(cell.label, r.left + 8 * u, r.top + 13 * u, label)
            value.color = when {
                k == open -> Ui.ACC
                cell.settable -> Ui.INK
                else -> Ui.GREY
            }
            c.drawText(show(cell.name, cell.value), r.left + 8 * u, r.top + 33 * u, value)
        }

        // the open setting's choices, in a row to drag along; or a hint
        val oc = cells.getOrNull(open)
        if (oc != null) {
            items(oc)
            clampPick(oc)
            c.save()
            c.clipRect(pickR)
            val base = pickR.centerY() + 5.5f * u
            for ((k, v) in oc.choices.withIndex()) {
                val x = pickR.left + pickX + itemX[k]
                if (x > pickR.right || x + itemW[k] < pickR.left) continue
                val cur = v == oc.value
                if (cur) c.drawRect(x + 2 * u, pickR.top + 5 * u, x + itemW[k] - 2 * u, pickR.bottom - 5 * u, Ui.backing)
                value.color = if (cur) Ui.ACC else Ui.INK
                c.drawText(show(oc.name, v), x + 8 * u, base, value)
            }
            c.restore()
        } else if (cells.isNotEmpty()) {
            var t = "tap a setting to change it · tap the picture to focus"
            if (label.measureText(t) > pickR.width()) t = "tap the picture to focus"
            c.drawText(t, pickR.centerX() - label.measureText(t) / 2, pickR.centerY() + 4 * u, label)
        }

        // recording: a dot and the time on the picture's top corner
        if (recording) {
            val secs = (now - recAt) / 1000
            val t = "REC ${secs / 60}:${(secs % 60).toString().padStart(2, '0')}"
            small.textSize = 12 * u
            fill.color = 0x99000000.toInt()
            val tw = small.measureText(t)
            c.drawRect(img.left, img.top, img.left + tw + 26 * u, img.top + 22 * u, fill)
            fill.color = Ui.ACC2
            c.drawCircle(img.left + 10 * u, img.top + 11 * u, 4 * u, fill)
            small.color = Ui.WHITE
            c.drawText(t, img.left + 19 * u, img.top + 15.5f * u, small)
            // the next second (one wait at a time: frames redraw it anyway while they come)
            removeCallbacks(recTick)
            postDelayed(recTick, 1000 - (now - recAt) % 1000)
        }

        // [ photo ] [ video ], [ rotate ], and [ close ] when the window has none (filling the screen)
        photoB.on = !videoMode
        videoB.on = videoMode
        photoB.enabled = !recording && !recBusy
        videoB.enabled = !recording && !recBusy
        for (bt in arrayOf(photoB, videoB, closeB, turnB)) {
            btnP.color = Ui.INK
            bt.draw(c, btnP, bt === downBtn)
        }

        // the shutter: a small ring; in it a disc in the highlight colour for a photo, a red dot for a movie, a red
        // square (stop) while recording. a little bigger while pressed
        val r = shutR.width() / 2
        val on = running && !shooting && !recBusy
        ring.strokeWidth = 2f * u
        ring.color = if (running) Ui.INK else Ui.LOCKED
        c.drawCircle(shutR.centerX(), shutR.centerY(), r - u, ring)
        fill.color = when {
            !running -> Ui.LOCKED
            videoMode || recording -> REC_RED
            else -> Ui.ACC2
        }
        fill.alpha = if (on) 255 else 140
        if (recording) {
            val q = r * if (pressed) .42f else .36f
            c.drawRect(shutR.centerX() - q, shutR.centerY() - q, shutR.centerX() + q, shutR.centerY() + q, fill)
        } else {
            val k = if (videoMode) .48f else .68f
            c.drawCircle(shutR.centerX(), shutR.centerY(), r * (if (pressed) k + .1f else k), fill)
        }
        fill.alpha = 255

        if (more) postInvalidateOnAnimation()
    }

    // ---- touch ----
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var target = NONE
    private var cellAt = -1
    private var moved = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val u = Ui.u
        val x = e.x
        val y = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
                lastX = x
                moved = false
                cellAt = cells.indexOfFirst { it.r.contains(x, y) }
                downBtn = arrayOf(photoB, videoB, closeB, turnB).firstOrNull { it.visible && it.enabled && it.hit(x, y, 8 * u) }
                target = when {
                    downBtn != null -> BTN
                    near(shutR, x, y, .8f) -> SHUT
                    img.contains(x, y) -> IMG
                    cellAt >= 0 -> CELL
                    open >= 0 && pickR.contains(x, y) -> PICK
                    else -> NONE
                }
                if (target == NONE) return false
                if (target == SHUT) pressed = true
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!moved && (abs(x - downX) > 8 * u || abs(y - downY) > 8 * u)) moved = true
                if (target == PICK && moved) {
                    pickX += x - lastX
                    invalidate()
                }
                lastX = x
            }
            MotionEvent.ACTION_UP -> {
                when (target) {
                    BTN -> {
                        val bt = downBtn
                        downBtn = null
                        if (bt != null && bt.hit(x, y, 12 * u)) when (bt) {
                            photoB -> setVideo(false)
                            videoB -> setVideo(true)
                            turnB -> act.forceTurn()
                            else -> act.closeWin()
                        }
                    }
                    SHUT -> {
                        pressed = false
                        if (near(shutR, x, y, 1.1f)) if (videoMode || recording) film() else shoot()
                    }
                    IMG -> if (!moved) focusAt(x, y)
                    CELL -> if (!moved) toggle(cellAt)
                    PICK -> if (!moved) {
                        val oc = cells.getOrNull(open)
                        if (oc != null) {
                            val at = x - pickR.left - pickX
                            val k = itemX.indices.firstOrNull { at >= itemX[it] && at < itemX[it] + itemW[it] }
                            if (k != null && k < oc.choices.size) choose(oc, oc.choices[k])
                        }
                    }
                }
                target = NONE
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed = false
                downBtn = null
                target = NONE
                invalidate()
            }
        }
        return true
    }

    private fun toggle(k: Int) {
        val cell = cells.getOrNull(k) ?: return
        if (recording) return say("not while recording")
        if (!cell.settable) {
            say("${cell.label} is the camera's to set in this mode")
            return
        }
        open = if (open == k) -1 else k
        if (open >= 0) {
            // the current choice in the middle of the row
            items(cell)
            val i = cell.choices.indexOf(cell.value)
            pickX = if (i >= 0) pickR.width() / 2 - (itemX[i] + itemW[i] / 2) else 0f
            clampPick(cell)
        }
        invalidate()
    }

    // ---- for the tests ----
    /** the settings shown, name to value */
    fun settings(): Map<String, String> = cells.associate { it.name to it.value }

    /** whether setting [name] can be changed now (the camera's answer, not a guess) */
    fun canSet(name: String) = cells.firstOrNull { it.name == name }?.settable == true

    /** taps setting [name] open, then its choice [v] */
    fun pick(name: String, v: String) {
        val k = cells.indexOfFirst { it.name == name }
        if (open != k) toggle(k)
        cells.getOrNull(k)?.let { choose(it, v) }
    }

    /** where the shutter and the picture's middle are, in this view */
    fun shutterAt() = floatArrayOf(shutR.centerX(), shutR.centerY())

    /** where [ photo ] or [ video ] is, if the camera can record (for the tests) */
    fun filmAt(on: Boolean): FloatArray? {
        val b = if (on) videoB else photoB
        return if (canFilm) floatArrayOf(b.r.centerX(), b.r.centerY()) else null
    }

    /** within [k] of the button's size round its middle: a little room round a small target */
    private fun near(b: RectF, x: Float, y: Float, k: Float) =
        abs(x - b.centerX()) < b.width() * k && abs(y - b.centerY()) < b.height() * k
    fun pictureAt() = floatArrayOf(img.centerX(), img.centerY())

    /** the picture's place in this view */
    fun pictureRect() = RectF(img)

    /** where [ video ] (or [ photo ]) is, or null when the camera has no movie mode */

    val isRecording get() = recording

    /** where [ rotate ] is (for the tests) */
    fun rotateAt() = floatArrayOf(turnB.r.centerX(), turnB.r.centerY())

    companion object {
        private const val NONE = 0
        private const val IMG = 1
        private const val CELL = 2
        private const val PICK = 3
        private const val SHUT = 4
        private const val BTN = 5

        /** the least room the controls keep beside the picture, sideways, in u */
        private const val SIDE_MIN = 200f

        private const val CELL_H = 40f
        private const val PICK_H = 34f
        private const val SHUT_SIZE = 40f

        /** after a movie stops, the wait before the card's free space is read again (the file is still being written) */
        private const val SAVE_WAIT_MS = 1200L
        private const val REC_RED = 0xFFE5322D.toInt()

        /** the brightest a movie's black band is taken to be (JPEG leaves black a little off) */
        private const val DARK = 40

        /** the settings shown, in order, and their labels */
        private val CELLS = listOf(
            "takemode" to "mode",
            "shutspeedvalue" to "shutter",
            "focalvalue" to "aperture",
            "isospeedvalue" to "iso",
            "expcomp" to "ev",
            "wbvalue" to "wb",
        )

        /** white balance by the camera's number for it */
        private val WB = mapOf(
            "0" to "auto", "18" to "sunny", "16" to "shade", "17" to "cloudy", "20" to "tungsten", "35" to "fluorescent",
            "64" to "underwater", "23" to "flash", "256" to "one-touch 1", "257" to "one-touch 2", "258" to "one-touch 3",
            "259" to "one-touch 4", "512" to "custom",
        )

        fun show(name: String, v: String): String = when (name) {
            "focalvalue" -> "F$v"
            "wbvalue" -> WB[v] ?: v
            "isospeedvalue" -> if (v.equals("auto", true)) "auto" else v
            else -> v
        }
    }
}
