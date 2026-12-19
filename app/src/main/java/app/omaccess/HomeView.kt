package app.omaccess

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * the home screen, from the owner's mockup: a column of the website's boxes on the left, three wide; [ gallery ],
 * [ live view ] and [ settings ] on the right, each opening its window out of its own box.
 *
 * until the camera is reached the column is grey: it drifts down and flickers like the website's band, with a fifth
 * fewer boxes showing than once awake. once the camera answers (and any window over home has gone), more boxes fade
 * in, they take their colours and the column runs down fast for a moment (the website's speed-up when it changes
 * layer), then settles to one box every 8 s. if the camera goes, it fades back to the grey column. a swipe down the
 * column speeds it up again, camera or not. gallery, live view and settings each own a box in the highlight colour,
 * which their window grows out of; a box about to leave the screen hands its option over to one coming in at the top.
 * tapping any other box opens a random JPEG from the camera (or, with no camera, connects).
 *
 * held sideways, the column stays exactly where it is, running the same way; the options, their notes and the status
 * line each turn in place to stand upright ([turn]).
 *
 * the slow drift is only a few pixels a second, so it is redrawn at most 20 times a second, a whole pixel at a time;
 * only the speed-up and the changes between grey and colour run at the display's rate. it keeps going behind an open
 * window (whose edges show it); nothing moves while the app isn't showing, or with the system's animations off.
 */
@SuppressLint("ViewConstructor")
class HomeView(ctx: Context, private val act: MainActivity) : View(ctx) {
    private val labels = arrayOf("gallery", "live view", "settings")
    private val btns = Array(3) { Btn(labels[it]) }
    private val optP = Ui.text(Ui.euro, Ui.INK)
    private val noteP = Ui.text(Ui.euro, Ui.GREY)
    private val boxP = Ui.line(Ui.BOX)
    private val path = Path()
    private val spread = FloatArray(3)
    private val anims = arrayOfNulls<ValueAnimator>(3)
    private var pressed = -1
    private var noteFor = -1
    private var noteText = ""
    private var noteUntil = 0L

    /** the line along the foot (the camera's state, a save's progress); null hides it */
    var status: String? = null
        set(v) {
            if (v != field) {
                field = v
                invalidate()
            }
        }

    /** how far the options and the status line are turned, in degrees (the activity's [MainActivity.turnNow]) */
    var turn = 0f
        set(v) {
            if (v != field) {
                field = v
                invalidate()
            }
        }
    private val pt = FloatArray(2)
    private val m = Matrix()

    /** the option whose window is open: drawn lit, as the website's selected option (-1: none) */
    var selected = -1
        set(v) {
            if (v == field) return
            if (field >= 0) openBand(field, false)
            field = v
            if (v >= 0) openBand(v, true)
            invalidate()
        }

    /** a window covers the screen: the column keeps moving, but its wake waits for the window to be gone */
    var paused = false
        set(v) {
            field = v
            if (!v && wakeDue) wake()
        }

    /** the camera is reached: the column wakes (takes its colours and speeds down), once nothing covers it */
    var online = false
        set(v) {
            if (v == field) return
            field = v
            wakeDue = false
            if (v) {
                if (paused) wakeDue = true else wake()
            } else if (level(SystemClock.uptimeMillis()) > 0f) sleep()
            invalidate()
        }

    /** online, but still grey: waiting for the window over home to go */
    private var wakeDue = false

    private fun wake() {
        wakeDue = false
        val now = SystemClock.uptimeMillis()
        shift(1f, WAKE_MS, now)
        boostAt = now
        retarget(LIT, now)
    }

    /** the camera went: back to grey, and most boxes fade out */
    private fun sleep() {
        val now = SystemClock.uptimeMillis()
        shift(0f, SLEEP_MS, now)
        retarget(OFF_LIT, now)
    }

    /** grey (0) to colour (1): where it is now, and where it is going */
    private var lvFrom = 0f
    private var lvTo = 0f
    private var lvAt = -1L
    private var lvMs = 1L

    private fun level(now: Long): Float {
        if (lvAt < 0) return lvTo
        val p = ((now - lvAt) / lvMs.toFloat()).coerceIn(0f, 1f)
        return lvFrom + (lvTo - lvFrom) * p * p * (3 - 2 * p)
    }

