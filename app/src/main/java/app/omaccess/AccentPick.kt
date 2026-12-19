package app.omaccess

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.PopupWindow

/**
 * settings' own highlight colour, under the three presets: [ custom ] and a small box of the colour. tapping either
 * picks custom and opens a small window of the website's kind under it (above, if there's no room below), growing out
 * of the box: "custom colour", [ done ], and two bars to drag along, one for the hue and one for the shade (dark to
 * pale). [picked] gets each new colour as it moves, and [done] once the window closes (to keep it).
 */
@SuppressLint("ViewConstructor")
class AccentPick(
    ctx: Context,
    var hue: Float,
    var shade: Float,
    on: Boolean,
    private val picked: (Int) -> Unit,
    private val done: () -> Unit,
) : View(ctx) {
    private val btn = Btn("custom").apply { this.on = on }
    private val p = Ui.text(Ui.euro, Ui.INK)
    private val fill = Paint()
    private val ring = Ui.line(Ui.BOX)
    private val swatch = RectF()
    private var pressed = false
    private var pop: PopupWindow? = null

    var on: Boolean
        get() = btn.on
        set(v) {
            btn.on = v
            invalidate()
        }

    val colour get() = Ui.custom(hue, shade)

    /** the small window, while it is open (for the tests) */
    val window: View? get() = pop?.contentView

    init {
        contentDescription = "custom colour"
    }

    override fun onMeasure(ws: Int, hs: Int) = setMeasuredDimension(MeasureSpec.getSize(ws), (30 * Ui.u).toInt())

    override fun onDraw(c: Canvas) {
        val u = Ui.u
        p.textSize = 14 * u
        p.color = Ui.INK
        btn.place(p, 0f, 20 * u)
        btn.draw(c, p, pressed)
        val sx = btn.r.right + 8 * u
        swatch.set(sx, 7 * u, sx + 16 * u, 23 * u)
        fill.color = colour
        c.drawRect(swatch, fill)
        ring.color = Ui.BOX
        ring.strokeWidth = u
        c.drawRect(swatch, ring)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val slop = 8 * Ui.u
        val hit = btn.hit(e.x, e.y, slop) || e.x >= swatch.left - slop && e.x <= swatch.right + slop &&
            e.y >= swatch.top - slop && e.y <= swatch.bottom + slop
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!hit) return false
                pressed = true
            }
            MotionEvent.ACTION_UP -> {
                if (pressed && hit) open()
                pressed = false
            }
            MotionEvent.ACTION_CANCEL -> pressed = false
        }
        invalidate()
        return true
    }

    /** picks custom, and opens the small window to set it */
    fun open() {
        if (pop != null) return
        on = true
        picked(colour)
        val u = Ui.u
        val v = ColourWin(context)
        val w = width
        val h = (WIN_H * u).toInt()
        val at = IntArray(2)
        getLocationOnScreen(at)
        val screen = rootView.height
        val below = at[1] + height + h + 48 * u < screen
        val y = if (below) at[1] + height + (2 * u).toInt() else at[1] - h - (2 * u).toInt()
        val pw = PopupWindow(v, w, h, true)
        pw.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        pw.isOutsideTouchable = true
        pw.animationStyle = 0
        // a touch outside closes it the same way [ done ] does, shrinking back into the box
        pw.setTouchInterceptor { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                v.close()
                true
            } else false
        }
        pw.setOnDismissListener {
            pop = null
            done()
            invalidate()
        }
        pop = pw
        pw.showAtLocation(this, Gravity.TOP or Gravity.START, at[0], y)
        v.grow(swatch.centerX(), if (below) 0f else h.toFloat())
    }

    /** the small window: title, [ done ], the colour, the two bars */
    private inner class ColourWin(ctx: Context) : View(ctx) {
        private val title = Ui.text(Ui.euro, Ui.ACC)
        private val small = Ui.text(Ui.euro, Ui.GREY)
        private val frame = Ui.line(Ui.BOX)
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
        private val mark = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()
        private val doneB = Btn("done")
        private val hueR = RectF()
        private val shadeR = RectF()
        private val box = RectF()
        private var dragging: RectF? = null
        private var downDone = false
        private var hueShader: LinearGradient? = null
        private var shaderW = 0f
        private var closing = false

        init {
            contentDescription = "custom colour window"
        }

        fun grow(px: Float, py: Float) {
            pivotX = px
            pivotY = py
            scaleX = .2f
            scaleY = .2f
            alpha = 0f
            animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(260).setInterpolator(Ui.ease).start()
        }

        fun close() {
            if (closing) return
            closing = true
            animate().scaleX(.2f).scaleY(.2f).alpha(0f).setDuration(180).setInterpolator(Ui.ease)
                .withEndAction { pop?.dismiss() }.start()
        }

        override fun onDraw(c: Canvas) {
            val u = Ui.u
            val w = width.toFloat()
            val h = height.toFloat()
            val s = 1.3f * u
            // the website's window: a cut corner, a grey outline, the title in the highlight
            path.rewind()
            val k = 8 * u
            path.moveTo(s / 2 + k, s / 2)
            path.lineTo(w - s / 2, s / 2)
            path.lineTo(w - s / 2, h - s / 2)
            path.lineTo(s / 2, h - s / 2)
            path.lineTo(s / 2, s / 2 + k)
            path.close()
            bg.color = Ui.BG
            c.drawPath(path, bg)
            frame.color = Ui.BOX
            frame.strokeWidth = s
            c.drawPath(path, frame)

            val pad = 12 * u
            title.textSize = 14 * u
            title.color = Ui.ACC
            c.drawText("custom colour", pad, 24 * u, title)
            val bx = pad + title.measureText("custom colour") + 10 * u
            box.set(bx, 11 * u, bx + 16 * u, 27 * u)
            bar.shader = null
            bar.alpha = 255
            bar.color = colour
            c.drawRect(box, bar)
            frame.strokeWidth = u
            c.drawRect(box, frame)
            small.textSize = 14 * u
            small.color = Ui.INK
            doneB.place(small, w - pad - doneB.width(small), 24 * u)
            doneB.draw(c, small, downDone)

            small.textSize = 10.5f * u
            small.color = Ui.GREY
            val bw = w - 2 * pad
            c.drawText("hue", pad, 44 * u, small)
            hueR.set(pad, 48 * u, pad + bw, 62 * u)
            c.drawText("shade", pad, 78 * u, small)
            shadeR.set(pad, 82 * u, pad + bw, 96 * u)
            if (hueShader == null || shaderW != bw) {
                shaderW = bw
                val hs = IntArray(7) { Ui.custom(it * 60f, .5f) }
                hueShader = LinearGradient(pad, 0f, pad + bw, 0f, hs, null, Shader.TileMode.CLAMP)
            }
            bar.shader = hueShader
            c.drawRect(hueR, bar)
            bar.shader = LinearGradient(pad, 0f, pad + bw, 0f,
                intArrayOf(Ui.custom(hue, 0f), Ui.custom(hue, .5f), Ui.custom(hue, 1f)), null, Shader.TileMode.CLAMP)
            c.drawRect(shadeR, bar)
            bar.shader = null

            // where each stands: a thin upright line through the bar
            mark.color = Ui.INK
            for ((r, t) in listOf(hueR to hue / 360f, shadeR to shade)) {
                val x = (r.left + t * r.width()).coerceIn(r.left + u, r.right - u)
                c.drawRect(x - u, r.top - 3 * u, x + u, r.bottom + 3 * u, mark)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (closing) return true
            val slop = 8 * Ui.u
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downDone = doneB.hit(e.x, e.y, slop)
                    dragging = when {
                        downDone -> null
                        e.y >= hueR.top - slop && e.y <= hueR.bottom + slop -> hueR
                        e.y >= shadeR.top - slop && e.y <= shadeR.bottom + slop -> shadeR
                        else -> null
                    }
                    dragging?.let { move(it, e.x) }
                }
                MotionEvent.ACTION_MOVE -> dragging?.let { move(it, e.x) }
                MotionEvent.ACTION_UP -> {
                    if (downDone && doneB.hit(e.x, e.y, slop * 1.5f)) close()
                    downDone = false
                    dragging = null
                }
                MotionEvent.ACTION_CANCEL -> {
                    downDone = false
                    dragging = null
                }
            }
            invalidate()
            return true
        }

        private fun move(r: RectF, x: Float) {
            val t = ((x - r.left) / r.width()).coerceIn(0f, 1f)
            if (r === hueR) hue = t * 360f else shade = t
            on = true
            picked(colour)
            this@AccentPick.invalidate()
        }
    }

    private companion object {
        const val WIN_H = 108f
    }
}
