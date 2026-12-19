package app.omaccess

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import kotlin.math.max
import kotlin.math.min

/** what a window holds can join in its opening (all optional) */
interface Pane {
    /** the window has finished opening, or this pane has just been put in an open one: start anything heavy now */
    fun shown() {}

    /** the window is closing, or this pane is being swapped out */
    fun hidden() {}

    /** rows that fade in one after another, as the website's do; null fades the whole pane in at once */
    fun rows(): List<View>? = null
}

/**
 * the website's window: it grows out of a box on home (an option's orange box, or the box that was tapped) to fill
 * most of the screen, in 450 ms on the site's easing, its cut corner shrinking from the box's to its own; then its
 * title and [ close ] fade in, then its contents, row after row. closing runs it back into the box, wherever that box
 * is now, the contents fading as it shrinks.
 *
 * the contents are laid out once, at the window's full size, and only clipped and faded while it moves: nothing is
 * measured again during the animation, and the pane is drawn from a hardware layer while it fades. the strip along
 * the screen's foot stays clear for home's status line.
 *
 * a [turnable] window turns with the phone ([turn]): held sideways, it keeps its place on the screen but its title,
 * corner and contents face the person, the contents laid out at the window's height by its width (turned with the
 * view's own rotation, so touches turn with them). it turns as it grows out of its box and back as it shrinks; a turn
 * while it is open swings the frame round in 450 ms, the contents fading out and back in laid out the new way. a
 * [full] window (live view) fills the whole body while it lies sideways, with no title or outline.
 */
@SuppressLint("ViewConstructor")
class Win(ctx: Context, private val box: (RectF) -> Boolean) : ViewGroup(ctx) {
    var title = ""
        set(v) {
            field = v
            invalidate()
        }

    /** the words in the corner's button: "close", or "back" when it goes back a step first */
    var closeLabel = "close"
        set(v) {
            field = v
            invalidate()
        }

    /** the corner's button was tapped (the activity decides: back a step, or close) */
    var onCloseTap: () -> Unit = {}

    /** the window has shrunk back into its box: take it away */
    var onClosed: () -> Unit = {}

    var content: View? = null
        private set

    /** whether it is closing (or closed): it takes no more touches */
    val closing get() = phase == CLOSING

    /** a low band across the middle instead of most of the screen (the camera search); set before [open] */
    var compact = false

    /** a [compact] window's half height, in hundredths of the screen's smaller side */
    var compactHalf = 13f

    /** what [grow] puts in once the window has its full size */
    private var pending: View? = null

    /** turns with the phone (see [turn]); set before [open] */
    var turnable = false

    /** fills the whole body while it lies sideways, with no title or outline (its pane has its own way to close) */
    var full = false

    /** told when [fullNow] changes */
    var onFull: (Boolean) -> Unit = {}

    /** filling the body now: [full], and lying sideways */
    var fullNow = false
        private set

    /** how far it turns: the phone's way up if [turnable], else 0 */
    private var tgt = 0

    /** how far it is turned now, and from where it set out */
    private var ang = 0f
    private var fromAng = 0f

    /** [fin] before turning: its width and height trade places when it lies sideways ([cur] is the same kind) */
    private val finL = RectF()
    private val m = Matrix()
    private val pt = FloatArray(2)

    private val from = RectF()
    private val to = RectF()
    private val cur = RectF()
    private val fin = RectF()
    private val inner = RectF()
    private var fromCut = 0f
    private var fromStroke = 0f
    private var cut = 0f
    private var stroke = 0f
    private var w0 = 1f
    private var phase = OPENING
    private var t0 = 0L
    private var revealAt = 0L
    private var headA = 0f
    private var bodyA = 0f
    private var fade = 1f

    private val path = Path()
    private val fill = Paint().apply { color = Ui.WHITE }
    private val frame = Ui.line(Ui.BOX)
    private val titleP = Ui.text(Ui.euro, Ui.ACC)
    private val closeP = Ui.text(Ui.euro, Ui.GREY).apply { letterSpacing = .12f }
    private val closeR = RectF()
    private var closeDown = false
    private var spread = 0f
    private var spreadAnim: ValueAnimator? = null

