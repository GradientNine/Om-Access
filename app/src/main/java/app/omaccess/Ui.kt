package app.omaccess

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import kotlin.math.min

/**
 * the look, shared by every screen: the user's mockup and their website (the same greys, the same orange, the same
 * cut-corner boxes and [ bracketed ] buttons). Europa is only for the title (OM - ACCESS); everything else is EuroStyle.
 * both fonts are cut down to the characters the app uses (assets/fonts). ☰ is drawn as three bars ([menu]), to the
 * proportions of the website's title-screen glyph, so no font is needed for it.
 */
object Ui {
    const val WHITE = -1

    // the palette, light or dark ([theme]); every view takes its colours from here as it draws
    var dark = false
        private set
    var BG = WHITE
        private set
    var INK = 0xFF111111.toInt()
        private set
    var GREY = 0xFF8A8A8A.toInt()
        private set
    var FAINT = 0xFFE4E4E4.toInt()
        private set
    var LOCKED = 0xFFD8D8D8.toInt()
        private set
    var BAR = 0xFF808080.toInt()
        private set
    var BOX = 0xFFA3A3A3.toInt()
        private set

    /** the top bar's title */
    var TITLE = WHITE
        private set

    // BG, INK, GREY, FAINT, LOCKED, BAR, BOX, TITLE in light and in dark
    private val LIGHT = intArrayOf(WHITE, 0xFF111111.toInt(), 0xFF8A8A8A.toInt(), 0xFFE4E4E4.toInt(),
        0xFFD8D8D8.toInt(), 0xFF808080.toInt(), 0xFFA3A3A3.toInt(), WHITE)
    private val DARK = intArrayOf(0xFF111111.toInt(), 0xFFE6E6E6.toInt(), 0xFF8A8A8A.toInt(), 0xFF2A2A2A.toInt(),
        0xFF3A3A3A.toInt(), 0xFF2E2E2E.toInt(), 0xFF9E9E9E.toInt(), 0xFFE6E6E6.toInt())

    /** how dark the colours are now: 0 light, 1 dark, between while the switch shifts them */
    var darkness = 0f
        private set

    fun theme(dark: Boolean) {
        this.dark = dark
        mix(if (dark) 1f else 0f)
    }

    /** every colour [t] of the way from its light value to its dark one */
    fun mix(t: Float) {
        darkness = t
        BG = blend(LIGHT[0], DARK[0], t)
        INK = blend(LIGHT[1], DARK[1], t)
        GREY = blend(LIGHT[2], DARK[2], t)
        FAINT = blend(LIGHT[3], DARK[3], t)
        LOCKED = blend(LIGHT[4], DARK[4], t)
        BAR = blend(LIGHT[5], DARK[5], t)
        BOX = blend(LIGHT[6], DARK[6], t)
        TITLE = blend(LIGHT[7], DARK[7], t)
    }

    /**
     * the highlight, as the owner picks it in settings ([accent]): text, and the brighter one for outlines. orange is
     * the website's home accent (two shades); green and blue are its other layers' (one shade each, as there)
     */
    var ACC = 0xFFF2651C.toInt()
        private set
    var ACC2 = ORANGE
        private set

    /** the soft backing behind a highlighted option: the highlight at 7 percent, as the website's rgba(...,.07) */
    var ACCT = 0x12FF8D2C
        private set

    const val ORANGE = 0xFFFF8D2C.toInt()
    const val GREEN = 0xFF82C703.toInt()
    const val BLUE = 0xFF3EAAEA.toInt()

    /** a colour of [hue] (0 to 360), pure at [shade] .5, darker below it, paler above (never black or white) */
    fun custom(hue: Float, shade: Float): Int {
        val pure = android.graphics.Color.HSVToColor(floatArrayOf(hue, .85f, .95f))
        return if (shade < .5f) blend(pure, 0xFF000000.toInt(), (.5f - shade) * 1.3f)
        else blend(pure, WHITE, (shade - .5f) * 1.3f)
    }

