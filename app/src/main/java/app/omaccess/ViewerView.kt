package app.omaccess

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.io.ByteArrayOutputStream
import app.omaccess.core.Camera
import app.omaccess.core.Entry
import app.omaccess.core.Exif
import app.omaccess.core.Shot
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * one photo, fitted to the screen on white (as the website's photo viewer). the thumbnail shows at once, soft, and the
 * camera's own scaled-down copy (the nearest of its sizes to this screen, at most 2048 px) replaces it when it
 * arrives: a phone screen can't show more than that, and it comes many times quicker than the original.
 * the picture is decoded straight to graphics memory (a hardware bitmap): it costs the app's memory nothing. a photo
 * taken with the camera upright is turned as it is drawn (its EXIF orientation), not copied.
 *
 * swipe sideways for the next or the one before; pinch or double-tap to zoom, drag to look around.
 * RAW-only shots and videos have no scaled copy on the camera: they show their thumbnail. a video has a play mark:
 * a tap plays it ([VideoPane]).
 */
@SuppressLint("ViewConstructor")
class ViewerView(ctx: Context, private val act: MainActivity) : View(ctx) {
    private val playP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tri = android.graphics.Path()
    private var shots: List<Shot> = emptyList()
    private var index = 0
    private var big: Bitmap? = null

    /** how [big] is turned to stand upright (EXIF orientation; 1: as it is) */
    private var turn = 1
    private val turnM = Matrix()
    private val src = RectF()

    /** the screen-sized picture, once it has come (null while only the thumbnail shows) */
    val picture: Bitmap? get() = big

    /** how [picture] is turned as it is drawn (EXIF orientation) */
    val pictureTurn: Int get() = turn
    private var token = 0
    private var loading = false

    /** why the picture didn't come, shown in the info line; null if it did or is coming */
    private var err: String? = null

    /** shown in the middle while there is no photo yet (the card being read for a random one) */
    var message: String? = null
        set(v) {
            field = v
            invalidate()
        }

    private val bmpP = Paint(Paint.FILTER_BITMAP_FLAG)
    private val infoP = Ui.text(Ui.euro, Ui.GREY)
    private val btnP = Ui.text(Ui.euro, Ui.INK)
    private val rule = Paint().apply { color = Ui.FAINT }
    private val saveB = Btn("save")
    private var pressed = false
    private val dst = RectF()

    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomBy(d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (zoom > 1f) {
                panX -= dx
                panY -= dy
                clampPan()
                invalidate()
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (zoom > 1.01f || abs(vx) < abs(vy) * 1.3f || abs(vx) < 400 * Ui.u / 1f) return false
            go(if (vx < 0) 1 else -1)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            // a movie: a tap plays it
            val s = shots.getOrNull(index) ?: return false
            if (s.video == null || e.y > picH()) return false
            act.openVideo(s)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (zoom > 1.01f) {
                zoom = 1f
                panX = 0f
                panY = 0f
                invalidate()
            } else zoomBy(2.5f, e.x, e.y)
            return true
        }
    })

    init {
        contentDescription = "photo"
    }

    fun show(list: List<Shot>, i: Int) {
        message = null
        shots = list
        index = i.coerceIn(0, max(0, list.size - 1))
        load()
    }

    private fun go(d: Int) {
        val n = index + d
        if (n !in shots.indices) return
        index = n
        load()
    }

    private fun load() {
        val s = shots.getOrNull(index) ?: return
        val t = ++token
        big = null
        turn = 1
        err = null
        zoom = 1f
        panX = 0f
        panY = 0f
        saveB.on = false
        invalidate()
        val cam = act.link.camera ?: run {
            err = "not connected"
            return
        }
        // the thumbnail first, if it isn't in memory yet
        act.thumbs.want(s.face, cam, { t == token }) { if (t == token) invalidate() }
        val jpeg = s.jpeg ?: return
        loading = true
        act.keepOn("photo", true)
        val size = Camera.nearestSize(min(2048, max(width, height).takeIf { it > 0 } ?: 2048))
        Jobs.cam.now {
            val r = if (t != token) null else runCatching { fetch(cam, jpeg, size) { t != token } }
            val p = r?.getOrNull()
            val b = p?.b
            val why = when {
                r == null || t != token -> null
                b != null -> null
                r.isFailure -> Camera.why(r.exceptionOrNull()!!)
                else -> "the camera's copy isn't a picture"
            }
            if (why != null) Logbook.add("photo ${jpeg.name}: $why")
            Jobs.ui {
                if (t == token) {
                    big = b
                    turn = p?.o ?: 1
                    err = why
                    loading = false
                    act.keepOn("photo", false)
                    invalidate()
                }
            }
        }
    }

    /**
     * the camera's scaled copy. from a camera without that command, or one that won't make a copy of this file, the
     * original JPEG instead, decoded at the power-of-two fraction nearest the screen so a big file never sits in
     * memory at full size. [stale] stops the download once the photo is no longer wanted.
     */
    private fun fetch(cam: Camera, jpeg: Entry, size: Int, stale: () -> Boolean): Pic? {
        if (cam.supports("get_resizeimg")) {
            val r = runCatching { cam.resized(jpeg.path, size) }
            r.getOrNull()?.let { b ->
                decode(b, b.size, 1)?.let {
                    return Pic(it, act.thumbs.orientation(cam, jpeg, b, b.size, it.width, it.height, "scaled copies"))
                }
                Logbook.add("scaled copy of ${jpeg.name} isn't a picture (${b.size} bytes): getting the original")
            }
            if (stale()) return null
        }
        val out = Bytes(jpeg.size.coerceIn(64L * 1024, 64L * 1024 * 1024).toInt())
        cam.download(jpeg.path, out, ByteArray(64 * 1024), stale)
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(out.bytes, 0, out.size(), o)
        var k = 1
        while (max(o.outWidth, o.outHeight) / (k * 2) >= size) k *= 2
        return decode(out.bytes, out.size(), k)?.let { Pic(it, Exif.orientation(out.bytes, out.size()).coerceAtLeast(1)) }
    }

    /** a decoded picture and how it must be turned */
    private class Pic(val b: Bitmap, val o: Int)

    /** straight to graphics memory; a phone that can't (out of graphics memory) gets an ordinary bitmap */
    private fun decode(b: ByteArray, n: Int, sample: Int): Bitmap? =
        BitmapFactory.decodeByteArray(b, 0, n, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.HARDWARE
        }) ?: BitmapFactory.decodeByteArray(b, 0, n, BitmapFactory.Options().apply { inSampleSize = sample })

    /** a byte stream whose array can be decoded where it is, without the copy toByteArray makes */
    private class Bytes(n: Int) : ByteArrayOutputStream(n) {
        val bytes: ByteArray get() = buf
    }

    // ---- zoom ----
    private fun zoomBy(f: Float, fx: Float, fy: Float) {
        val nz = (zoom * f).coerceIn(1f, 6f)
        val k = nz / zoom
        // keep the point under the fingers where it is
        val cx = width / 2f
        val cy = picH() / 2f
        panX = (panX - (fx - cx)) * k + (fx - cx)
        panY = (panY - (fy - cy)) * k + (fy - cy)
        zoom = nz
        if (zoom <= 1.001f) {
            panX = 0f
            panY = 0f
        }
        clampPan()
        invalidate()
    }

    private fun clampPan() {
        fit()
        val mx = max(0f, (dst.width() * zoom - width) / 2)
        val my = max(0f, (dst.height() * zoom - picH()) / 2)
        panX = panX.coerceIn(-mx, mx)
        panY = panY.coerceIn(-my, my)
    }

    private fun picH() = height - 30 * Ui.u

    /** the picture's place at zoom 1: fitted inside the area above the info line */
    private fun fit() {
        val s = shots.getOrNull(index)
        val b = big ?: s?.let { act.thumbs[it.face] }
        // upright: a picture standing on its side trades width for height
        val side = big != null && Exif.sideways(turn)
        val bw = (if (side) b?.height else b?.width)?.toFloat() ?: 4f
        val bh = (if (side) b?.width else b?.height)?.toFloat() ?: 3f
        val aw = width.toFloat()
        val ah = picH()
        val k = min(aw / bw, ah / bh)
        val w = bw * k
        val h = bh * k
        dst.set((aw - w) / 2, (ah - h) / 2, (aw + w) / 2, (ah + h) / 2)
    }

    // ---- drawing ----
    override fun onDraw(c: Canvas) {
        val u = Ui.u
        infoP.color = Ui.GREY
        btnP.color = Ui.INK
        rule.color = Ui.FAINT
        val s = shots.getOrNull(index)
        if (s == null) {
            message?.let {
                infoP.textSize = 11f * u
                c.drawText(it, (width - infoP.measureText(it)) / 2, height / 2f, infoP)
            }
            return
        }
        val b = big ?: act.thumbs[s.face]
        fit()
        if (b != null) {
            c.save()
            c.clipRect(0f, 0f, width.toFloat(), picH())
            c.translate(panX, panY)
            c.scale(zoom, zoom, dst.centerX(), dst.centerY())
            if (big != null && turn > 1) {
                // turned about the middle: drawn unturned into the box it fills before turning
                c.translate(dst.centerX(), dst.centerY())
                c.concat(Turn.matrix(turn, turnM))
                val hw = (if (Exif.sideways(turn)) dst.height() else dst.width()) / 2
                val hh = (if (Exif.sideways(turn)) dst.width() else dst.height()) / 2
                src.set(-hw, -hh, hw, hh)
                c.drawBitmap(b, null, src, bmpP)
            } else c.drawBitmap(b, null, dst, bmpP)
            c.restore()
        } else {
            // nothing to show yet: say why rather than leave it blank
            val t = err ?: if (loading) "loading…" else null
            if (t != null) {
                infoP.textSize = 11f * u
                val room = width - 8 * u
                val line = if (infoP.measureText(t) <= room) t else t.take(infoP.breakText(t, true, room, null))
                c.drawText(line, (width - infoP.measureText(line)) / 2, picH() / 2, infoP)
            }
        }
        // a movie: a play mark in the middle (a ring round a triangle), tap to play
        if (s.video != null) {
            val cx = width / 2f
            val cy = picH() / 2
            val r = 26 * u
            playP.color = 0x66000000
            playP.style = Paint.Style.FILL
            c.drawCircle(cx, cy, r, playP)
            playP.color = Ui.WHITE
            playP.style = Paint.Style.STROKE
            playP.strokeWidth = 2 * u
            c.drawCircle(cx, cy, r, playP)
            playP.style = Paint.Style.FILL
            tri.rewind()
            tri.moveTo(cx - 7 * u, cy - 11 * u)
            tri.lineTo(cx + 12 * u, cy)
            tri.lineTo(cx - 7 * u, cy + 11 * u)
            tri.close()
            c.drawPath(tri, playP)
        }
        val top = height - 30 * u
        c.drawRect(0f, top, width.toFloat(), top + max(1f, .5f * u), rule)
        infoP.textSize = 11f * u
        btnP.textSize = 13f * u
        val base = top + 19 * u
        val f = s.face
        val kind = when {
            err != null -> " · " + err
            loading && big == null && s.jpeg != null -> " · loading…"
            s.video != null -> " · " + s.label + " · tap to play"
            s.jpeg == null -> " · " + s.label + " (camera preview)"
            else -> ""
        }
        val line = "${index + 1} / ${shots.size} · ${f.name} · ${f.taken?.toString()?.replace('T', ' ')?.take(16) ?: ""}$kind"
        val done = act.prefs.pick(s).all { act.saver.has(it) }
        saveB.label = if (done) "saved" else "save"
        saveB.enabled = !done && act.saving == null
        saveB.place(btnP, width - 4 * u - saveB.width(btnP), base)
        saveB.draw(c, btnP, pressed)
        val room = saveB.r.left - 8 * u - 4 * u
        val t = if (infoP.measureText(line) <= room) line else line.take(infoP.breakText(line, true, room, null))
        c.drawText(t, 4 * u, base, infoP)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val slop = 10 * Ui.u
        if (e.actionMasked == MotionEvent.ACTION_DOWN && saveB.enabled && saveB.hit(e.x, e.y, slop)) {
            pressed = true
            invalidate()
            return true
        }
        if (pressed) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                pressed = false
                if (e.actionMasked == MotionEvent.ACTION_UP && saveB.hit(e.x, e.y, slop)) {
                    shots.getOrNull(index)?.let { act.saveShots(listOf(it)) }
                }
                invalidate()
            }
            return true
        }
        scaler.onTouchEvent(e)
        if (!scaler.isInProgress) gestures.onTouchEvent(e)
        return true
    }
}