    init {
        setWillNotDraw(false)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    private val cq get() = min(width, height) / 100f

    /** puts [v] in the window; in an open window it fades in in place of what was there */
    fun setContent(v: View) {
        val old = content
        if (old === v) return
        (old as? Pane)?.hidden()
        if (old != null) removeView(old)
        (v.parent as? ViewGroup)?.removeView(v)
        content = v
        addView(v)
        v.alpha = 0f
        (v as? Pane)?.rows()?.forEach { it.alpha = 0f }
        if (phase == OPEN) {
            v.setLayerType(LAYER_TYPE_HARDWARE, null)
            revealAt = SystemClock.uptimeMillis()
            (v as? Pane)?.shown()
            run()
        }
        contentDescription = title
    }

    /**
     * the phone is held another way up ([a]: 0, -90 or 90, as [Tilt]). a [turnable] window turns to it: at once if it
     * hasn't been laid out yet, else from wherever it is now.
     */
    fun turn(a: Int) {
        val t = if (turnable) a else 0
        if (t == tgt || phase == CLOSING) return
        tgt = t
        if (width == 0) return
        from.set(cur)
        fromCut = cut
        fromStroke = stroke
        fromAng = ang
        t0 = SystemClock.uptimeMillis()
        if (phase == OPEN) {
            // the frame swings round with the contents hidden; they come back laid out the new way
            phase = TURNING
            headA = 0f
            content?.let { v ->
                v.alpha = 0f
                (v as? Pane)?.rows()?.forEach { it.alpha = 0f }
            }
        }
        place(width, height)
        requestLayout()
        run()
    }

    fun open() {
        phase = OPENING
        t0 = SystemClock.uptimeMillis()
        content?.setLayerType(LAYER_TYPE_HARDWARE, null)
        if (width > 0) start()
    }

    /**
     * a [compact] window grows to the full size, from where it is, on the same easing as opening; what it held goes at
     * once and [next] fades in once it is there
     */
    fun grow(next: View) {
        if (phase == CLOSING) return
        content?.let {
            (it as? Pane)?.hidden()
            removeView(it)
        }
        content = null
        pending = next
        compact = false
        from.set(cur)
        fromCut = cut
        fromStroke = stroke
        fromAng = ang
        phase = GROWING
        t0 = SystemClock.uptimeMillis()
        if (width > 0) place(width, height)
        requestLayout()
        run()
    }

    /** runs it back into its box; [onClosed] follows */
    fun close() {
        if (phase == CLOSING) return
        pending = null
        (content as? Pane)?.hidden()
        if (phase == OPENING && cur.isEmpty) {
            onClosed()
            return
        }
        phase = CLOSING
        t0 = SystemClock.uptimeMillis()
        from.set(cur)
        fromCut = cut
        fromStroke = stroke
        fromAng = ang
        w0 = max(1f, finL.width())
        content?.setLayerType(LAYER_TYPE_HARDWARE, null)
        run()
    }

    /** the box it grows from or shrinks to, as it is drawn: its cut corner and outline match the box's */
    private fun boxFrame(out: RectF): Float {
        if (!box(out) || out.isEmpty) {
            // no such box any more (the screen turned): the middle of where the window is
            val s = Ui.COL_BOX * Ui.u
            out.set(fin.centerX() - s / 2, fin.centerY() - s / 2, fin.centerX() + s / 2, fin.centerY() + s / 2)
        }
        val k = out.width() / 20f
        out.inset(.75f * k, .75f * k)
        return 5.25f * k
    }

    private fun start() {
        fromCut = boxFrame(from)
        fromStroke = (from.width() / 18.5f * 1.3f).coerceAtLeast(1f)
        cur.set(from)
        cut = fromCut
        stroke = fromStroke
        fromAng = 0f
        ang = 0f
        run()
    }

    override fun onMeasure(ws: Int, hs: Int) {
        val w = MeasureSpec.getSize(ws)
        val h = MeasureSpec.getSize(hs)
        setMeasuredDimension(w, h)
        place(w, h)
        val cw = MeasureSpec.makeMeasureSpec(max(0, inner.width().toInt()), MeasureSpec.EXACTLY)
        val ch = MeasureSpec.makeMeasureSpec(max(0, inner.height().toInt()), MeasureSpec.EXACTLY)
        for (i in 0 until childCount) getChildAt(i).measure(cw, ch)
    }

    /**
     * where the window ends up on the screen ([fin]), the same before turning ([finL]: sideways, its width and
     * height trade places about its middle), and its contents inside that ([inner], also before turning)
     */
    private fun place(w: Int, h: Int) {
        val c = min(w, h) / 100f
        val side = tgt != 0
        val f = full && (if (side) h > w else w > h)
        if (f != fullNow) {
            fullNow = f
            post { onFull(f) }
        }
        if (f) fin.set(0f, 0f, w.toFloat(), h.toFloat()) else fin.set(6 * c, 4 * c, w - 6 * c, h - 14 * c)
        if (compact) {
            val mid = fin.centerY()
            fin.set(fin.left, mid - compactHalf * c, fin.right, mid + compactHalf * c)
        }
        val cx = fin.centerX()
        val cy = fin.centerY()
        if (side) finL.set(cx - fin.height() / 2, cy - fin.width() / 2, cx + fin.height() / 2, cy + fin.width() / 2)
        else finL.set(fin)
        if (f) inner.set(finL) else inner.set(finL.left + 4 * c, finL.top + 7.5f * c, finL.right - 4 * c, finL.bottom - 3 * c)
    }

    /** the contents lie in [inner] and turn with the window, about its middle */
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) {
            val v = getChildAt(i)
            v.layout(inner.left.toInt(), inner.top.toInt(), inner.left.toInt() + v.measuredWidth, inner.top.toInt() + v.measuredHeight)
            v.pivotX = fin.centerX() - v.left
            v.pivotY = fin.centerY() - v.top
            v.rotation = tgt.toFloat()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (ow == 0 && phase == OPENING) start()
        else if (phase == OPEN) {
            cur.set(finL)
            ang = tgt.toFloat()
            cut = finCut()
            stroke = finStroke()
        }
    }

