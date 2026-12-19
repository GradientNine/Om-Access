package app.omaccess

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import app.omaccess.core.Camera
import app.omaccess.core.CancelledException
import app.omaccess.core.Entry
import app.omaccess.core.Shot
import java.io.File
import kotlin.math.max

/**
 * a movie from the card, in the gallery's window: it comes over the camera's Wi-Fi into the app's cache first (its
 * thumbnail showing meanwhile, and a bar of how much has come), then plays there with Android's own player. only the
 * last movie watched is kept in the cache. a [TextureView] rather than a SurfaceView, so it turns with the window.
 *
 * tap the picture to pause or go on; drag along the bar at the foot to move through it; back returns to the photo.
 */
@SuppressLint("ViewConstructor")
class VideoPane(ctx: Context, private val act: MainActivity) : FrameLayout(ctx), Pane, TextureView.SurfaceTextureListener {
    private val tex = TextureView(ctx)
    private val over = Over(ctx)
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var shot: Shot? = null
    private var file: File? = null

    /** fetching: bytes so far and in all; -1 when not fetching */
    @Volatile private var got = -1L
    @Volatile private var total = 0L
    @Volatile private var cancel = false
    private var err: String? = null
    private var vw = 0
    private var vh = 0
    private var gen = 0

    /** the movie has come whole into the cache (for the tests) */
    val cached get() = shot?.let { s -> file?.let { it.exists() && it.length() == (s.video ?: s.face).size } } == true

    /** the movie is in the cache and its player ready (for the tests) */
    var ready = false
        private set

    init {
        contentDescription = "video"
        tex.surfaceTextureListener = this
        addView(tex, LayoutParams(0, 0))
        addView(over, LayoutParams(-1, -1))
    }

    /** the shot's movie: from the cache if it is there whole, else fetched first */
    fun show(s: Shot) {
        stop()
        shot = s
        err = null
        ready = false
        val e = s.video ?: s.face
        val dir = File(context.cacheDir, "video").apply { mkdirs() }
        val f = File(dir, e.name)
        file = f
        if (f.length() == e.size) {
            prepare()
        } else fetch(e, dir, f)
        over.invalidate()
    }

    private fun fetch(e: Entry, dir: File, f: File) {
        val cam = act.link.camera ?: run {
            err = "not connected"
            return
        }
        // only the last movie watched stays: room on the phone matters more than seeing one again quickly
        dir.listFiles()?.forEach { if (it.name != f.name) it.delete() }
        got = 0
        total = e.size
        cancel = false
        val g = ++gen
        val part = File(dir, e.name + ".part")
        act.keepOn("movie", true)
        Jobs.cam.now {
            val r = runCatching {
                part.outputStream().use { out ->
                    var last = 0L
                    cam.download(e.path, out, cancelled = { cancel || g != gen }) { n, t ->
                        got = n
                        if (t > 0) total = t
                        val now = SystemClock.uptimeMillis()
                        if (now - last > 100) {
                            last = now
                            over.postInvalidate()
                        }
                    }
                }
                if (!part.renameTo(f)) throw java.io.IOException("couldn't keep it in the cache")
            }
            Jobs.ui {
                if (g != gen) {
                    part.delete()
                    return@ui
                }
                act.keepOn("movie", false)
                got = -1
                r.onSuccess { prepare() }.onFailure {
                    part.delete()
                    if (it !is CancelledException) {
                        err = "the movie didn't come: ${Camera.why(it)}"
                        Logbook.add("movie ${e.name}: ${Camera.why(it)}")
                    }
                }
                over.invalidate()
            }
        }
    }

    /** the cached movie into the player, once there is a surface to show it on */
    private fun prepare() {
        val f = file ?: return
        val sf = surface ?: return
        if (player != null || !f.exists()) return
        val g = gen
        val p = MediaPlayer()
        player = p
        runCatching {
            p.setDataSource(f.path)
            p.setSurface(sf)
            p.setOnPreparedListener {
                if (g != gen) return@setOnPreparedListener
                vw = it.videoWidth
                vh = it.videoHeight
                ready = true
                requestLayout()
                it.start()
                over.tick()
            }
            p.setOnVideoSizeChangedListener { _, w, h ->
                vw = w
                vh = h
                requestLayout()
            }
            p.setOnCompletionListener { over.invalidate() }
            p.setOnErrorListener { _, what, extra ->
                err = "this phone couldn't play it ($what, $extra)"
                Logbook.add("movie ${f.name}: the player failed ($what, $extra)")
                over.invalidate()
                true
            }
            p.prepareAsync()
        }.onFailure {
            err = "this phone couldn't play it: ${Camera.why(it)}"
            release()
        }
    }

    private fun release() {
        player?.let { runCatching { it.release() } }
        player = null
    }

    /** stops fetching and playing (the cache keeps what has come whole) */
    fun stop() {
        gen++
        cancel = true
        act.keepOn("movie", false)
        got = -1
        ready = false
        release()
    }

    override fun hidden() = stop()