    private fun shift(to: Float, ms: Long, now: Long) {
        lvFrom = level(now)
        lvTo = to
        lvAt = if (ValueAnimator.areAnimatorsEnabled()) now else -1
        lvMs = ms
        if (running) {
            removeCallbacks(tick)
            postOnAnimation(tick)
        }
    }

    /** awake: the camera is there and nothing held its wake back */
    private val awake get() = online && !wakeDue

    /**
     * flips boxes until about [share] of the plain ones are lit, each fading from where it is, starting at a random
     * moment within [STAGGER] ms so they don't all go at once
     */
    private fun retarget(share: Float, now: Long) {
        val n = rows * cols
        if (n == 0) return
        var on = 0
        var plain = 0
        for (i in 0 until n) if (mark[i] < 0) {
            plain++
            if (lit[i]) on++
        }
        val want = (share * plain).roundToInt()
        var tries = n * 8
        while (on != want && tries-- > 0) {
            val i = rnd.nextInt(n)
            val out = on > want
            if (mark[i] >= 0 || lit[i] != out) continue
            from[i] = alpha(i, now)
            start[i] = now + rnd.nextLong(STAGGER)
            lit[i] = !out
            on += if (out) -1 else 1
        }
    }

    init {
        contentDescription = "home: gallery, live view, settings"
    }

    // ---- the box column ----
    private val cols = Ui.COL_N
    private var rows = 0
    private var lit = BooleanArray(0)
    /** per box: the option whose orange box it is (or was, until it leaves the screen), or -1 */
    private var mark = IntArray(0)
    private var from = FloatArray(0)
    private var start = LongArray(0)
    /** the box each option owns now (gallery 0, live view 1, settings 2) */
    private val own = intArrayOf(-1, -1, -1)
    private var top = 0 // ring buffer: the physical row drawn first
    private var off = 0f
    private var last = 0L
    private var lastFlip = 0L
    private var running = false
    private var shown = false
    private var boostAt = -1L
    private var flash = -1
    private var flashAt = 0L
    private val rnd = Random(SystemClock.uptimeMillis())

