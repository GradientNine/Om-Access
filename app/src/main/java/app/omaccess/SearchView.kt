package app.omaccess

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View

/**
 * the camera search, in a low window across the middle: "Searching for camera…", the camera's Wi-Fi name, and a
 * Windows style busy bar: a frame with a run of [RUN] separate blocks in the highlight colour stepping across it, over
 * and over, until the camera answers or the [limit] is up. time only counts while the app is in front (Android's own
 * "connect" prompt can sit over it). [timedOut] is told once the time is up; [done] fills the bar.
 */
@SuppressLint("ViewConstructor")
class SearchView(ctx: Context, private val act: MainActivity, private val timedOut: () -> Unit) : View(ctx), Pane {
    private val head = Ui.text(Ui.euro, Ui.INK)
    private val small = Ui.text(Ui.euro, Ui.GREY)
    private val frame = Ui.line(Ui.BOX)
    private val block = android.graphics.Paint()

    /** the camera's Wi-Fi name, under the words */
    var ssid = ""

    /** how long the search may take, in ms */
    var limit = 10_000L

    private var spent = 0L
    private var last = 0L
    private var t0 = 0L
    private var shownStep = -1L
    private var running = false
    private var full = false

    init {
        contentDescription = "searching for the camera"
    }

    /** starts it from empty */
    fun start() {
        spent = 0
        full = false
        running = true
        last = SystemClock.uptimeMillis()
        t0 = last
        shownStep = -1
        removeCallbacks(tick)
        post(tick)
        invalidate()
    }

    /** the camera answered: the bar fills */
    fun done() {
        full = true
        running = false
        removeCallbacks(tick)
        invalidate()
    }

    fun stop() {
        running = false
        removeCallbacks(tick)
    }

    override fun hidden() = stop()

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.uptimeMillis()
            if (act.front) spent += (now - last).coerceAtMost(200)
            last = now
            // redrawn only when the blocks step
            val s = (now - t0) / STEP_MS
            if (s != shownStep) invalidate()
            if (spent >= limit) {
                running = false
                timedOut()
            } else postDelayed(this, STEP_MS - (now - t0) % STEP_MS)
        }
    }

    override fun onDraw(c: Canvas) {
        val u = Ui.u
        val w = width.toFloat()
        head.textSize = 13.5f * u
        head.color = Ui.INK
        small.textSize = 10.5f * u
        small.color = Ui.GREY
        val y1 = head.textSize
        c.drawText("Searching for camera…", 0f, y1, head)
        val name = ssid
        if (name.isNotEmpty()) c.drawText(name, w - small.measureText(name), y1, small)

        // the bar: a frame, and blocks with gaps (as many as fit) of which a run of RUN steps across, coming in at the
        // left and going out at the right
        val top = y1 + 9 * u
        val h = (height - top).coerceAtMost(16 * u)
        frame.color = Ui.BOX
        frame.strokeWidth = u
        c.drawRect(u / 2, top, w - u / 2, top + h, frame)
        val pad = 2.5f * u
        val bh = h - 2 * pad
        val gap = 2 * u
        val bw = bh * .66f
        val n = ((w - 2 * pad + gap) / (bw + gap)).toInt().coerceAtLeast(1)
        val s = (SystemClock.uptimeMillis() - t0) / STEP_MS
        shownStep = s
        val head = (s % (n + RUN)).toInt() // the block just past the run's front
        block.color = Ui.ACC2
        val step = (w - 2 * pad + gap) / n
        for (k in 0 until n) {
            if (!full && (k >= head || k < head - RUN)) continue
            val x = pad + k * step
            c.drawRect(x, top + pad, x + step - gap, top + pad + bh, block)
        }
    }

    private companion object {
        const val RUN = 4
        const val STEP_MS = 70L
    }
}