    // the picture fitted to the pane, above the foot
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t - (FOOT * Ui.u).toInt()
        if (vw > 0 && vh > 0 && h > 0) {
            val k = minOf(w / vw.toFloat(), h / vh.toFloat())
            val tw = (vw * k).toInt()
            val th = (vh * k).toInt()
            val x = (w - tw) / 2
            val y = (h - th) / 2
            tex.layout(x, y, x + tw, y + th)
        } else tex.layout(0, 0, 0, 0)
        over.layout(0, 0, w, b - t)
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
        surface = Surface(st)
        prepare()
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        release()
        surface?.release()
        surface = null
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    /** the thumbnail while fetching, the bar, the time, and the touches */
    private inner class Over(ctx: Context) : View(ctx) {
        private val info = Ui.text(Ui.euro, Ui.GREY)
        private val fill = Paint()
        private val frame = Ui.line(Ui.BOX)
        private val bmpP = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dst = RectF()
        private val bar = RectF()
        private var seeking = false
        private var downX = 0f
        private var downY = 0f

        fun tick() {
            invalidate()
        }

        override fun onDraw(c: Canvas) {
            val u = Ui.u
            val w = width.toFloat()
            val foot = height - FOOT * u
            val p = player
            val s = shot ?: return

            // before it plays: the thumbnail, dimmed, with how far the fetch has got over it
            if (!ready) {
                act.thumbs[s.face]?.let { b ->
                    val k = minOf(w / b.width, foot / b.height)
                    dst.set((w - b.width * k) / 2, (foot - b.height * k) / 2, (w + b.width * k) / 2, (foot + b.height * k) / 2)
                    bmpP.alpha = 110
                    c.drawBitmap(b, null, dst, bmpP)
                }
                info.textSize = 12 * u
                info.color = Ui.INK
                val t = err ?: if (got >= 0) "loading the movie · ${Ui.mb(got)} of ${Ui.mb(total)}" else "starting…"
                val room = w - 8 * u
                val line = if (info.measureText(t) <= room) t else t.take(info.breakText(t, true, room, null))
                c.drawText(line, (w - info.measureText(line)) / 2, foot / 2 - 14 * u, info)
                if (got >= 0) {
                    // a frame filling with the highlight, as the search's bar
                    val bw = w * .6f
                    bar.set((w - bw) / 2, foot / 2, (w + bw) / 2, foot / 2 + 12 * u)
                    frame.color = Ui.BOX
                    frame.strokeWidth = u
                    c.drawRect(bar, frame)
                    fill.color = Ui.ACC2
                    val k = if (total > 0) (got / total.toFloat()).coerceIn(0f, 1f) else 0f
                    c.drawRect(bar.left + 2 * u, bar.top + 2 * u, bar.left + 2 * u + (bar.width() - 4 * u) * k, bar.bottom - 2 * u, fill)
                    postInvalidateDelayed(200)
                }
            }

            // the foot: the time, and a bar to drag through the movie
            val rule = foot + 10 * u
            fill.color = Ui.FAINT
            c.drawRect(8 * u, rule - u, w - 8 * u, rule + u, fill)
            val dur = if (ready && p != null) runCatching { p.duration }.getOrDefault(0) else 0
            val pos = if (ready && p != null) runCatching { p.currentPosition }.getOrDefault(0) else 0
            if (dur > 0) {
                fill.color = Ui.ACC2
                val x = 8 * u + (w - 16 * u) * (pos / dur.toFloat()).coerceIn(0f, 1f)
                c.drawRect(8 * u, rule - u, x, rule + u, fill)
                c.drawRect(x - 1.5f * u, rule - 6 * u, x + 1.5f * u, rule + 6 * u, fill)
            }
            info.textSize = 11 * u
            info.color = Ui.GREY
            val playing = ready && p != null && runCatching { p.isPlaying }.getOrDefault(false)
            val state = when {
                !ready -> ""
                playing -> ""
                else -> " · paused, tap to play"
            }
            val left = "${s.face.name}$state"
            c.drawText(left, 8 * u, rule + 20 * u, info)
            if (dur > 0) {
                val t = "${clock(pos)} / ${clock(dur)}"
                c.drawText(t, w - 8 * u - info.measureText(t), rule + 20 * u, info)
            }
            if (playing) postInvalidateOnAnimation()
        }

        private fun clock(ms: Int): String {
            val s = ms / 1000
            return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val p = player
            val foot = height - FOOT * Ui.u
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    downY = e.y
                    seeking = ready && e.y >= foot - 8 * Ui.u
                    if (seeking) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        seek(e.x)
                    }
                }
                MotionEvent.ACTION_MOVE -> if (seeking) seek(e.x)
                MotionEvent.ACTION_UP -> {
                    if (!seeking && ready && p != null && max(kotlin.math.abs(e.x - downX), kotlin.math.abs(e.y - downY)) < 12 * Ui.u) {
                        runCatching { if (p.isPlaying) p.pause() else p.start() }
                    }
                    seeking = false
                }
                MotionEvent.ACTION_CANCEL -> seeking = false
            }
            invalidate()
            return true
        }

        private fun seek(x: Float) {
            val p = player ?: return
            val dur = runCatching { p.duration }.getOrDefault(0)
            if (dur <= 0) return
            val t = ((x - 8 * Ui.u) / (width - 16 * Ui.u)).coerceIn(0f, 1f)
            runCatching { p.seekTo((t * dur).toLong(), MediaPlayer.SEEK_PREVIOUS_SYNC) }
        }
    }

    private companion object {
        const val FOOT = 36f
    }
}
