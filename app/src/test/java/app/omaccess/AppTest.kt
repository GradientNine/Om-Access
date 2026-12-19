package app.omaccess

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * the whole app, run on the computer by Robolectric against the fake camera (sim/fake_camera.py): finding the camera,
 * home waking, the gallery window, thumbnails, a photo, saving, a random photo from a box, settings; and starting with
 * no camera, then connecting. every screen is drawn for real and saved as a picture in app/build/shots/ to look at.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [29, 30, 33, 35], qualifiers = "w411dp-h914dp-xxhdpi")
class AppTest {
    companion object {
        private const val PORT = 8011
        private val shots = File("build/shots").apply { mkdirs() }

        /**
         * one fake camera for the whole run. this class runs once per Android version, each in its own sandbox, so a
         * camera already answering is the one an earlier run started; it stops when the test process ends.
         */
        @BeforeClass
        @JvmStatic
        fun startCamera() {
            if (!up()) {
                val p = ProcessBuilder("python3", File("../sim/fake_camera.py").path, "--port", "$PORT", "--slow", "2")
                    .redirectErrorStream(true).redirectOutput(File("build/fake_camera.log")).start()
                Runtime.getRuntime().addShutdownHook(Thread { p.destroy() })
                val until = System.currentTimeMillis() + 60_000
                while (!up()) {
                    if (!p.isAlive || System.currentTimeMillis() > until) {
                        error("the fake camera didn't start (see app/build/fake_camera.log)")
                    }
                    Thread.sleep(200)
                }
            }
            sim("resize=1")
        }

        private fun up() = runCatching {
            (URL("http://127.0.0.1:$PORT/get_caminfo.cgi").openConnection() as HttpURLConnection).run {
                setRequestProperty("User-Agent", "OI.Share v2")
                responseCode == 200
            }
        }.getOrDefault(false)

        /** the fake camera's test switch (see sim.cgi in sim/fake_camera.py) */
        private fun sim(query: String) {
            (URL("http://127.0.0.1:$PORT/sim.cgi?$query").openConnection() as HttpURLConnection).run {
                setRequestProperty("User-Agent", "OI.Share v2")
                check(responseCode == 200)
                disconnect()
            }
        }
    }

    /** the window a test is driving: Robolectric draws nothing by itself, so the waits below draw it like a screen refresh */
    private var window: View? = null
    private var frameBuf: Bitmap? = null

