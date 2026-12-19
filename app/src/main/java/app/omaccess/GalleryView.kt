package app.omaccess

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.OverScroller
import app.omaccess.core.Shot
import kotlin.math.max
import kotlin.math.min

/**
 * the photos on the camera, newest first, one tile per shot (a RAW+JPEG pair is one tile). one view draws the whole
 * grid, and only the tiles on screen: no view per tile, no adapter, nothing allocated while scrolling. thumbnails are
 * asked for as their tiles come into view, the most recently shown first.
 *
 * it sits in the gallery window, under the window's title. tap a tile to look at it (in the same window); press
 * and hold to start choosing, then tap to add or take away; [ save ] saves them.
 * [ get new ] saves every shot not saved yet (JPEG, RAW or both: settings). a small orange corner marks saved shots.
 */
@SuppressLint("ViewConstructor")
class GalleryView(ctx: Context, private val act: MainActivity) : View(ctx) {
    var shots: List<Shot> = emptyList()
        private set
    private var status = ""
    private val sel = HashSet<Int>()
    /** per shot: all of it (as settings picks) is on the phone already. kept here, not worked out per frame */
    private var saved = BooleanArray(0)
    var selecting = false
        private set

    /** said in the middle when there are no shots to show (why, and what to do); null for nothing */
    var notice: String? = null
        set(v) {
            field = v
            invalidate()
        }

    /** the footer's line while a save runs (null: no save) */
    var saveLine: String? = null
        set(v) {
            val was = field != null
            field = v
            if (was != (v != null)) relayout()
            invalidate()
        }

