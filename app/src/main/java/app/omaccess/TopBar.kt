package app.omaccess

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

/**
 * the grey bar from the mockup: OM - ACCESS in Europa, centred over home's box column, [☰] on the right (its three
 * bars drawn, not a font's glyph). a tap on [☰] opens the about window ([onMenu]); anywhere else it goes home (closes
 * the open window). (light or dark is the corner's
 * [ThemeToggle].) the bar never turns with the phone: the title and [☰] stay as they are.
 * a thin line in the highlight colour along its foot shows how far a save has got ([progress], -1 when nothing is saving).
 */
@SuppressLint("ViewConstructor")
class TopBar(ctx: Context, private val onHome: () -> Unit, private val onMenu: () -> Unit) : View(ctx) {
    private val title = Ui.text(Ui.europa, Ui.WHITE)
    private val bar = Paint().apply { color = Ui.BAR }
    private val prog = Paint().apply { color = Ui.ACC2 }
    private var down = false
    private var downMenu = false

    /** where [☰] is drawn, brackets and all */
    val menuRect = android.graphics.RectF()

    /** the middle of the corner's [◐], which [☰] sits over (-1: not placed yet, then at the right edge) */
    var menuMid = -1f
        set(v) {
            if (v != field) {
                field = v
                invalidate()
            }
        }

    var progress = -1f
        set(v) {
            if (v != field) {
                field = v
                invalidate()
            }
        }

    init {
        contentDescription = "OM - ACCESS, home"
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(wSpec), (HEIGHT * Ui.u).toInt())

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val u = Ui.u
        bar.color = Ui.BAR
        title.color = Ui.TITLE
        c.drawRect(0f, 0f, w, h, bar)
        title.textSize = 20 * u
        // the capitals' middle on the bar's middle
        val y = (h + title.textSize * .7f) / 2
        title.alpha = 255
        val tw = title.measureText("OM - ACCESS")
        c.drawText("OM - ACCESS", (Ui.COL_MID * u - tw / 2).coerceAtLeast(4 * u), y, title)
        val bw = title.measureText("[")
        val s = title.textSize
        val mw = .94f * s
        val half = bw + mw / 2
        val x = (if (menuMid > 0) menuMid else w - 3 * u - half) - half
        menuRect.set(x, y - s * .8f, x + 2 * bw + mw, y + s * .2f)
        title.alpha = if (down && downMenu) 160 else 255
        c.drawText("[", x, y, title)
        Ui.menu(c, title, x + bw, y)
        c.drawText("]", x + bw + mw, y, title)

        prog.color = Ui.ACC2
        if (progress >= 0) c.drawRect(0f, h - .9f * u, w * progress.coerceIn(0f, 1f), h, prog)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                down = true
                // a finger is bigger than the brackets: the whole height of the bar, and some room either side
                downMenu = e.x >= menuRect.left - 10 * Ui.u && e.x <= menuRect.right + 10 * Ui.u
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                down = false
                invalidate()
                if (downMenu) onMenu() else performClick()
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
        onHome()
        return true
    }

    companion object {
        /** its height in u: room above and below the title */
        const val HEIGHT = 32f
    }
}