    /** takes [c] as the highlight (one of the three above, or the owner's own colour) */
    fun accent(c: Int) {
        ACC2 = c or (0xFF shl 24)
        ACC = if (ACC2 == ORANGE) 0xFFF2651C.toInt() else ACC2
        ACCT = (ACC2 and 0xFFFFFF) or 0x12000000
        backing.color = ACCT
    }

    lateinit var europa: Typeface
        private set
    lateinit var euro: Typeface
        private set

    /**
     * one design unit in px: 1 dp on a 400 dp wide phone (the mockup is drawn at 2.5 px a unit), a little more on
     * tablets so things keep their proportions
     */
    var u = 1f
        private set

    /**
     * home's box column, in units: [COL_N] boxes of [COL_BOX] every [COL_PITCH], the first at [COL_X0]. three wide,
     * 80.4 across (as wide as the mockup's four were), the boxes keeping the mockup's share of the pitch
     */
    const val COL_N = 3
    const val COL_X0 = 56f
    const val COL_PITCH = 30.3f
    const val COL_BOX = 19.8f
    const val COL_Y0 = 5.6f

    /** the column's middle, in units: the title sits over it */
    const val COL_MID = COL_X0 + ((COL_N - 1) * COL_PITCH + COL_BOX) / 2

    /** the website's easing, cubic-bezier(.2,.8,.2,1): quick out of the blocks, a long soft landing */
    val ease = PathInterpolator(.2f, .8f, .2f, 1f)

    fun init(ctx: Context) {
        if (!::euro.isInitialized) {
            europa = Typeface.createFromAsset(ctx.assets, "fonts/europa.otf")
            euro = Typeface.createFromAsset(ctx.assets, "fonts/eurostyle.ttf")
        }
        metrics(ctx.resources)
    }

    fun metrics(res: Resources) {
        val dm = res.displayMetrics
        val minDp = min(dm.widthPixels, dm.heightPixels) / dm.density
        u = dm.density * (minDp / 400f).coerceIn(.85f, 1.6f)
    }

    fun text(tf: Typeface, color: Int) = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = tf
        this.color = color
    }

    fun line(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        this.color = color
    }

    val backing = Paint().apply { color = ACCT }

    /** the website's box: a square with its top left corner cut (M6 .75H19.25V19.25H.75V6Z on a 20 x 20 grid) */
    fun chamfer(p: Path, x: Float, y: Float, s: Float) {
        val k = s / 20f
        p.moveTo(x + 6 * k, y + .75f * k)
        p.lineTo(x + 19.25f * k, y + .75f * k)
        p.lineTo(x + 19.25f * k, y + 19.25f * k)
        p.lineTo(x + .75f * k, y + 19.25f * k)
        p.lineTo(x + .75f * k, y + 6 * k)
        p.close()
    }

    /**
     * ☰ at the text size of [p], its left edge at [x] on the baseline [y]: three bars as the glyph draws them
     * (Noto Sans Symbols 2: bars 0.744 em long, 0.111 em thick, 0.067 / 0.295 / 0.523 em up; 0.94 em wide).
     * returns its width.
     */
    fun menu(c: Canvas, p: Paint, x: Float, y: Float): Float {
        val s = p.textSize
        for (k in 0 until 3) {
            val b = y - (.067f + .228f * k) * s
            c.drawRect(x + .098f * s, b - .111f * s, x + .842f * s, b, p)
        }
        return .94f * s
    }

    /** [color] at [alpha] (0 to 1) over the background, as one solid colour */
    fun onBg(color: Int, alpha: Float) = blend(BG, color or (0xFF shl 24), alpha)

    /** a colour part way from [a] to [b] (each channel, alpha too) */
    fun blend(a: Int, b: Int, t: Float): Int {
        if (t <= 0f) return a
        if (t >= 1f) return b
        fun ch(sh: Int) = (((a ushr sh) and 0xFF) + (((b ushr sh) and 0xFF) - ((a ushr sh) and 0xFF)) * t).toInt() shl sh
        return ch(24) or ch(16) or ch(8) or ch(0)
    }

    fun mb(bytes: Long): String = when {
        bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1e6)
        bytes >= 1000 -> "${bytes / 1000} KB"
        else -> "$bytes B"
    }
}