    /** the corner and outline it ends with: none when it fills the body */
    private fun finCut() = if (fullNow) 0f else 2.5f * cq
    private fun finStroke() = if (fullNow) 0f else 1.3f * Ui.u

    private val frameCb = Runnable { step() }

    private fun run() {
        removeCallbacks(frameCb)
        postOnAnimation(frameCb)
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    private fun step() {
        val now = SystemClock.uptimeMillis()
        val v = content
        val finCut = finCut()
        val finStroke = finStroke()
        var more = true
        when (phase) {
            OPENING, GROWING, TURNING -> {
                val p = ((now - t0) / MOVE_MS).coerceIn(0f, 1f)
                val e = Ui.ease.getInterpolation(p)
                cur.set(lerp(from.left, finL.left, e), lerp(from.top, finL.top, e), lerp(from.right, finL.right, e), lerp(from.bottom, finL.bottom, e))
                cut = lerp(fromCut, finCut, e)
                stroke = lerp(fromStroke, finStroke, e)
                ang = lerp(fromAng, tgt.toFloat(), e)
                if (p >= 1f) {
                    val was = phase
                    phase = OPEN
                    when (was) {
                        OPENING -> {
                            revealAt = now
                            (v as? Pane)?.shown()
                        }
                        GROWING -> pending?.let {
                            pending = null
                            setContent(it)
                        }
                        else -> {
                            // turned: the contents (laid out the new way by now) fade back in, as when they first came
                            revealAt = now
                            v?.setLayerType(LAYER_TYPE_HARDWARE, null)
                        }
                    }
                }
            }
            OPEN -> {
                cur.set(finL)
                ang = tgt.toFloat()
                cut = finCut
                stroke = finStroke
                val t = now - revealAt
                headA = (t / HEAD_MS).coerceIn(0f, 1f)
                val rows = (v as? Pane)?.rows()
                if (rows != null) {
                    v.alpha = 1f
                    for ((i, r) in rows.withIndex()) r.alpha = ((t - ROW_DELAY - ROW_STEP * i) / ROW_MS).coerceIn(0f, 1f)
                    more = t < ROW_DELAY + ROW_STEP * rows.size + ROW_MS
                } else {
                    bodyA = ((t - ROW_DELAY) / ROW_MS).coerceIn(0f, 1f)
                    v?.alpha = bodyA
                    more = bodyA < 1f || headA < 1f
                }
                if (!more) v?.setLayerType(LAYER_TYPE_NONE, null)
            }
            CLOSING -> {
                val p = ((now - t0) / MOVE_MS).coerceIn(0f, 1f)
                val e = 1 - (1 - p) * (1 - p) * (1 - p)
                val toCut = boxFrame(to)
                cur.set(lerp(from.left, to.left, e), lerp(from.top, to.top, e), lerp(from.right, to.right, e), lerp(from.bottom, to.bottom, e))
                ang = lerp(fromAng, 0f, e)
                cut = lerp(fromCut, toCut, e)
                stroke = lerp(fromStroke, (to.width() / 18.5f * 1.3f).coerceAtLeast(1f), e)
                fade = ((cur.width() / w0 - .3f) / .7f).coerceIn(0f, 1f)
                v?.alpha = min(v?.alpha ?: 0f, fade)
                if (p >= 1f) {
                    more = false
                    removeAllViews()
                    content = null
                    onClosed()
                }
            }
        }
        invalidate()
        if (more) postOnAnimation(frameCb)
    }

    // ---- drawing ----
    private fun shape(p: Path, r: RectF, k: Float) {
        p.rewind()
        p.moveTo(r.left + k, r.top)
        p.lineTo(r.right, r.top)
        p.lineTo(r.right, r.bottom)
        p.lineTo(r.left, r.bottom)
        p.lineTo(r.left, r.top + k)
        p.close()
    }

    override fun dispatchDraw(c: Canvas) {
        if (cur.isEmpty) return
        // drawn before turning, turned about its middle; the contents turn by their own rotation
        val cx = cur.centerX()
        val cy = cur.centerY()
        c.save()
        c.rotate(ang, cx, cy)
        shape(path, cur, cut)
        fill.color = Ui.BG
        c.drawPath(path, fill)
        val v = content
        if (phase != OPENING && phase != TURNING && v != null) {
            c.save()
            c.clipPath(path)
            c.rotate(-ang, cx, cy)
            // while closing, the contents turn back with the frame
            if (phase == CLOSING) c.rotate(ang - v.rotation, fin.centerX(), fin.centerY())
            super.dispatchDraw(c)
            c.restore()
        }
        if (stroke > .01f) {
            frame.strokeWidth = stroke
            frame.color = Ui.BOX
            c.drawPath(path, frame)
        }
        val a = if (phase == CLOSING) min(headA, fade) else headA
        if (a > 0f && !(fullNow && phase == OPEN)) drawHead(c, a)
        c.restore()
    }

    private fun drawHead(c: Canvas, a: Float) {
        val q = cq
        titleP.textSize = 3.2f * q
        closeP.textSize = max(13 * Ui.u, 1.7f * q)
        val base = cur.top + 2.5f * q + titleP.textSize * .8f
        titleP.color = Ui.ACC
        titleP.alpha = (255 * a).toInt()
        c.drawText(title, cur.left + 4 * q, base, titleP)

        // [ close ]: its brackets slide apart and a soft band fills between them while pressed, as on the website
        val extra = spread * 2.2f * q
        val bw = closeP.measureText("[ ")
        val lw = closeP.measureText(closeLabel)
        val ew = closeP.measureText(" ]")
        val right = cur.right - 2.5f * q
        val left = right - bw - lw - ew - extra
        closeR.set(left, base + closeP.fontMetrics.ascent, right, base + closeP.fontMetrics.descent)
        if (spread > 0f) {
            Ui.backing.alpha = (0x12 * spread).toInt()
            c.drawRect(left + closeP.measureText("["), closeR.top + closeP.textSize * .15f, right - closeP.measureText("]"),
                closeR.bottom - closeP.textSize * .12f, Ui.backing)
            Ui.backing.alpha = 0x12
        }
        closeP.color = if (closeDown) Ui.ACC else Ui.GREY
        closeP.alpha = (255 * a).toInt()
        c.drawText("[", left, base, closeP)
        c.drawText(closeLabel, left + bw + extra / 2, base, closeP)
        c.drawText("]", right - closeP.measureText("]"), base, closeP)
    }

    // ---- touch ----
    private fun spreadTo(v: Float) {
        spreadAnim?.cancel()
        spreadAnim = ValueAnimator.ofFloat(spread, v).apply {
            duration = 300
            interpolator = Ui.ease
            addUpdateListener {
                spread = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** a touch on the corner button: [x], [y] on the screen, turned back to where the button was drawn */
    private fun closeHit(x: Float, y: Float): Boolean {
        if (fullNow) return false
        pt[0] = x
        pt[1] = y
        m.setRotate(-ang, cur.centerX(), cur.centerY())
        m.mapPoints(pt)
        val s = 12 * Ui.u
        return pt[0] >= closeR.left - s && pt[0] <= closeR.right + s && pt[1] >= closeR.top - s && pt[1] <= closeR.bottom + s
    }

    /** while it moves, nothing inside takes a touch */
    override fun onInterceptTouchEvent(e: MotionEvent) = phase != OPEN

    /** touches that reach the window itself: its corner button; the rest (round the window too) go nowhere */
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (phase != OPEN) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (closeHit(e.x, e.y)) {
                closeDown = true
                spreadTo(1f)
            }
            MotionEvent.ACTION_UP -> if (closeDown) {
                closeDown = false
                spreadTo(0f)
                if (closeHit(e.x, e.y)) onCloseTap()
            }
            MotionEvent.ACTION_CANCEL -> if (closeDown) {
                closeDown = false
                spreadTo(0f)
            }
        }
        return true
    }

    private companion object {
        const val OPENING = 0
        const val OPEN = 1
        const val CLOSING = 2
        const val GROWING = 3
        const val TURNING = 4
        const val MOVE_MS = 450f
        const val HEAD_MS = 140f
        const val ROW_DELAY = 60f
        const val ROW_STEP = 25f
        const val ROW_MS = 150f
    }
}
