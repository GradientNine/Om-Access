package app.omaccess

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View

/**
 * the about window, out of [☰]: the app's name (in Europa, as everywhere it appears), its version, and two links that
 * open in the phone's browser: the repo's issues on GitHub, and the owner's site
 */
@SuppressLint("ViewConstructor")
class AboutView(ctx: Context, private val act: MainActivity) : View(ctx), Pane {
    private val name = Ui.text(Ui.europa, Ui.INK)
    private val small = Ui.text(Ui.euro, Ui.GREY)
    private val btnP = Ui.text(Ui.euro, Ui.INK)
    private val issues = Btn("report an issue on GitHub")
    private val site = Btn("les-is-more.pages.dev")
    private var pressed: Btn? = null
    private val version: String = runCatching {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
    }.getOrNull() ?: "?"

    init {
        contentDescription = "about OM - ACCESS, version $version"
    }

    override fun onDraw(c: Canvas) {
        val u = Ui.u
        name.color = Ui.INK
        name.textSize = 20 * u
        small.color = Ui.GREY
        small.textSize = 10.5f * u
        btnP.color = Ui.INK
        btnP.textSize = 14 * u
        val y1 = name.textSize * .8f
        c.drawText("OM - ACCESS", 0f, y1, name)
        val v = "version $version"
        c.drawText(v, width - small.measureText(v), y1, small)
        // the two links, one under the other, spread over what room is left
        val room = height - y1
        val y2 = y1 + room * .42f
        val y3 = y1 + room * .86f
        issues.place(btnP, 0f, y2)
        site.place(btnP, 0f, y3)
        issues.draw(c, btnP, pressed === issues)
        site.draw(c, btnP, pressed === site)
        // a note beside the site's link, if there is room for it on that line
        val note = "<-- check out my personal site"
        val nx = site.r.right + 8 * u
        if (nx + small.measureText(note) <= width) c.drawText(note, nx, y3, small)
        else c.drawText(note, 0f, y3 + small.textSize * 1.5f, small)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val slop = 8 * Ui.u
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> pressed = listOf(issues, site).firstOrNull { it.hit(e.x, e.y, slop) }
            MotionEvent.ACTION_UP -> {
                val b = pressed
                pressed = null
                if (b != null && b.hit(e.x, e.y, slop)) performClick(b)
            }
            MotionEvent.ACTION_CANCEL -> pressed = null
        }
        invalidate()
        return true
    }

    private fun performClick(b: Btn) {
        performClick()
        act.openLink(if (b === issues) ISSUES else SITE)
    }

    companion object {
        const val ISSUES = "https://github.com/GradientNine/Om-Access/issues"
        const val SITE = "https://les-is-more.pages.dev"
    }
}
