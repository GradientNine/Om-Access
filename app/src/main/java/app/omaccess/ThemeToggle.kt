package app.omaccess

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/**
 * [◐] in the bottom-right corner, over home and over any window (windows leave the strip along the foot clear):
 * light or dark. the ring and its filled half are drawn, not a font's glyph. it covers the whole body but takes only
 * the touches that land on it, so everything else passes through. held sideways, it turns in place ([turn]).
 */
@SuppressLint("ViewConstructor")
class ThemeToggle(ctx: Context, private val onTheme: () -> Unit, private val placed: (Float) -> Unit) : View(ctx) {
    private val text = Ui.text(Ui.euro, Ui.GREY)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val half = Paint(Paint.ANTI_ALIAS_FLAG)
    private val oval = RectF()
    private val hit = RectF()
    private var down = false

    /** how far it is turned, in degrees (the activity's [MainActivity.turnNow]) */
    var turn = 0f
        set(v) {
            if (v != field) {
                field = v
                invalidate()
            }
        }

    init {
        contentDescription = "light or dark"
    }

    /** its left edge, for a view [w] x [h] (with [text] at its size) */
    private fun left(w: Int, h: Int): Float {
        text.textSize = SIZE * Ui.u
        return w - 6 * min(w, h) / 100f - 2 * text.measureText("[") - .8f * text.textSize
    }

    /** the top bar's [☰] is centred over this: say where its middle is */
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val x = left(w, h)
        placed(x + text.measureText("[") + .4f * text.textSize)
    }

    override fun onDraw(c: Canvas) {
        val u = Ui.u
        val x = left(width, height)
        val s = text.textSize
        text.color = Ui.GREY
        text.alpha = if (down) 140 else 255
        val bw = text.measureText("[")
        val rw = .8f * s
        val cq = min(width, height) / 100f
        val y = height - 7 * cq + .35f * s
        // a finger-sized target around it, inside the foot strip
        hit.set(x - 10 * u, height - 14 * cq, width.toFloat(), height.toFloat())
        val cx = x + bw + rw / 2
        val cy = y - .35f * s
        c.save()
        c.rotate(turn, cx, cy)
        c.drawText("[", x, y, text)
        c.drawText("]", x + bw + rw, y, text)
        val r = .3f * s
        ring.color = text.color
        ring.alpha = text.alpha
        ring.strokeWidth = .085f * s
        half.color = text.color
        half.alpha = text.alpha
        oval.set(cx - r, cy - r, cx + r, cy + r)
        c.drawArc(oval, if (Ui.dark) -90f else 90f, 180f, true, half)
        c.drawCircle(cx, cy, r, ring)
        c.restore()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!hit.contains(e.x, e.y)) return false
                down = true
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                down = false
                invalidate()
                if (hit.contains(e.x, e.y)) performClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                down = false
                invalidate()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTheme()
        return true
    }

    companion object {
        /** its text size, in u */
        const val SIZE = 15f

        /** the room it takes at the right of the foot strip, in u, for home's status line to keep clear of */
        const val ROOM = 34f
    }
}