    private val headP = Ui.text(Ui.euro, Ui.GREY)
    private val btnP = Ui.text(Ui.euro, Ui.INK)
    private val tagP = Ui.text(Ui.euro, Ui.WHITE)
    private val bmpP = Paint(Paint.FILTER_BITMAP_FLAG)
    private val placeP = Ui.line(Ui.FAINT)
    private val selP = Ui.line(Ui.ACC2)
    private val tagBg = Paint().apply { color = 0x8C000000.toInt() }
    private val savedP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACC2 }
    private val rule = Paint().apply { color = Ui.FAINT }
    private val path = Path()
    private val src = Rect()
    private val dst = RectF()

    private val getNew = Btn("get new")
    private val selectB = Btn("select")
    private val retry = Btn("retry")
    private val saveB = Btn("save")
    private val allB = Btn("all")
    private val cancelB = Btn("cancel")
    private val stopB = Btn("stop")
    private val headBtns = arrayOf(retry, getNew, selectB)
    private val footBtns = arrayOf(saveB, allB, cancelB, stopB)
    private var pressedBtn: Btn? = null
    private var failed = false

    private var cols = 3
    private var cell = 0f
    private var gap = 0f
    private var headH = 0f
    private var footH = 0f
    private var scroll = 0f
    private val scroller = OverScroller(ctx)

    @Volatile private var firstVis = 0
    @Volatile private var lastVis = -1
    @Volatile private var shown = false

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            scrollTo(scroll + dy)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            scroller.fling(0, scroll.toInt(), 0, -vy.toInt(), 0, 0, 0, maxScroll().toInt())
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val i = indexAt(e.x, e.y)
            if (i < 0) return false
            if (selecting) toggle(i) else act.openViewer(shots, i)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val i = indexAt(e.x, e.y)
            if (i < 0) return
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (!selecting) {
                selecting = true
                relayout()
            }
            sel.add(i)
            invalidate()
        }
    })

    init {
        contentDescription = "gallery"
    }

    fun setShots(list: List<Shot>) {
        shots = list
        refreshSaved()
        sel.clear()
        if (selecting) {
            selecting = false
            relayout()
        }
        scrollTo(scroll)
        invalidate()
    }

    /** after a save, or when settings changes what a save takes */
    fun refreshSaved() {
        saved = BooleanArray(shots.size) { i -> act.prefs.pick(shots[i]).all { act.saver.has(it) } }
        invalidate()
    }

    fun setStatus(text: String, failed: Boolean = false) {
        status = text
        this.failed = failed
        invalidate()
    }

    /** back: first leaves choosing; false when there was nothing to leave */
    fun back(): Boolean {
        if (!selecting) return false
        endSelect()
        return true
    }

    private fun endSelect() {
        selecting = false
        sel.clear()
        relayout()
        invalidate()
    }

    private fun toggle(i: Int) {
        if (!sel.remove(i)) sel.add(i)
        invalidate()
    }

    // ---- geometry ----
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = relayout()

    private fun relayout() {
        val u = Ui.u
        gap = 2 * u
        headH = 28 * u
        footH = if (selecting || saveLine != null) 34 * u else 0f
        cols = max(3, ((width + gap) / (118 * u + gap)).toInt())
        cell = (width - gap * (cols - 1)) / cols
        scrollTo(scroll)
    }

    private fun rowsOf(n: Int) = (n + cols - 1) / cols
    private fun maxScroll() = max(0f, rowsOf(shots.size) * (cell + gap) + 8 * Ui.u - (height - headH - footH))

    private fun scrollTo(y: Float) {
        scroll = y.coerceIn(0f, maxScroll())
        invalidate()
    }

    private fun indexAt(x: Float, y: Float): Int {
        if (y < headH || y > height - footH || cell <= 0) return -1
        val col = (x / (cell + gap)).toInt()
        val row = ((y - headH + scroll) / (cell + gap)).toInt()
        val i = row * cols + col
        return if (col in 0 until cols && i in shots.indices) i else -1
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scroll = scroller.currY.toFloat().coerceIn(0f, maxScroll())
            postInvalidateOnAnimation()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        shown = isVisible
        if (!isVisible) Jobs.cam.clearThumbs()
    }

    // ---- drawing ----
    override fun onDraw(c: Canvas) {
        val u = Ui.u
        headP.color = Ui.GREY
        btnP.color = Ui.INK
        placeP.color = Ui.FAINT
        rule.color = Ui.FAINT
        val w = width.toFloat()
        val h = height.toFloat()
        drawHead(c, w, u)

        val gridTop = headH
        val gridBot = h - footH
        c.save()
        c.clipRect(0f, gridTop, w, gridBot)
        val pitch = cell + gap
        val r0 = max(0, (scroll / pitch).toInt())
        val r1 = min(rowsOf(shots.size) - 1, ((scroll + gridBot - gridTop) / pitch).toInt())
        firstVis = r0 * cols
        lastVis = min(shots.size - 1, (r1 + 1) * cols - 1)
        tagP.textSize = 9 * u
        placeP.strokeWidth = max(1f, u)
        selP.strokeWidth = 2.2f * u
        selP.color = Ui.ACC2
        savedP.color = Ui.ACC2
        val cam = act.link.camera
        for (row in r0..r1) {
            val y = gridTop + row * pitch - scroll
            for (col in 0 until cols) {
                val i = row * cols + col
                if (i >= shots.size) break
                drawTile(c, i, col * pitch, y, u, cam != null)
            }
        }
        // the row below the screen too, so a slow scroll finds it ready
        if (cam != null) {
            val next = (r1 + 1) * cols
            for (i in next until min(shots.size, next + cols)) want(i)
        }
        c.restore()
        val n = notice
        if (n != null && shots.isEmpty()) drawNotice(c, n, w, gridTop, u)
        if (footH > 0) drawFoot(c, w, h, u)
    }

    private fun want(i: Int) {
        val s = shots[i]
        act.thumbs.want(s.face, act.link.camera, { shown && i >= firstVis - cols && i <= lastVis + cols }) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawTile(c: Canvas, i: Int, x: Float, y: Float, u: Float, online: Boolean) {
        val s = shots[i]
        val b = act.thumbs[s.face]
        dst.set(x, y, x + cell, y + cell)
        if (b != null) {
            // the camera's 4:3 thumbnail, its middle cropped square
            val side = min(b.width, b.height)
            src.set((b.width - side) / 2, (b.height - side) / 2, (b.width + side) / 2, (b.height + side) / 2)
            c.drawBitmap(b, src, dst, bmpP)
        } else {
            val k = cell * .26f
            path.rewind()
            Ui.chamfer(path, x + (cell - k) / 2, y + (cell - k) / 2, k)
            c.drawPath(path, placeP)
            if (online) want(i)
        }
        val tag = s.label
        if (tag != "JPG") {
            val tw = tagP.measureText(tag)
            c.drawRect(x, y + cell - 13 * u, x + tw + 6 * u, y + cell, tagBg)
            c.drawText(tag, x + 3 * u, y + cell - 3.5f * u, tagP)
        }
        if (i < saved.size && saved[i]) {
            val k = 9 * u
            path.rewind()
            path.moveTo(x + cell - k, y)
            path.lineTo(x + cell, y)
            path.lineTo(x + cell, y + k)
            path.close()
            c.drawPath(path, savedP)
        }
        if (i in sel) {
            c.drawRect(dst, Ui.backing)
            path.rewind()
            Ui.chamfer(path, x + 2 * u, y + 2 * u, cell - 4 * u)
            c.drawPath(path, selP)
        }
    }

    /** [t] in lines broken at spaces, centred, from [top] down */
    private fun drawNotice(c: Canvas, t: String, w: Float, top: Float, u: Float) {
        headP.textSize = 12f * u
        val room = w - 16 * u
        var rest = t
        var y = top + 40 * u
        while (rest.isNotEmpty()) {
            var n = headP.breakText(rest, true, room, null)
            if (n < rest.length) rest.lastIndexOf(' ', n).takeIf { it > 0 }?.let { n = it }
            val line = rest.substring(0, n).trim()
            c.drawText(line, (w - headP.measureText(line)) / 2, y, headP)
            rest = rest.substring(n).trimStart()
            y += 18 * u
        }
    }

    private fun drawHead(c: Canvas, w: Float, u: Float) {
        headP.textSize = 11.5f * u
        btnP.textSize = 13f * u
        val base = headH / 2 + 4.5f * u
        var x = w - 4 * u
        val missing = act.thumbs.failedCount
        retry.visible = (failed || missing > 0) && saveLine == null
        getNew.visible = !selecting && !failed && shots.isNotEmpty()
        selectB.visible = !selecting && !failed && shots.isNotEmpty()
        getNew.enabled = saveLine == null
        for (k in headBtns.indices.reversed()) {
            val b = headBtns[k]
            if (!b.visible) continue
            x -= b.width(btnP)
            b.place(btnP, x, base)
            b.draw(c, btnP, b === pressedBtn)
            x -= 6 * u
        }
        val line = when {
            selecting -> "${sel.size} chosen"
            !failed && missing > 0 -> "$missing thumbnails didn't load: ${act.thumbs.why}"
            else -> status
        }
        // the status gives way to the buttons rather than running under them
        val room = x - 4 * u - 4 * u
        val t = if (headP.measureText(line) <= room) line else {
            val n = headP.breakText(line, true, room - headP.measureText("…"), null)
            line.take(n) + "…"
        }
        c.drawText(t, 4 * u, base, headP)
        c.drawRect(0f, headH - max(1f, .5f * u), w, headH, rule)
    }

    private fun drawFoot(c: Canvas, w: Float, h: Float, u: Float) {
        val top = h - footH
        c.drawRect(0f, top, w, top + max(1f, .5f * u), rule)
        val base = top + footH / 2 + 4.5f * u
        for (b in footBtns) b.visible = false
        val line = saveLine
        if (line != null) {
            headP.textSize = 11.5f * u
            stopB.visible = true
            val bx = w - 4 * u - stopB.width(btnP)
            stopB.place(btnP, bx, base)
            stopB.draw(c, btnP, stopB === pressedBtn)
            c.drawText(line, 4 * u, base, headP)
            return
        }
        saveB.label = if (sel.isEmpty()) "save" else "save ${sel.size}"
        saveB.enabled = sel.isNotEmpty()
        var x = 4 * u
        for (b in arrayOf(saveB, allB, cancelB)) {
            b.visible = true
            b.place(btnP, x, base)
            b.draw(c, btnP, b === pressedBtn)
            x += b.width(btnP) + 10 * u
        }
    }

    // ---- touch ----
    private fun btnAt(x: Float, y: Float): Btn? {
        val slop = 8 * Ui.u
        if (y <= headH) return headBtns.firstOrNull { it.visible && it.enabled && it.hit(x, y, slop) }
        if (footH > 0 && y >= height - footH) return footBtns.firstOrNull { it.visible && it.enabled && it.hit(x, y, slop) }
        return null
    }

    private fun press(b: Btn) {
        when (b) {
            retry -> if (failed) act.relist() else {
                act.thumbs.retryFailed()
                invalidate()
            }
            getNew -> act.saveNew()
            selectB -> {
                selecting = true
                relayout()
            }
            saveB -> {
                act.saveShots(sel.sorted().map { shots[it] })
                endSelect()
            }
            allB -> {
                if (sel.size == shots.size) sel.clear() else for (i in shots.indices) sel.add(i)
            }
            cancelB -> endSelect()
            stopB -> act.stopSave()
        }
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            pressedBtn = btnAt(e.x, e.y)
            if (pressedBtn != null) {
                invalidate()
                return true
            }
        }
        pressedBtn?.let { b ->
            when (e.actionMasked) {
                MotionEvent.ACTION_UP -> {
                    pressedBtn = null
                    if (b.hit(e.x, e.y, 8 * Ui.u)) press(b)
                    invalidate()
                }
                MotionEvent.ACTION_CANCEL -> {
                    pressedBtn = null
                    invalidate()
                }
            }
            return true
        }
        if (e.y < headH && e.actionMasked == MotionEvent.ACTION_DOWN) return true
        return gestures.onTouchEvent(e)
    }
}