    private val box get() = Ui.COL_BOX * Ui.u
    private val pitch get() = Ui.COL_PITCH * Ui.u
    private val x0 get() = Ui.COL_X0 * Ui.u
    private val y0 get() = Ui.COL_Y0 * Ui.u

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val n = ceil(h / pitch).toInt() + 2
        if (n != rows) seed(n)
    }

    private fun seed(n: Int) {
        rows = n
        val k = n * cols
        lit = BooleanArray(k)
        mark = IntArray(k) { -1 }
        from = FloatArray(k)
        start = LongArray(k)
        top = 0
        off = 0f
        own.fill(-1)
        for (r in 0 until n) fillRow(r)
        // gallery's box in the top third, live view's in the middle one, settings' in the bottom one, all on screen
        val vis = ((height - y0) / pitch).toInt().coerceAtLeast(6)
        val third = vis / 3
        place(0, 2 + rnd.nextInt((third - 1).coerceAtLeast(1)))
        place(1, 1 + third + rnd.nextInt((third - 1).coerceAtLeast(1)))
        place(2, 1 + 2 * third + rnd.nextInt((third - 1).coerceAtLeast(1)))
    }

    /** gives option [k] a box in the row drawn [vr]th, in a column not orange already */
    private fun place(k: Int, vr: Int) {
        val r = (top + vr.coerceIn(0, rows - 1)) % rows
        var c = rnd.nextInt(cols)
        for (t in 0 until cols) {
            if (mark[r * cols + c] < 0) break
            c = (c + 1) % cols
        }
        val i = r * cols + c
        mark[i] = k
        own[k] = i
    }

    /** a row coming in at the top: mostly lit like the band */
    private fun fillRow(r: Int) {
        for (c in 0 until cols) {
            val i = r * cols + c
            mark[i] = -1
            lit[i] = rnd.nextFloat() < if (awake) LIT else OFF_LIT
            from[i] = if (lit[i]) ON else OFF
            start[i] = 0
        }
        // an owned box can't be recycled (it hands over before it leaves), but if it ever is, it moves to the top
        for (k in own.indices) if (own[k] >= 0 && own[k] / cols == r) place(k, 0)
    }

    private fun drawnRow(physical: Int) = (physical - top + rows) % rows

    /** an owned box whose foot has gone past the screen's: its option moves to a box coming in at the top */
    private fun handOff() {
        val dy = off.roundToInt()
        for (k in own.indices) {
            val i = own[k]
            if (i < 0) continue
            val y = y0 + (drawnRow(i / cols) - 1) * pitch + dy
            if (y + box > height) place(k, 0)
        }
    }

    private fun alpha(i: Int, now: Long): Float {
        val to = if (lit[i]) ON else OFF
        val k = ((now - start[i]) / FADE.toFloat()).coerceIn(0f, 1f)
        val e = k * k * (3 - 2 * k)
        return from[i] + (to - from[i]) * e
    }

    /** the website's flicker: a few boxes a tick, keeping the lit share between 65 and 80 percent (grey: a fifth fewer, 52 to 64) */
    private fun flicker(now: Long) {
        val lo = if (awake) LO else OFF_LO
        val hi = if (awake) HI else OFF_HI
        val n = rows * cols
        var on = 0
        var plain = 0
        for (i in 0 until n) if (mark[i] < 0) {
            plain++
            if (lit[i]) on++
        }
        repeat(ceil(n / 48f).toInt()) {
            val f = on / plain.toFloat()
            val out = f > lo + .01f && (f > hi - .01f || rnd.nextBoolean())
            // a random box in the state to change (a few tries: cheaper than listing the pool)
            for (t in 0 until 12) {
                val i = rnd.nextInt(n)
                if (mark[i] >= 0 || lit[i] != out) continue
                from[i] = alpha(i, now)
                start[i] = now
                lit[i] = !out
                on += if (out) -1 else 1
                break
            }
        }
    }

    /** speeding up now (for the tests) */
    val boosting get() = boostAt >= 0

    /** the website's speed-up when it changes layer: a burst that dies away over 1.1 s */
    fun boost() {
        boostAt = SystemClock.uptimeMillis()
        if (running) {
            removeCallbacks(tick)
            postOnAnimation(tick)
        }
    }

    private fun waking(now: Long) = lvAt >= 0 && now - lvAt < lvMs

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.uptimeMillis()
            val dt = (now - last).coerceIn(0, 100)
            last = now
            // the slow drift, plus the speed-up's share (its speed falling off as (1 - p)²), worked out over just the
            // part of this frame since the speed-up began: the frame before it may be up to 100 ms back (the drift's
            // slow frames), and giving that whole gap the top speed made the column leap as it woke
            var d = dt * pitch / COL_MS
            if (boostAt >= 0) {
                val p0 = ((now - dt - boostAt) / BOOST_MS).coerceIn(0f, 1f)
                val p1 = ((now - boostAt) / BOOST_MS).coerceIn(0f, 1f)
                val q0 = 1 - p0
                val q1 = 1 - p1
                d += BOOST_PEAK * pitch / 1000f * BOOST_MS / 3f * (q0 * q0 * q0 - q1 * q1 * q1)
                if (p1 >= 1f) boostAt = -1
            }
            off += d
            while (off >= pitch) {
                off -= pitch
                // the bottom row leaves; it comes back in at the top as a new row
                top = (top - 1 + rows) % rows
                fillRow(top)
            }
            handOff()
            if (now - lastFlip >= 350) {
                lastFlip = now
                flicker(now)
            }
            invalidate()
            if (boostAt >= 0 || waking(now)) postOnAnimation(this) else postDelayed(this, FRAME_MS)
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        shown = isVisible
        updateRunning()
    }

    private fun updateRunning() {
        val move = shown && ValueAnimator.areAnimatorsEnabled()
        if (!ValueAnimator.areAnimatorsEnabled()) {
            lvAt = -1
            boostAt = -1
        }
        if (move == running) return
        running = move
        removeCallbacks(tick)
        if (move) {
            last = SystemClock.uptimeMillis()
            postOnAnimation(tick)
        }
    }

    /** a short line under option [k] for a moment (why it didn't open) */
    fun note(k: Int, t: String) {
        noteFor = k
        noteText = t
        noteUntil = SystemClock.uptimeMillis() + 1800
        postInvalidateDelayed(1900)
        invalidate()
    }

    // ---- where things are, for the windows ----
    /** the box option [k] owns now, or -1 */
    fun ownedBox(k: Int) = own.getOrElse(k) { -1 }

    /** where box [i] is drawn now; false if there is no such box */
    fun boxRect(i: Int, out: RectF): Boolean {
        if (i < 0 || i >= rows * cols) return false
        val x = x0 + (i % cols) * pitch
        val y = y0 + (drawnRow(i / cols) - 1) * pitch + off.roundToInt()
        out.set(x, y, x + box, y + box)
        return true
    }

    // ---- drawing ----
    override fun onDraw(c: Canvas) {
        val u = Ui.u
        val now = SystemClock.uptimeMillis()
        val s = box
        val step = pitch
        boxP.strokeWidth = (s * 1.3f / 20f).coerceAtLeast(1f)
        // 0 grey, 1 awake; in between, every box on its way between grey and its own colour
        val wake = level(now)
        val dy = off.roundToInt().toFloat()
        for (vr in 0 until rows) {
            val r = (top + vr) % rows
            val y = y0 + (vr - 1) * step + dy
            if (y > height || y + s < 0) continue
            for (col in 0 until cols) {
                val i = r * cols + col
                val a = alpha(i, now)
                // grey: a lit box is the locked grey, an unlit one all but gone
                val grey = if (mark[i] >= 0) Ui.LOCKED else Ui.blend(Ui.BG, Ui.LOCKED, a / ON)
                boxP.color = if (wake <= 0f) grey else {
                    val own = when {
                        i == flash && now - flashAt < FLASH_MS -> Ui.ACC2
                        mark[i] >= 0 -> Ui.onBg(Ui.ACC2, .95f)
                        else -> Ui.onBg(Ui.BOX, a)
                    }
                    Ui.blend(grey, own, wake)
                }
                path.rewind()
                Ui.chamfer(path, x0 + col * step, y, s)
                c.drawPath(path, boxP)
            }
        }

        optP.textSize = 17.6f * u
        noteP.textSize = 11f * u
        noteP.color = Ui.GREY
        val cx = optX()
        for (k in 0 until 3) {
            val b = btns[k]
            val y = optY(k)
            // the band between the brackets widens as it lights, as on the website (spread: 0 closed, 1 open)
            val extra = spread[k] * 30 * u
            val w = b.width(optP) + extra
            b.place(optP, cx - w / 2, y)
            b.r.right += extra
            // turned about its own middle to stand upright, the note under it with it
            c.save()
            c.rotate(turn, cx, b.r.centerY())
            drawOpt(c, b, k, extra)
            if (k == noteFor && now < noteUntil) {
                val t = noteText
                c.drawText(t, cx - noteP.measureText(t) / 2, y + 7 * u, noteP)
            }
            c.restore()
        }
        status?.let { drawStatus(c, it, u) }
    }

    /**
     * the status, in the strip along the foot that windows leave clear, right of the column. turned, it stands on
     * end there, as long as the room between the last option and the foot allows
     */
    private fun drawStatus(c: Canvas, line: String, u: Float) {
        val left = x0 + (cols - 1) * pitch + box + 6 * u
        val right = width - ThemeToggle.ROOM * u
        val side = abs(turn) / 90f
        val room = if (side < .5f) right - left else height - optY(2) - 34 * u
        val t = if (noteP.measureText(line) <= room) line else {
            line.take(noteP.breakText(line, true, room - noteP.measureText("…"), null)) + "…"
        }
        val w = noteP.measureText(t)
        val x = (optX() - w / 2).coerceIn(left, (right - w).coerceAtLeast(left))
        val cq = min(width, height) / 100f
        val base = height - 7 * cq + 4 * u
        // its middle: where it lies upright, or (turned) far enough up that its end stays clear of the foot
        val my = base - noteP.textSize * .35f
        val ty = height - 8 * u - w / 2
        val cy = my + (min(my, ty) - my) * side
        c.save()
        c.rotate(turn, x + w / 2, cy)
        c.drawText(t, x, base + (cy - my), noteP)
        c.restore()
    }

    /** whether a touch at [x], [y] lands on option [k], turned as it is drawn */
    private fun hitOpt(k: Int, x: Float, y: Float, slop: Float): Boolean {
        val b = btns[k]
        pt[0] = x
        pt[1] = y
        if (turn != 0f) {
            m.setRotate(-turn, b.r.centerX(), b.r.centerY())
            m.mapPoints(pt)
        }
        return b.hit(pt[0], pt[1], slop)
    }

    /** an option, with its two brackets pushed apart by [extra] */
    private fun drawOpt(c: Canvas, b: Btn, k: Int, extra: Float) {
        val lit = b.enabled && spread[k] > 0f
        val bw = optP.measureText("[ ")
        val r = b.r
        val base = r.bottom - optP.fontMetrics.descent
        if (lit) {
            Ui.backing.alpha = (0x12 * spread[k].coerceAtMost(1f)).toInt()
            c.drawRect(r.left + optP.measureText("["), r.top + optP.textSize * .15f, r.right - optP.measureText("]"),
                r.bottom - optP.textSize * .12f, Ui.backing)
            Ui.backing.alpha = 0x12
        }
        optP.color = if (!b.enabled) Ui.LOCKED else if (k == pressed || k == selected) Ui.ACC else Ui.INK
        c.drawText("[", r.left, base, optP)
        c.drawText(b.label, r.left + bw + extra / 2, base, optP)
        c.drawText("]", r.right - optP.measureText("]"), base, optP)
        optP.color = Ui.INK
    }

    private fun optX() = width * .61f
    private fun optY(k: Int) = height * (.24f + .24f * k) + optP.textSize * .35f

    // ---- touch ----
    private fun openBand(k: Int, open: Boolean) {
        anims[k]?.cancel()
        val a = ValueAnimator.ofFloat(spread[k], if (open) 1f else 0f)
        a.duration = 300
        a.interpolator = Ui.ease
        a.addUpdateListener {
            spread[k] = it.animatedValue as Float
            invalidate()
        }
        a.start()
        anims[k] = a
    }

    private fun inColumn(x: Float) = x >= x0 - 10 * Ui.u && x <= x0 + (cols - 1) * pitch + box + 10 * Ui.u

    /** the box at x, y, or the nearest one (a tap between boxes still counts); -1 off the column */
    private fun boxAt(x: Float, y: Float): Int {
        if (!inColumn(x)) return -1
        val gap = (pitch - box) / 2
        val col = floor((x - x0 + gap) / pitch).toInt().coerceIn(0, cols - 1)
        val vr = floor((y - y0 - off.roundToInt() + pitch + gap) / pitch).toInt()
        if (vr !in 0 until rows) return -1
        return ((top + vr) % rows) * cols + col
    }

    private var downX = 0f
    private var downY = 0f
    private var swiped = false
    private var moved = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.x
        val y = e.y
        val slop = 14 * Ui.u
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
                swiped = false
                moved = false
                pressed = btns.indices.firstOrNull { hitOpt(it, x, y, slop) } ?: -1
                if (pressed >= 0 && btns[pressed].enabled && pressed != selected) openBand(pressed, true)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = x - downX
                val dy = y - downY
                if (abs(dx) > 8 * Ui.u || abs(dy) > 8 * Ui.u) moved = true
                // a swipe down the column: the speed-up (camera or not; it never starts a look for one)
                if (!swiped && pressed < 0 && inColumn(downX) && dy > 28 * Ui.u && dy > abs(dx) * 1.2f) {
                    swiped = true
                    act.onColumnSwipe()
                }
            }
            MotionEvent.ACTION_UP -> {
                val k = pressed
                pressed = -1
                if (k >= 0) {
                    if (btns[k].enabled) {
                        if (k != selected) openBand(k, false)
                        if (hitOpt(k, x, y, slop)) act.onHomeOption(k)
                    } else {
                        note(k, "not built yet")
                    }
                } else if (!swiped && !moved) {
                    val i = boxAt(x, y)
                    if (i >= 0) {
                        if (online) {
                            flash = i
                            flashAt = SystemClock.uptimeMillis()
                            postInvalidateDelayed(FLASH_MS + 20)
                        }
                        act.onBox(i)
                    }
                }
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                if (pressed >= 0 && btns[pressed].enabled && pressed != selected) openBand(pressed, false)
                pressed = -1
                invalidate()
            }
        }
        return true
    }

    private companion object {
        const val COL_MS = 8000f
        const val FRAME_MS = 50L
        const val FADE = 1200L
        const val FLASH_MS = 700L
        const val WAKE_MS = 600L
        const val SLEEP_MS = 1000L
        const val STAGGER = 700L
        const val BOOST_MS = 1100f

        /** the speed-up's top speed in boxes a second: the website's 40 cqmin/s over its 4.56 cqmin pitch */
        const val BOOST_PEAK = 40f / 4.56f
        const val LO = .65f
        const val HI = .8f
        const val LIT = .72f

        /** the grey column's share of lit boxes, while there is no camera: a fifth fewer than when awake */
        const val OFF_LO = LO * .8f
        const val OFF_HI = HI * .8f
        const val OFF_LIT = LIT * .8f
        const val ON = .75f
        const val OFF = .07f
    }
}