    private fun frame() {
        val v = window ?: return
        if (v.width == 0 || v.height == 0) return
        val b = frameBuf?.takeIf { it.width == v.width && it.height == v.height }
            ?: Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888).also { frameBuf = it }
        v.draw(Canvas(b))
    }

    /** runs the main thread's queue until [cond] holds (the camera and disk threads post their results there) */
    private fun waitFor(ms: Long = 15_000, cond: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + ms
        val main = shadowOf(Looper.getMainLooper())
        while (true) {
            main.idle()
            frame()
            if (cond()) return
            if (SystemClock.uptimeMillis() > until) error("timed out waiting")
            Thread.sleep(40)
            main.idleFor(java.time.Duration.ofMillis(40))
        }
    }

    private fun pump(ms: Long) {
        val until = System.currentTimeMillis() + ms
        val main = shadowOf(Looper.getMainLooper())
        while (System.currentTimeMillis() < until) {
            main.idleFor(java.time.Duration.ofMillis(50))
            frame()
            Thread.sleep(50)
        }
    }

    private fun shot(v: View, name: String) {
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        File(shots, "$name-${Build.VERSION.SDK_INT}.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun tap(v: View, x: Float, y: Float) {
        val t = SystemClock.uptimeMillis()
        // the point in the window, through each view's own turn (a window's contents lie sideways by rotation)
        val pt = floatArrayOf(x, y)
        var cur: View = v
        while (true) {
            cur.matrix.mapPoints(pt)
            pt[0] += cur.left.toFloat()
            pt[1] += cur.top.toFloat()
            val up = cur.parent as? View ?: break
            pt[0] -= up.scrollX
            pt[1] -= up.scrollY
            cur = up
        }
        val root = v.rootView
        root.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, pt[0], pt[1], 0))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(80))
        root.dispatchTouchEvent(MotionEvent.obtain(t, t + 80, MotionEvent.ACTION_UP, pt[0], pt[1], 0))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun waitClosed(a: MainActivity) = waitFor { a.win == null }

    /** the fake card's two shots taken with the camera upright have thumbnails taller than wide */
    private fun assertUpright(a: MainActivity, g: GalleryView) {
        val tall = g.shots.filter { it.face.name == "PC110038.JPG" || it.face.name == "PC110035.JPG" }
        assertEquals(2, tall.size)
        waitFor { tall.all { a.thumbs[it.face] != null } }
        for (s in tall) a.thumbs[s.face]!!.let { assertTrue("${s.face.name} ${it.width}x${it.height}", it.height > it.width) }
        val wide = g.shots.first { it.face.name == "PC110040.JPG" }
        a.thumbs[wide.face]!!.let { assertTrue(it.width > it.height) }
    }

    @Test
    fun walkThrough() {
        Link.direct = "127.0.0.1:$PORT"
        Robolectric.buildContentProvider(FakeMedia::class.java).create(MediaStore.AUTHORITY)
        FakeMedia.rows.clear()
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        window = a.window.decorView
        val decor = a.window.decorView
        val home = a.home
        // the app looks for the camera as it comes to the front; once found, the column wakes and speeds down
        waitFor { a.link.camera != null }
        assertTrue(home.online)
        pump(1800)
        shot(decor, "1-home")

        // [☰]: the about window grows out of it; a tap on the bar closes it again
        tap(a.bar, a.bar.menuRect.centerX(), a.bar.height / 2f)
        assertEquals(MainActivity.ABOUT, a.kind)
        pump(900)
        shot(decor, "1a-about")
        tap(a.bar, a.bar.menuRect.centerX(), a.bar.height / 2f)
        waitClosed(a)

        // a real tap where [ gallery ] is drawn: its window grows out of gallery's orange box
        tap(home, home.width * .61f, home.height * .24f)
        assertEquals(MainActivity.GALLERY, a.kind)
        waitFor { a.gallery?.shots?.isNotEmpty() == true }
        val g = a.gallery!!
        assertTrue(a.win?.content === g)
        assertEquals(41, g.shots.size)
        // the first screenful's thumbnails arrive
        waitFor { g.shots.take(9).all { a.thumbs[it.face] != null } }
        // the two shots taken with the camera upright stand upright (turned as their EXIF says)
        assertUpright(a, g)
        pump(900)
        shot(decor, "2-gallery")

        // a tile: the photo in the same window, and the camera's scaled copy replacing the thumbnail
        tap(g, g.width / 6f, g.height * .3f)
        waitFor { a.viewer?.picture != null }
        assertTrue(a.win?.content is ViewerView)
        // the camera's scaled copy, asked for at the camera's biggest size for this tall screen (the fake camera's
        // photos are only 1600 wide, so that is what comes back; a real camera's give the full 2048)
        assertTrue(File("build/fake_camera.log").readLines().last { "get_resizeimg" in it }.contains("&size=2048 "))
        pump(600)
        shot(decor, "3-viewer")
        // one taken upright: the camera's copy is on its side, turned as it is drawn
        a.viewer!!.show(g.shots, g.shots.indexOfFirst { it.face.name == "PC110038.JPG" })
        waitFor { a.viewer?.picture != null }
        assertEquals(6, a.viewer!!.pictureTurn)
        assertTrue(Logbook.text().contains("scaled copies carry no EXIF orientation"))
        pump(600)
        shot(decor, "3-viewer-upright")

        // back: the grid again; then choose three and save them
        @Suppress("DEPRECATION") a.onBackPressed()
        assertTrue(a.win?.content === g)
        val chosen = g.shots.take(3)
        a.saveShots(chosen)
        waitFor(30_000) { a.saving == null }
        // each saved file is the camera's, byte for byte, finished (not pending), in DCIM/OM-Access
        val want = chosen.flatMap { a.prefs.pick(it) }
        assertEquals(want.size, FakeMedia.rows.size)
        for (e in want) {
            val r = FakeMedia.rows.values.single { it.values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME) == e.name }
            assertEquals("DCIM/OM-Access", r.values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
            assertEquals(0, r.values.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
            assertTrue(File("../sim/card" + e.path).readBytes().contentEquals(r.file.readBytes()))
        }
        assertTrue(want.all { a.saver.has(it) })
        pump(300)
        shot(decor, "4-saved")
        a.closeWin()
        waitClosed(a)

        // a tap on a box in the column: a random JPEG, in a window out of that box
        tap(home, (Ui.COL_X0 + Ui.COL_BOX / 2) * Ui.u, home.height * .5f)
        assertEquals(MainActivity.PHOTO, a.kind)
        waitFor { a.viewer?.picture != null }
        pump(900)
        shot(decor, "5-random")
        @Suppress("DEPRECATION") a.onBackPressed()
        waitClosed(a)

        // settings, and the log of every request
        a.onHomeOption(2)
        assertEquals(MainActivity.SETTINGS, a.kind)
        pump(1600)
        shot(decor, "6-settings")
        assertTrue(Logbook.text().contains("/get_thumbnail.cgi?DIR="))
        a.closeWin()
        waitClosed(a)
    }

    /** no camera at first: a grey, still column; a tap on it opens connect, which closes once the camera answers */
    @Test
    @Config(sdk = [29, 35])
    fun offlineThenConnect() {
        // nothing listens there: the quiet look for a camera finds none
        Link.direct = "127.0.0.1:1"
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        window = a.window.decorView
        val home = a.home
        waitFor { a.link.busy == null }
        assertTrue(a.link.camera == null && !home.online)
        pump(300)
        shot(a.window.decorView, "0-offline")
        // a swipe down the column speeds it up, camera or not
        a.onColumnSwipe()
        assertTrue(home.boosting)
        // only the speed-up: no look for the camera
        assertTrue(a.link.busy == null)

        tap(home, (Ui.COL_X0 + Ui.COL_BOX / 2) * Ui.u, home.height * .5f)
        assertEquals(MainActivity.CONNECT, a.kind)
        pump(1400)
        shot(a.window.decorView, "0-connect")

        // the camera turns up: joining reaches it, home wakes and the connect window closes
        Link.direct = "127.0.0.1:$PORT"
        a.link.join("E-M1-TEST", "12345678")
        waitFor { a.link.camera != null }
        waitClosed(a)
        assertTrue(home.online)
    }

    /**
     * a camera's Wi-Fi already saved: a tap on the column searches for it in a low window with a progress bar. a slow
     * camera turns up and the window becomes the gallery; one that never does (the search shortened to 1.5 s) gives
     * way to the connect window, which says the search failed; a join that fails outright does too.
     */
    @Test
    @Config(sdk = [29, 35])
    fun searchForTheSavedCamera() {
        Link.direct = "127.0.0.1:1"
        var a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        window = a.window.decorView
        a.prefs.ssid = "E-M1-TEST"
        a.prefs.pass = "12345678"
        waitFor { a.link.busy == null }
        assertTrue(a.link.camera == null && !a.home.online)
        pump(600)
        shot(a.window.decorView, "14-offline-sparse")
        try {
            // found after 1.8 s: the bar is part filled meanwhile, then the window grows into the gallery
            sim("hang=1800")
            Link.direct = "127.0.0.1:$PORT"
            a.onHomeOption(0)
            assertEquals(MainActivity.SEARCH, a.kind)
            pump(1200)
            shot(a.window.decorView, "15-searching")
            waitFor { a.link.camera != null }
            waitFor { a.kind == MainActivity.GALLERY && a.gallery?.shots?.isNotEmpty() == true }
            pump(900)
            sim("hang=0")
            a.closeWin()
            waitClosed(a)
            assertTrue(a.home.online)

            // never found in time: the connect window, saying why
            MainActivity.searchMs = 1500
            sim("hang=4000")
            Link.direct = "127.0.0.1:1"
            a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
            window = a.window.decorView
            waitFor { a.link.busy == null }
            Link.direct = "127.0.0.1:$PORT"
            a.onHomeOption(0)
            assertEquals(MainActivity.SEARCH, a.kind)
            waitFor { a.kind == MainActivity.CONNECT }
            pump(1400)
            shot(a.window.decorView, "16-search-failed")
            assertTrue(a.link.camera == null)
            a.closeWin()
            waitClosed(a)

            // a join that fails at once: the same
            sim("hang=0")
            Link.direct = "127.0.0.1:1"
            a.onBox(0)
            waitFor { a.kind == MainActivity.CONNECT }
        } finally {
            MainActivity.searchMs = 10_000
            sim("hang=0")
        }
    }

    /**
     * live view: the fake camera's frames come over UDP and are drawn; a tap on the picture focuses there; the mode
     * goes to A and the aperture to F8; the shutter takes a picture onto the card; closing puts the camera back in
     * playback mode, and the gallery lists the new picture
     */
    @Test
    @Config(sdk = [29, 35])
    fun liveView() {
        sim("reset=1")
        Link.direct = "127.0.0.1:$PORT"
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        window = a.window.decorView
        waitFor { a.link.camera != null }
        a.onHomeOption(1)
        assertEquals(MainActivity.LIVE, a.kind)
        val lv = a.live!!
        waitFor { lv.decoded > 5 }
        waitFor { lv.settings()["takemode"] == "P" }
        assertTrue(Logbook.text().contains("mode=rec&lvqty=0640x0480"))
        pump(700)
        shot(a.window.decorView, "19-live")

        val pic = lv.pictureAt()
        tap(lv, pic[0] * .6f, pic[1] * .8f)
        waitFor { Logbook.text().contains("com=takeready&point=") }

        assertTrue(!lv.canSet("focalvalue"))
        lv.pick("takemode", "A")
        // the camera's own answer: in A mode the aperture can be set
        waitFor { lv.canSet("focalvalue") }
        lv.pick("focalvalue", "8.0")
        waitFor { lv.settings()["focalvalue"] == "8.0" }
        pump(400)
        shot(a.window.decorView, "20-live-aperture")

        val sh = lv.shutterAt()
        tap(lv, sh[0], sh[1])
        waitFor { Logbook.text().contains("com=starttake : 200") }
        pump(300)

        assertTrue(Logbook.text().contains("photo: the camera answered: <?xml"))
        // [ video ], in A mode: the E-M1's record command records nothing in a photo mode, so the camera goes into
        // movie mode for the recording, then back to A
        assertTrue(Logbook.text().contains("records in movie mode (switched to for the recording) with exec_takemotion startmovietake / stopmovietake"))
        val vid = lv.filmAt(true)!!
        tap(lv, vid[0], vid[1])
        val sh2 = lv.shutterAt()
        tap(lv, sh2[0], sh2[1])
        waitFor { lv.isRecording }
        assertEquals("movie", lv.settings()["takemode"])
        pump(1300)
        // the movie's black bands are cut off: the picture is 16:9
        val pr = lv.pictureRect()
        assertEquals(16f / 9f, pr.width() / pr.height(), .03f)
        shot(a.window.decorView, "22-live-recording")
        tap(lv, sh2[0], sh2[1])
        waitFor { !lv.isRecording && Logbook.text().contains("com=stopmovietake : 200") }
        assertTrue(Logbook.text().contains("movie: stopped after"))
        assertTrue(Logbook.text().contains("movie: the card's free space before:"))
        assertTrue(!Logbook.text().contains("movie: nothing saved"))
        waitFor { lv.settings()["takemode"] == "A" }
        // a record command that saves nothing: the card's free space stays as it was, the app says so, and the next
        // movie starts with the shutter press instead, which saves
        sim("movietake=0")
        tap(lv, sh2[0], sh2[1])
        waitFor { lv.isRecording }
        pump(500)
        tap(lv, sh2[0], sh2[1])
        waitFor { !lv.isRecording && Logbook.text().contains("movie: nothing saved; the next one starts with the shutter press") }
        assertTrue(!a.prefs.movieViaRecord)
        waitFor { lv.settings()["takemode"] == "A" }
        tap(lv, sh2[0], sh2[1])
        waitFor { lv.isRecording }
        assertTrue(Logbook.text().contains("movie: recording (shutter press)"))
        pump(500)
        tap(lv, sh2[0], sh2[1])
        waitFor { !lv.isRecording && Logbook.text().split("movie: the card's free space before:").size == 4 }
        assertEquals(1, Logbook.text().split("movie: nothing saved").size - 1)
        sim("movietake=1")
        waitFor { lv.settings()["takemode"] == "A" }
        val ph = lv.filmAt(false)!!
        tap(lv, ph[0], ph[1])
        pump(400)
        shot(a.window.decorView, "22a-live-stopped")

        a.closeWin()
        waitClosed(a)
        waitFor { Logbook.text().contains("com=stopliveview") }
        a.onHomeOption(0)
        waitFor { a.gallery?.shots?.isNotEmpty() == true }
        // the fake camera, like the E-M1 seems to, left out what was still being written as playback began
        assertTrue(Logbook.text().contains("after shooting: the card shows"))
        assertTrue(a.gallery!!.shots.any { it.face.name.startsWith("PC189") && it.face.name.endsWith(".JPG") })
        assertTrue(a.gallery!!.shots.any { it.face.name.startsWith("PC189") && it.face.name.endsWith(".MOV") })
        // the movie: the viewer shows a play mark; a tap fetches it into the cache to play
        val shots = a.gallery!!.shots
        val mi = shots.indexOfFirst { it.video != null }
        a.openViewer(shots, mi)
        // (the fake camera's movies are random bytes: no thumbnail)
        pump(600)
        shot(a.window.decorView, "22b-viewer-movie")
        a.openVideo(shots[mi])
        waitFor { a.video!!.cached }
        // the screen was kept on only while the movie came
        assertEquals(0, a.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pump(400)
        shot(a.window.decorView, "22c-movie")
        assertTrue(a.back())
        assertTrue(a.win!!.content === a.viewer)
        a.closeWin()
        waitClosed(a)
        // the camera gone: the movie leaves the cache
        assertTrue(java.io.File(a.cacheDir, "video").listFiles()!!.isNotEmpty())
        a.link.close()
        a.link.onChange()
        assertTrue(java.io.File(a.cacheDir, "video").listFiles().isNullOrEmpty())
    }

    /**
     * the phone held sideways: home's column stays put while its options turn; the gallery lays out sideways in its
     * window; live view fills the screen, its picture the whole height; turned upright again, it is a window again
     */
    @Test
    fun sideways() {
        sim("reset=1")
        Link.direct = "127.0.0.1:$PORT"
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        window = a.window.decorView
        waitFor { a.link.camera != null }
        pump(1200)
        a.tiltTo(-90)
        pump(900)
        assertEquals(-90f, a.home.turn, .01f)
        shot(a.window.decorView, "23-home-sideways")

        a.onHomeOption(0)
        waitFor { a.gallery?.shots?.isNotEmpty() == true }
        val g = a.gallery!!
        waitFor { g.shots.take(6).all { a.thumbs[it.face] != null } }
        pump(900)
        // laid out at the window's height by its width
        assertTrue(g.width > g.height)
        assertEquals(-90f, g.rotation, .01f)
        shot(a.window.decorView, "24-gallery-sideways")
        a.closeWin()
        waitClosed(a)

        a.onHomeOption(1)
        val lv = a.live!!
        waitFor { lv.decoded > 3 }
        pump(900)
        assertTrue(a.win!!.fullNow)
        // the picture fills the whole height, and the window the whole screen below the bar
        assertEquals(lv.height.toFloat(), lv.pictureRect().height(), 1f)
        shot(a.window.decorView, "25-live-sideways")

        a.tiltTo(0)
        pump(1200)
        assertTrue(!a.win!!.fullNow)
        assertTrue(lv.height > lv.width)
        shot(a.window.decorView, "26-live-upright-again")
        // [ rotate ]: sideways while the phone stays upright, and back
        val rot = lv.rotateAt()
        tap(lv, rot[0], rot[1])
        pump(1200)
        assertTrue(a.win!!.fullNow)
        assertEquals(90, a.turnAngle)
        shot(a.window.decorView, "26a-live-rotated")
        val rot2 = lv.rotateAt()
        tap(lv, rot2[0], rot2[1])
        pump(1200)
        assertTrue(!a.win!!.fullNow)
        assertEquals(0, a.turnAngle)
        a.tiltTo(90)
        pump(1200)
        shot(a.window.decorView, "27-live-sideways-right")
        a.closeWin()
        waitClosed(a)
        a.tiltTo(0)
    }

    /** settings' highlight: a preset, then a colour of one's own, used at once (the owned boxes, the buttons) */
    @Test
    @Config(sdk = [35])
    fun highlightColour() {
        Link.direct = "127.0.0.1:$PORT"
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        window = a.window.decorView
        waitFor { a.link.camera != null }
        a.onHomeOption(2)
        pump(1600)
        try {
            // [ custom ]: a small window with the two bars
            val pick = a.settings!!.customPick!!
            pick.open()
            pump(600)
            val cw = pick.window!!
            assertTrue(cw.width > 0 && cw.height > 0)
            shot(cw, "17a-custom-window")
            assertTrue(pick.on)
            a.prefs.accent = "blue"
            a.setAccent(a.prefs.accentColour)
            assertEquals(Ui.BLUE, Ui.ACC2)
            pump(300)
            shot(a.window.decorView, "17-settings-blue")
            a.prefs.accent = "custom"
            a.prefs.hue = 300f
            a.setAccent(a.prefs.accentColour)
            assertEquals(Ui.custom(300f, .5f), Ui.ACC2)
            a.closeWin()
            waitClosed(a)
            pump(900)
            shot(a.window.decorView, "18-home-custom")
        } finally {
            a.prefs.accent = "orange"
            a.setAccent(Ui.ORANGE)
        }
    }

    /** a camera without get_resizeimg: the viewer shows the original JPEG, decoded smaller if it is bigger than the screen */
    @Test
    @Config(sdk = [29, 35])
    fun viewerWithoutScaledCopies() {
        sim("resize=0")
        try {
            Link.direct = "127.0.0.1:$PORT"
            val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
            window = a.window.decorView
            waitFor { a.link.camera != null }
            a.onHomeOption(0)
            waitFor { a.gallery?.shots?.isNotEmpty() == true }
            val list = a.gallery!!.shots
            a.openViewer(list, list.indexOfFirst { it.jpeg != null })
            waitFor { a.viewer?.picture != null }
            // the card's JPEGs are 1600 x 1200, under the window's size: decoded whole
            assertEquals(1600, a.viewer!!.picture!!.width)
            // one taken upright: its orientation from the original file itself
            a.viewer!!.show(list, list.indexOfFirst { it.face.name == "PC110035.JPG" })
            waitFor { a.viewer?.picture != null }
            assertEquals(8, a.viewer!!.pictureTurn)
            pump(900)
            shot(a.window.decorView, "9-viewer-original")
        } finally {
            sim("resize=1")
        }
    }

    /**
     * a camera that answers 404 to every get_thumbnail.cgi, as the owner's E-M1 does: the thumbnails come from the
     * EXIF previews at the start of the photo files instead. drawn dark too.
     */
    @Test
    @Config(sdk = [29, 35])
    fun thumbnailsWhenTheCameraRefusesThem() {
        sim("thumbs=0")
        try {
            Link.direct = "127.0.0.1:$PORT"
            val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
            window = a.window.decorView
            waitFor { a.link.camera != null }
            a.setDark(true)
            pump(1800)
            shot(a.window.decorView, "10-dark-home")
            a.onHomeOption(0)
            waitFor { a.gallery?.shots?.isNotEmpty() == true }
            val g = a.gallery!!
            // the JPEGs' thumbnails all arrive (the lone RAW has no EXIF preview to read: it may stay empty)
            waitFor { g.shots.take(9).filter { it.jpeg != null }.all { a.thumbs[it.face] != null } }
            assertTrue(Logbook.text().contains("refuses thumbnails (404)"))
            assertUpright(a, g)
            val log = File("build/fake_camera.log").readLines()
            assertTrue(log.any { it.contains("GET /DCIM/100OLYMP/") && it.contains(".JPG") })
            pump(900)
            shot(a.window.decorView, "11-dark-gallery")
            a.setDark(false)
        } finally {
            sim("thumbs=1")
        }
    }

    /**
     * One-Time Wi-Fi mode, as the owner's E-M1 was in: the card is listed whole but only photos marked for sharing can
     * be fetched. the gallery shows just those; with none marked, it says how to switch the camera to Private.
     * also switches to dark with a tap on the corner's [◐].
     */
    @Test
    @Config(sdk = [29, 35])
    fun oneTimeMode() {
        sim("onetime=1&reserved=PC100002,PC100004")
        try {
            Link.direct = "127.0.0.1:$PORT"
            var a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
            window = a.window.decorView
            waitFor { a.link.camera?.oneTime == true }
            a.onHomeOption(0)
            waitFor { a.gallery?.shots?.isNotEmpty() == true }
            val g = a.gallery!!
            assertEquals(setOf("PC100002", "PC100004"), g.shots.map { it.face.name.substringBefore('.') }.toSet())
            waitFor { g.shots.all { a.thumbs[it.face] != null } }
            assertTrue(Logbook.text().contains("share-order list: VER_100"))
            assertTrue(Logbook.text().contains("2 of "))
            pump(900)
            shot(a.window.decorView, "12-one-time-gallery")

            sim("onetime=1")
            a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
            window = a.window.decorView
            waitFor { a.link.camera?.oneTime == true }
            // the [◐] sits in the foot strip's right end
            val content = a.findViewById<View>(android.R.id.content)
            val c = minOf(content.width, content.height) / 100f
            val wasDark = Ui.dark
            tap(content, content.width - 6 * c - 12 * Ui.u, content.height - 7 * c)
            assertEquals(!wasDark, Ui.dark)
            a.onHomeOption(0)
            waitFor { a.gallery?.notice != null }
            assertTrue(a.gallery!!.shots.isEmpty())
            pump(900)
            shot(a.window.decorView, "13-one-time-nothing-shared")
            a.setDark(wasDark)
        } finally {
            sim("onetime=0")
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w1280dp-h800dp-xhdpi")
    fun tabletLandscape() {
        Link.direct = "127.0.0.1:$PORT"
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        window = a.window.decorView
        waitFor { a.link.camera != null }
        pump(1800)
        shot(a.window.decorView, "7-tablet-home")
        a.onHomeOption(0)
        waitFor { a.gallery?.shots?.isNotEmpty() == true }
        val g = a.gallery!!
        waitFor { g.shots.take(20).all { a.thumbs[it.face] != null } }
        pump(900)
        shot(a.window.decorView, "8-tablet-gallery")
        a.closeWin()
        waitClosed(a)
        a.onHomeOption(1)
        waitFor { (a.live?.decoded ?: 0) > 3 }
        pump(900)
        shot(a.window.decorView, "21-tablet-live")
        a.closeWin()
        waitClosed(a)
    }
}
