package app.omaccess

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import java.io.File
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.omaccess.core.Camera
import app.omaccess.core.Entry
import app.omaccess.core.Shot

/**
 * the one activity. a plain platform Activity (no support libraries) holding the top bar and home, with at most one
 * window over home at a time, as on the owner's website: the gallery (which shows a photo in place of its grid), a
 * random photo, settings, or connect. each window's contents are made the first time they are needed and kept, so
 * opening one again makes nothing again. it doesn't restart on rotation or a resize (the views just lay out again).
 *
 * on a phone the screen stays upright (portrait) and things turn to face the person when the phone is held sideways
 * ([Tilt]): home's column stays where it is while its buttons turn in place, and the gallery, a photo and live view
 * lay out sideways in their windows (live view filling the screen). settings and connect stay upright (the keyboard
 * and the camera's preview don't turn). a tablet turns the usual way.
 *
 * whenever the app comes to the front without a camera it looks for one quietly (the phone may have joined the
 * camera's Wi-Fi in Android's settings); otherwise the connect window does it.
 */
class MainActivity : Activity() {
    lateinit var prefs: Prefs
        private set
    lateinit var link: Link
        private set
    lateinit var thumbs: Thumbs
        private set
    lateinit var saver: Saver
        private set

    lateinit var bar: TopBar
        private set
    private lateinit var body: FrameLayout
    private lateinit var theme: ThemeToggle
    private lateinit var root: LinearLayout
    lateinit var home: HomeView
        private set

    /** the open window, and what it is (one of the constants below) */
    var win: Win? = null
        private set
    var kind = NONE
        private set

    /** what the connect window turns into once the camera is reached */
    private var then = NONE

    var gallery: GalleryView? = null
        private set
    var viewer: ViewerView? = null
        private set
    var settings: SettingsView? = null
        private set
    private var connect: ConnectView? = null
    private var search: SearchView? = null
    var live: LivePane? = null
        private set

    /** a search for the saved camera is on (the search window is showing its bar) */
    private var searching = false

    /** the app is in front (not behind Android's own "connect" prompt, say): the search's time only counts then */
    var front = false
        private set

    /** whether things turn with the phone (a phone, not split screen); see [Tilt] */
    private var turns = false
    private lateinit var tilt: Tilt

    /** how far home's buttons are turned now, in degrees, on their way to [Tilt.angle] */
    var turnNow = 0f
        private set
    private var turnAnim: ValueAnimator? = null

    /** the card's shots from the last listing (null until the camera has been read) */
    private var shots: List<Shot>? = null
    private var listing = false
    private val listWaiting = ArrayList<(List<Shot>?, String?) -> Unit>()

    /** the save running now, if any */
    var saving: SaveRun? = null
        private set
    private var saveLine: String? = null

    @SuppressLint("SourceLockedOrientationActivity") // a phone's screen stays upright on purpose: see the class note
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Ui.init(this)
        prefs = Prefs(this)
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        Ui.theme(prefs.dark(night))
        Ui.accent(prefs.accentColour)
        link = Link(this, prefs)
        thumbs = Thumbs(this)
        saver = Saver(this)
        // a movie left from last time (the app closed while the camera was connected)
        clearMovies()

        bar = TopBar(this, { closeWin() }) { if (win == null) openAbout() else closeWin() }
        body = FrameLayout(this)
        root = Root().apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
            addView(bar, LinearLayout.LayoutParams(-1, -2))
            addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        // the app draws edge to edge on every version (Android 15 insists, older ones are asked to), and keeps its
        // content clear of the status bar, the navigation bar, a camera cutout and the keyboard itself
        root.setOnApplyWindowInsetsListener { v, ins ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                val n = ins.getInsets(WindowInsets.Type.navigationBars())
                (v as Root).nav.set(n.left, n.top, n.right, n.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(ins.systemWindowInsetLeft, ins.systemWindowInsetTop, ins.systemWindowInsetRight, ins.systemWindowInsetBottom)
                @Suppress("DEPRECATION")
                (v as Root).nav.set(0, 0, 0, ins.stableInsetBottom)
            }
            v.invalidate()
            ins
        }
        edgeToEdge()
        setContentView(root)
        lightBars()