/**
 * a [ bracketed ] button, as on the website: pressed (or on), its words turn the accent and a soft orange band fills
 * the space between the brackets. it draws itself from a cached string, so a frame allocates nothing.
 */
class Btn(label: String) {
    var label = label
        set(v) {
            if (v != field) {
                field = v
                shown = "[ $v ]"
            }
        }
    private var shown = "[ $label ]"
    val r = RectF()
    private var base = 0f
    var on = false
    var enabled = true
    var visible = true

    fun width(p: Paint) = p.measureText(shown)

    /** puts the button's left edge at [x], on the baseline [y] */
    fun place(p: Paint, x: Float, y: Float) {
        base = y
        r.set(x, y + p.fontMetrics.ascent, x + width(p), y + p.fontMetrics.descent)
    }

    fun draw(c: Canvas, p: Paint, pressed: Boolean) {
        if (!visible) return
        val lit = enabled && (pressed || on)
        if (lit) {
            val bw = p.measureText("[")
            c.drawRect(r.left + bw, r.top + p.textSize * .15f, r.right - bw, r.bottom - p.textSize * .12f, Ui.backing)
        }
        val was = p.color
        p.color = if (!enabled) Ui.LOCKED else if (lit) Ui.ACC else was
        c.drawText(shown, r.left, base, p)
        p.color = was
    }

    /** a touch at x, y with [slop] of room round the words (fingers are bigger than letters) */
    fun hit(x: Float, y: Float, slop: Float) =
        visible && x >= r.left - slop && x <= r.right + slop && y >= r.top - slop && y <= r.bottom + slop
}

/**
 * a row of [ bracketed ] buttons drawn by one view. [pick] gets the index of the one tapped. with [radio], one of
 * them stays on (a choice); otherwise they are plain buttons. [centred] puts the row in the middle.
 */
@SuppressLint("ViewConstructor")
class BtnRow(
    ctx: Context,
    labels: Array<String>,
    private val radio: Boolean = false,
    current: Int = -1,
    private val centred: Boolean = false,
    private val pick: (Int) -> Unit,
) : View(ctx) {
    val btns = Array(labels.size) { Btn(labels[it]).apply { on = radio && it == current } }
    private val p = Ui.text(Ui.euro, Ui.INK)
    private var pressed: Btn? = null

    fun label(i: Int, s: String) {
        btns[i].label = s
        invalidate()
    }

    fun show(i: Int, visible: Boolean) {
        btns[i].visible = visible
        invalidate()
    }

    override fun onMeasure(ws: Int, hs: Int) = setMeasuredDimension(MeasureSpec.getSize(ws), (30 * Ui.u).toInt())

    override fun onDraw(c: Canvas) {
        val u = Ui.u
        p.textSize = 14 * u
        p.color = Ui.INK
        val gap = 12 * u
        var total = -gap
        for (b in btns) if (b.visible) total += b.width(p) + gap
        var x = if (centred) ((width - total) / 2).coerceAtLeast(0f) else 0f
        val base = height / 2f + 5 * u
        for (b in btns) {
            if (!b.visible) continue
            b.place(p, x, base)
            b.draw(c, p, b === pressed)
            x += b.width(p) + gap
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val slop = 6 * Ui.u
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> pressed = btns.firstOrNull { it.visible && it.enabled && it.hit(e.x, e.y, slop) }
            MotionEvent.ACTION_UP -> {
                pressed?.takeIf { it.hit(e.x, e.y, slop) }?.let { hit ->
                    if (radio) for (b in btns) b.on = b === hit
                    pick(btns.indexOf(hit))
                }
                pressed = null
            }
            MotionEvent.ACTION_CANCEL -> pressed = null
        }
        invalidate()
        return pressed != null || e.actionMasked != MotionEvent.ACTION_DOWN
    }
}