        home = HomeView(this, this)
        body.addView(home, FrameLayout.LayoutParams(-1, -1))
        theme = ThemeToggle(this, { setDark(!Ui.dark) }) { bar.menuMid = it }
        body.addView(theme, FrameLayout.LayoutParams(-1, -1))
        link.onChange = { linkChanged() }
        linkChanged()

        tilt = Tilt(this) { turnTo(it) }
        if (resources.configuration.smallestScreenWidthDp < 600) {
            // a phone: the screen stays upright and things turn on it instead (a tablet turns the usual way)
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            turns = !isInMultiWindowMode
        }
    }

    /** the root: the bars' background, the navigation bar's strip black whatever the theme */
    private inner class Root : LinearLayout(this@MainActivity) {
        val nav = Rect()
        private val black = Paint().apply { color = Color.BLACK }

        init {
            setWillNotDraw(false)
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (nav.bottom > 0) c.drawRect(0f, h - nav.bottom, w, h, black)
            if (nav.left > 0) c.drawRect(0f, 0f, nav.left.toFloat(), h, black)
            if (nav.right > 0) c.drawRect(w - nav.right, 0f, w, h, black)
        }
    }

    /** the phone is held another way up: home's buttons turn (300 ms), and the open window lays out that way */
    private fun turnTo(a: Int) {
        val to = if (turns) (forced ?: a).toFloat() else 0f
        win?.turn(to.toInt())
        turnAnim?.cancel()
        if (to == turnNow) return
        turnAnim = ValueAnimator.ofFloat(turnNow, to).apply {
            duration = 300
            interpolator = Ui.ease
            addUpdateListener {
                turnNow = it.animatedValue as Float
                home.turn = turnNow
                theme.turn = turnNow
            }
            start()
        }
    }

    /** how far things turn now (0 upright, -90 or 90 sideways) */
    val turnAngle get() = if (turns) forced ?: tilt.angle else 0

    /** live view's [ rotate ]: the way it lies, whichever way the phone is held, until live view closes (null: the phone's) */
    private var forced: Int? = null
    private var forcedScreen = false
    private val phone get() = resources.configuration.smallestScreenWidthDp < 600

    /** whether [ rotate ] can do anything (not on a phone in split screen) */
    val canForceTurn get() = turns || !phone

    /** [ rotate ]: sideways (as phones usually lie, their top to the left) or back upright */
    fun forceTurn() {
        if (!turns) {
            if (phone) return
            // a tablet: the screen itself turns
            val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            requestedOrientation = if (land) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            forcedScreen = true
            return
        }
        val to = if (turnAngle == 0) 90 else 0
        Logbook.add("live view: turned ${if (to == 0) "upright" else "sideways"} by [ rotate ]")
        forced = to
        turnTo(to)
    }

    /** back to following the phone */
    private fun unforce() {
        if (forced != null) {
            forced = null
            turnTo(tilt.angle)
        }
        if (forcedScreen) {
            forcedScreen = false
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    /** for the tests: as if the phone had been turned that way */
    fun tiltTo(a: Int) {
        turns = true
        tilt.set(a)
    }

    override fun onMultiWindowModeChanged(multi: Boolean, c: Configuration) {
        super.onMultiWindowModeChanged(multi, c)
        if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) return
        turns = !multi
        if (multi) tilt.off() else tilt.on()
        turnTo(tilt.angle)
    }

    override fun onResume() {
        super.onResume()
        front = true
        if (turns) tilt.on()
        if (link.camera == null && link.busy == null) link.probe()
        if (kind == CONNECT) connect?.resume()
        if (kind == LIVE) live?.resume()
    }

    override fun onPause() {
        front = false
        tilt.off()
        connect?.pause()
        live?.pause()
        super.onPause()
    }

    @Suppress("DEPRECATION")
    private fun edgeToEdge() {
        val w = window
        w.statusBarColor = Color.TRANSPARENT
        // black, in light and dark; the root draws black under it too, for phones that show what's behind it
        w.navigationBarColor = Color.BLACK
        w.isNavigationBarContrastEnforced = false
        w.isStatusBarContrastEnforced = false
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false)
        } else {
            w.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }
    }

    /** the status bar's icons: dark on the light app, light on the dark one. the navigation bar's: always light (on black) */
    private fun lightBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            val s = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            val n = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (Ui.dark) 0 else s, s or n)
        } else {
            @Suppress("DEPRECATION")
            val d = window.decorView
            @Suppress("DEPRECATION")
            val s = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            @Suppress("DEPRECATION")
            val n = View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            @Suppress("DEPRECATION")
            d.systemUiVisibility = (if (Ui.dark) d.systemUiVisibility and s.inv() else d.systemUiVisibility or s) and n.inv()
        }
    }

    /** the corner's [◐]: everything takes the other palette at once, and it is kept for next time */
    fun setDark(dark: Boolean) {
        // the colours shift from one look to the other over 300 ms, every view redrawn as they go
        val from = Ui.darkness
        themeAnim?.cancel()
        Ui.theme(dark)
        prefs.setDark(dark)
        root.setBackgroundColor(Ui.BG)
        lightBars()
        settings?.retheme()
        connect?.retheme()
        redraw(root)
        for (v in listOf(gallery, viewer, video, settings, connect, search, live, about)) v?.let { redraw(it) }
        val to = Ui.darkness
        if (!ValueAnimator.areAnimatorsEnabled() || from == to) return
        Ui.mix(from)
        themeAnim = ValueAnimator.ofFloat(from, to).apply {
            duration = 300
            addUpdateListener {
                Ui.mix(it.animatedValue as Float)
                root.setBackgroundColor(Ui.BG)
                settings?.retheme()
                connect?.retheme()
                redraw(root)
                for (v in listOf(gallery, viewer, video, settings, connect, search, live, about)) v?.let { redraw(it) }
            }
            start()
        }
    }

    private var themeAnim: ValueAnimator? = null

    /** settings' highlight colour: everything takes it at once; [keep] saves it for next time */
    fun setAccent(c: Int) {
        Ui.accent(c)
        settings?.retheme()
        connect?.retheme()
        redraw(root)
        for (v in listOf(gallery, viewer, video, settings, connect, search, live, about)) v?.let { redraw(it) }
    }

    private fun redraw(v: View) {
        v.invalidate()
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) redraw(v.getChildAt(i))
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        Ui.metrics(resources)
        bar.requestLayout()
        home.requestLayout()
        win?.requestLayout()
    }

    fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(body.windowToken, 0)
    }

    // ---- the camera ----
    private fun linkChanged() {
        val cam = link.camera
        home.online = cam != null
        if (cam == null) {
            shots = null
            clearMovies()
            saving?.let {
                it.stop = true
                if (it.why == null) it.why = "the camera's Wi-Fi went away"
            }
        }
        status()
        connect?.refresh()
        settings?.reload()
        if (cam == null) {
            if (kind == GALLERY) gallery?.setStatus(link.busy ?: link.lastError ?: "not connected", link.busy == null)
            if (kind == LIVE) live?.lost()
            return
        }
        when (kind) {
            SEARCH -> searchFound()
            CONNECT -> into(false)
            GALLERY -> if (win?.content === gallery) loadGallery()
        }
    }

    /** home's foot line: a save's progress, or how the camera stands */
    private fun status() {
        val cam = link.camera
        val err = link.lastError?.takeIf { it != "not connected" }
        home.status = saveLine ?: link.busy ?: when {
            cam != null -> "${cam.model ?: "camera"} · connected"
            err != null -> err
            else -> "not connected · tap the boxes to connect"
        }
    }

    /** a swipe down home's column: the speed-up, or with no camera, another look for it */
    fun onColumnSwipe() {
        // only the speed-up: looking for the camera is for a tap on the boxes
        home.boost()
    }

    fun askCamera() = requestPermissions(arrayOf(android.Manifest.permission.CAMERA), REQ_CAMERA)

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == REQ_CAMERA) connect?.permission(results.firstOrNull() == PackageManager.PERMISSION_GRANTED)
    }

    // ---- windows ----
    private fun ownBox(k: Int): (RectF) -> Boolean = { r -> home.boxRect(home.ownedBox(k), r) }

    private fun open(k: Int, title: String, content: View, box: (RectF) -> Boolean, option: Int, compact: Boolean = false) {
        if (win != null) return
        val w = Win(this, box)
        w.compact = compact
        if (k == ABOUT) w.compactHalf = 19f
        w.title = title
        // the gallery, a photo and live view turn with the phone; live view fills the screen when sideways
        w.turnable = k == GALLERY || k == PHOTO || k == LIVE
        w.full = k == LIVE
        w.turn(turnAngle)
        w.onFull = { theme.visibility = if (it) View.INVISIBLE else View.VISIBLE }
        w.onCloseTap = { back() }
        w.onClosed = {
            body.removeView(w)
            theme.visibility = View.VISIBLE
            if (win === w || win == null) unforce()
            if (win === w) {
                win = null
                kind = NONE
                searching = false
                home.paused = false
                home.selected = -1
            }
        }
        w.setContent(content)
        // under the [◐], which stays in the corner over any window
        body.addView(w, body.indexOfChild(theme), FrameLayout.LayoutParams(-1, -1))
        win = w
        kind = k
        home.paused = true
        home.selected = option
        w.open()
    }

    fun closeWin() {
        val w = win ?: return
        if (w.closing) return
        hideKeyboard()
        if (kind == LIVE) unforce()
        w.close()
        home.selected = -1
    }

    fun onHomeOption(k: Int) {
        if (win != null) return
        when (k) {
            0 -> if (link.camera != null) openGallery() else openConnect(GALLERY, ownBox(0), 0)
            1 -> when {
                saving != null -> home.note(1, "after the save")
                link.camera != null -> open(LIVE, "live view", liveView(), ownBox(1), 1)
                else -> openConnect(LIVE, ownBox(1), 1)
            }
            2 -> open(SETTINGS, "settings", settings ?: SettingsView(this, this).also { settings = it }, ownBox(2), 2)
        }
    }

    /** a tap on one of home's boxes: a random JPEG from the card, out of that box (or, with no camera, connect) */
    fun onBox(i: Int) {
        if (win != null) return
        val box: (RectF) -> Boolean = { r -> home.boxRect(i, r) }
        if (link.camera == null) {
            openConnect(NONE, box, -1)
            return
        }
        val v = viewer ?: ViewerView(this, this).also { viewer = it }
        v.show(emptyList(), 0)
        v.message = "reading the card…"
        open(PHOTO, "photo", v, box, -1)
        listShots { list, err ->
            if (kind != PHOTO || win?.content !== v) return@listShots
            if (list == null) {
                v.message = err
                return@listShots
            }
            val jpegs = list.indices.filter { list[it].jpeg != null }
            if (jpegs.isNotEmpty()) v.show(list, jpegs.random())
            else v.message = if (link.camera?.oneTime == true) "One-Time mode: no photos marked for sharing" else "no JPEGs on the card"
        }
    }

    /**
     * no camera: with a camera's Wi-Fi saved, a search for it first (a low window with a progress bar); with none, or
     * if the search fails, the connect window and its QR code scan
     */
    private fun openConnect(after: Int, box: (RectF) -> Boolean, option: Int) {
        then = after
        if (prefs.ssid.isNotEmpty()) openSearch(box, option)
        else open(CONNECT, "connect", connect ?: ConnectView(this, this).also { connect = it }, box, option)
    }

    private fun openSearch(box: (RectF) -> Boolean, option: Int) {
        val s = search ?: SearchView(this, this) { searchTimedOut() }.also { search = it }
        s.ssid = prefs.ssid
        s.limit = searchMs
        open(SEARCH, "connect", s, box, option, compact = true)
        searching = true
        s.start()
        Logbook.add("searching for ${prefs.ssid}")
        // the Wi-Fi the phone is on first (quick, no prompt), then Android joins the saved one
        link.probe { cam ->
            if (cam == null && searching) link.join(prefs.ssid, prefs.pass) { c -> if (c == null) searchFailed() }
        }
    }

    /** the camera answered while searching: the bar fills, then the window becomes what it was opened for */
    private fun searchFound() {
        searching = false
        search?.done()
        val w = win ?: return
        w.postDelayed({ if (win === w && kind == SEARCH) into(true) }, 350)
    }

    /**
     * the camera is reached with the connect window (or the search) open: it becomes the window it was opened for,
     * growing to full size if it was the search's low band, or closes if it was opened from a box
     */
    private fun into(grow: Boolean) {
        val w = win ?: return
        val v: View = when (then) {
            GALLERY -> gallery ?: GalleryView(this, this).also { gallery = it }
            LIVE -> if (saving == null) liveView() else return closeWin()
            else -> return closeWin()
        }
        kind = then
        w.title = if (then == LIVE) "live view" else "gallery"
        w.turnable = true
        w.full = then == LIVE
        if (grow) w.grow(v) else w.setContent(v)
        w.turn(turnAngle)
        if (then == GALLERY) loadGallery()
    }

    private fun liveView() = live ?: LivePane(this, this).also { live = it }

    /** the size live view asks for: 640 x 480 unless settings says high (the largest the camera offers) */
    fun liveSize(cam: Camera): String {
        val s = cam.liveSizes
        if (s.isEmpty()) return "0640x0480"
        return if (prefs.liveHigh) s.last() else s.firstOrNull { it == "0640x0480" } ?: s.firstOrNull { it >= "0640" } ?: s.last()
    }

    /** a picture was taken (or a movie made): the card's listing is out of date */
    fun shotTaken() {
        shots = null
        taken++
        takenAt = SystemClock.elapsedRealtime()
    }

    /** shots taken since the card was last read, the last one when, and the card's file count then (-1: not read) */
    private var taken = 0
    private var takenAt = 0L
    private var cardFiles = -1

    private fun searchTimedOut() {
        if (!searching) return
        Logbook.add("no camera after ${searchMs / 1000} s")
        searchFailed()
        link.cancel("not connected")
    }

    /** the search found nothing: the window grows into the connect window, saying so, and scans */
    private fun searchFailed() {
        if (!searching) return
        searching = false
        search?.stop()
        val w = win ?: return
        if (kind != SEARCH) return
        kind = CONNECT
        val v = connect ?: ConnectView(this, this).also { connect = it }
        v.failure = SEARCH_FAILED
        w.grow(v)
    }

    private fun openGallery() {
        open(GALLERY, "gallery", gallery ?: GalleryView(this, this).also { gallery = it }, ownBox(0), 0)
        loadGallery()
    }

    /** the connect window, once connected, becomes the gallery it was opened for */
    private fun loadGallery() {
        val g = gallery ?: return
        val have = shots
        if (have != null && g.shots === have) return
        g.setStatus("reading the card…")
        listShots { list, err ->
            if (list != null) {
                g.setShots(list)
                val cam = link.camera
                if (cam?.oneTime == true) {
                    g.setStatus("One-Time mode · ${list.size} shared")
                    g.notice = if (list.isEmpty()) ONE_TIME else null
                } else {
                    g.setStatus("${cam?.model ?: "camera"} · ${list.size} shots")
                    g.notice = null
                }
            } else g.setStatus(err ?: "no camera", true)
        }
    }

    /** the gallery's [ retry ] after a failed listing: read the card again (or look for the camera again) */
    fun relist() {
        shots = null
        if (link.camera == null) {
            if (link.busy == null) link.probe()
            gallery?.setStatus("looking for the camera…")
        } else loadGallery()
    }

    /** a tile in the gallery: the photo, in the gallery's window */
    fun openViewer(list: List<Shot>, i: Int) {
        val w = win ?: return
        val v = viewer ?: ViewerView(this, this).also { viewer = it }
        w.setContent(v)
        w.closeLabel = "back"
        v.show(list, i)
    }

    /** a movie in the viewer: played in the gallery's window, back returning to the viewer */
    fun openVideo(s: Shot) {
        val w = win ?: return
        val v = video ?: VideoPane(this, this).also { video = it }
        w.setContent(v)
        w.closeLabel = "back"
        v.show(s)
    }

    var video: VideoPane? = null
        private set
    private var about: AboutView? = null

    /** the about window, growing out of [☰]: a low band like the search's, a little taller */
    private fun openAbout() {
        val v = about ?: AboutView(this, this).also { about = it }
        val box: (RectF) -> Boolean = { r ->
            r.set(bar.menuRect)
            r.offset(0f, -bar.height.toFloat())
            !r.isEmpty
        }
        open(ABOUT, "about", v, box, -1, compact = true)
    }

    /** a web page, in the phone's browser */
    fun openLink(url: String) {
        try {
            startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        } catch (e: android.content.ActivityNotFoundException) {
            Logbook.add("no browser for $url")
        }
    }

    /** reasons to keep the screen on: a save, live view, a movie or photo coming, the card being read */
    private val awakeFor = HashSet<String>()

    /** keeps the screen on while anything loads (an idle screen going off froze a movie's download) */
    fun keepOn(why: String, on: Boolean) {
        if (if (on) !awakeFor.add(why) else !awakeFor.remove(why)) return
        if (awakeFor.isEmpty()) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** movies watched from the camera live in the cache only while it is connected */
    private fun clearMovies() {
        File(cacheDir, "video").listFiles()?.forEach { it.delete() }
    }

    /** back (the system's, or the window's corner button): one step at a time, then the window closes */
    fun back(): Boolean {
        val w = win ?: return false
        if (w.closing) return true
        when {
            kind == GALLERY && w.content === video -> {
                video?.stop()
                viewer?.let { w.setContent(it) }
            }
            kind == GALLERY && w.content === viewer -> {
                gallery?.let { w.setContent(it) }
                w.closeLabel = "close"
            }
            kind == GALLERY && gallery?.back() == true -> {}
            kind == LIVE && live?.back() == true -> {}
            else -> closeWin()
        }
        return true
    }

    @Deprecated("still the way back works on every version this app supports")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!back()) super.onBackPressed()
    }

    /** lists the card if the camera is there (once: the listing is kept). [done] runs on the main thread */
    private fun listShots(done: (List<Shot>?, String?) -> Unit) {
        val cam = link.camera ?: return done(null, link.lastError ?: "not connected")
        shots?.let { return done(it, null) }
        listWaiting += done
        if (listing) return
        listing = true
        keepOn("card", true)
        val tk = taken
        val want = if (tk > 0 && cardFiles >= 0) cardFiles + tk else -1
        val since = SystemClock.elapsedRealtime() - takenAt
        Jobs.cam.now {
            val r = runCatching {
                // back in playback mode first, if live view had left the camera in shooting mode
                runCatching { cam.play() }
                var all: List<Entry>
                if (tk > 0) {
                    // shots taken since the last listing: give the camera a moment to write them, then have it read
                    // its card afresh (it keeps the list from when playback began), and again while any are missing
                    var tries = 0
                    var wait = (SHOT_SETTLE_MS - since).coerceAtLeast(0)
                    cam.fileNumber()?.let { Logbook.add("after shooting: the camera's file number: $it") }
                    while (true) {
                        if (wait > 0) Thread.sleep(wait)
                        runCatching { cam.replay() }.onFailure { Logbook.add("couldn't switch the camera's mode: ${Camera.why(it)}") }
                        all = cam.listAll()
                        val n = all.count { !it.isDir }
                        if (want < 0 || n >= want || ++tries >= 2) {
                            Logbook.add("after shooting: the card shows $n files" + if (want >= 0) ", expected at least $want" else "")
                            break
                        }
                        wait = 1000
                    }
                } else all = cam.listAll()
                // One-Time mode hands over only the photos marked for sharing: list those, if the camera says which
                var shared: List<Entry>? = null
                if (cam.oneTime && cam.supports("get_rsvimglist")) {
                    shared = runCatching { cam.listReserved().filter { !it.isDir } }
                        .onFailure { Logbook.add("couldn't list the photos marked for sharing: ${Camera.why(it)}") }
                        .getOrNull()
                    if (shared != null) Logbook.add("One-Time mode: ${shared.size} of ${all.size} files marked for sharing")
                }
                Shot.group(shared ?: all) to all.count { !it.isDir }
            }
            Jobs.ui {
                listing = false
                keepOn("card", false)
                r.onSuccess { (list, n) ->
                    shots = list
                    cardFiles = n
                    taken = (taken - tk).coerceAtLeast(0)
                    thumbs.retryFailed()
                }
                val err = r.exceptionOrNull()?.let { "couldn't read the card (${Camera.why(it)})" }
                if (err != null) Logbook.add(err)
                val w = ArrayList(listWaiting)
                listWaiting.clear()
                for (f in w) f(shots, err)
            }
        }
    }

    // ---- saving ----
    class SaveRun(val files: List<Entry>) {
        @Volatile var stop = false
        @Volatile var done = 0
        @Volatile var failed = 0
        /** why the first file failed, shown with the count */
        @Volatile var why: String? = null
        @Volatile var bytes = 0L
        @Volatile var cur = 0L
        val total = files.sumOf { it.size }.coerceAtLeast(1)
        val t0 = SystemClock.elapsedRealtime()
        var lastPost = 0L
    }

    fun saveShots(list: List<Shot>) = save(list.flatMap { prefs.pick(it) }.filter { !saver.has(it) })

    fun saveNew() {
        val list = gallery?.shots ?: shots ?: return
        val files = list.flatMap { prefs.pick(it) }.filter { !saver.has(it) }
        if (files.isEmpty()) gallery?.setStatus("nothing new to save") else save(files)
    }

    fun stopSave() {
        saving?.stop = true
    }

    private fun save(files: List<Entry>) {
        if (saving != null || files.isEmpty()) return
        val cam = link.camera ?: run {
            gallery?.setStatus("the camera isn't connected", true)
            return
        }
        askForNotifications()
        val run = SaveRun(files)
        saving = run
        KeepAlive.start(this)
        keepOn("save", true)
        progress(run)
        // one buffer for the whole run: 256 KB keeps the phone's storage writes large and few
        val buf = ByteArray(256 * 1024)
        val last = files.lastIndex
        for ((n, e) in files.withIndex()) Jobs.cam.later {
            if (!run.stop) {
                try {
                    saver.save(cam, e, buf, { run.stop }) { got, _ ->
                        run.cur = got
                        val now = SystemClock.elapsedRealtime()
                        if (now - run.lastPost > 250) {
                            run.lastPost = now
                            Jobs.ui { progress(run) }
                        }
                    }
                    run.done++
                    run.bytes += e.size
                } catch (t: Throwable) {
                    if (!run.stop) {
                        run.failed++
                        val why = t.message ?: t.javaClass.simpleName
                        if (run.why == null) run.why = why
                        Logbook.add("saving ${e.name} failed: $why")
                    }
                }
                run.cur = 0
            }
            Jobs.ui {
                progress(run)
                if (n == last) finish(run)
            }
        }
    }

    /** once, at the first save on Android 13+: may the save show its progress in a notification? */
    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < 33 || KeepAlive.allowed(this) || prefs.askedNotes) return
        prefs.askedNotes = true
        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTES)
    }

    private fun progress(run: SaveRun) {
        if (saving !== run) return
        val frac = (run.bytes + run.cur).toFloat() / run.total
        val secs = (SystemClock.elapsedRealtime() - run.t0) / 1000f
        val rate = if (secs > .5f) " · %.1f MB/s".format((run.bytes + run.cur) / 1e6f / secs) else ""
        val line = "saving ${minOf(run.done + run.failed + 1, run.files.size)} of ${run.files.size}$rate"
        bar.progress = frac
        gallery?.saveLine = line
        saveLine = line
        status()
        KeepAlive.update(this, line, frac)
        viewer?.invalidate()
    }

    private fun finish(run: SaveRun) {
        if (saving !== run) return
        saving = null
        saveLine = null
        bar.progress = -1f
        keepOn("save", false)
        KeepAlive.stop(this)
        gallery?.saveLine = null
        gallery?.refreshSaved()
        val what = when {
            run.stop && run.done < run.files.size -> "stopped · saved ${run.done} of ${run.files.size}" + (run.why?.let { ": $it" } ?: "")
            run.failed > 0 -> "saved ${run.done} · ${run.failed} failed: ${run.why}"
            else -> "saved ${run.done} to DCIM/OM-Access"
        }
        gallery?.setStatus(what, run.failed > 0)
        status()
        viewer?.invalidate()
    }

    override fun onDestroy() {
        saving?.stop = true
        KeepAlive.stop(this)
        link.close()
        super.onDestroy()
    }

    companion object {
        /** what the gallery says when a One-Time connection has nothing to hand over */
        const val ONE_TIME = "the camera is in One-Time Wi-Fi mode, which only hands over photos marked for sharing " +
            "(share order). to see every photo, set the camera to Private: MENU > setup (spanner) > Wi-Fi Settings > " +
            "Wi-Fi Connect Settings > Private, then scan its QR code again."
        const val NONE = 0
        const val GALLERY = 1
        const val SETTINGS = 2
        const val PHOTO = 3
        const val CONNECT = 4
        const val SEARCH = 5
        const val LIVE = 6
        const val ABOUT = 7

        /** how long a search for the saved camera may take (the tests shorten it) */
        @JvmStatic var searchMs = 10_000L

        const val SEARCH_FAILED = "Camera search failed. Its Wi-Fi may be off, or the saved name or password is " +
            "wrong (One-Time mode changes the password every time). Scan the QR code to connect."
        /** how long after a shot the camera gets before its card is read again */
        private const val SHOT_SETTLE_MS = 1500L
        private const val REQ_NOTES = 1
        private const val REQ_CAMERA = 2
    }
}
