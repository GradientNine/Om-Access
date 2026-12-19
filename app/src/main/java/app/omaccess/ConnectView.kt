package app.omaccess

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import android.util.TypedValue
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.min

/**
 * the connect window: point the phone at the QR code on the camera's Wi-Fi screen and the app reads the Wi-Fi's name
 * and password from it (see [Ois]), then asks Android to join it for this app. the name and password are kept, so
 * [ join … ] tries the same Wi-Fi again without scanning. [ wi-fi settings ] is the way round it all: the password
 * goes to the clipboard and Android's Wi-Fi panel opens; once the phone is on the camera's Wi-Fi the app finds it.
 *
 * the camera only runs while this window is open and the app is in front.
 */
@SuppressLint("ViewConstructor")
class ConnectView(ctx: Context, private val act: MainActivity) : LinearLayout(ctx), Pane {
    private val u = Ui.u
    private val msg = text(13.5f, Ui.INK)
    private val help = text(10.5f, Ui.GREY)
    private val finder = FrameLayout(ctx)
    private val tv = TextureView(ctx)
    private val guide = Guide(ctx)
    private val btns = BtnRow(ctx, arrayOf("allow camera", "join", "wi-fi settings"), centred = true) { press(it) }
    private val note = text(10.5f, Ui.ACC)
    private var scanner: Scanner? = null
    private var active = false
    private var resumed = true
    private var asked = false
    private var lastBad = 0L

    /** why the window opened in place of a camera search that failed, said under the buttons until a new try */
    var failure: String? = null
        set(v) {
            field = v
            if (v != null) note.text = v
        }

    /** why the camera can't show (no permission, no camera, an error), drawn in the viewfinder; null while it runs */
    private var blocked: String? = null
        set(v) {
            field = v
            guide.invalidate()
        }

    init {
        orientation = VERTICAL
        help.setLineSpacing(0f, 1.2f)
        note.setLineSpacing(0f, 1.2f)
        addView(msg)
        addView(help, LayoutParams(-1, -2).apply { topMargin = (4 * u).toInt() })
        finder.addView(tv, FrameLayout.LayoutParams(-1, -1))
        finder.addView(guide, FrameLayout.LayoutParams(-1, -1))
        addView(finder, LayoutParams(-1, 0, 1f).apply { topMargin = (10 * u).toInt() })
        addView(btns, LayoutParams(-1, -2).apply { topMargin = (6 * u).toInt() })
        addView(note, LayoutParams(-1, -2))
        help.text = "start the camera's Wi-Fi for a smartphone. its screen shows a QR code holding the Wi-Fi's name " +
            "and password: point this at it."
        contentDescription = "connect to the camera"
        refresh()
    }

    private fun text(size: Float, color: Int) = TextView(context).apply {
        typeface = Ui.euro
        setTextSize(TypedValue.COMPLEX_UNIT_PX, size * u)
        setTextColor(color)
    }

    override fun rows(): List<View> = listOf(msg, help, finder, btns, note)

    /** light or dark changed */
    fun retheme() {
        msg.setTextColor(Ui.INK)
        help.setTextColor(Ui.GREY)
        note.setTextColor(Ui.ACC)
        guide.invalidate()
        btns.invalidate()
    }

    override fun shown() {
        active = true
        refresh()
        begin()
    }

    override fun hidden() {
        failure = null
        active = false
        scanner?.stop()
        scanner = null
    }

    /** the app came back to the front (from Wi-Fi settings, say) */
    fun resume() {
        resumed = true
        begin()
    }

    fun pause() {
        resumed = false
        scanner?.stop()
        scanner = null
    }

    private fun allowed() = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** starts the camera if it may run: window open, app in front, not joining, permission given (asked once here) */
    private fun begin() {
        if (!active || !resumed || act.link.busy != null || act.link.camera != null) return
        if (!allowed()) {
            blocked = "the camera reads the QR code: allow it to scan"
            if (!asked) {
                asked = true
                act.askCamera()
            }
            refresh()
            return
        }
        blocked = null
        refresh()
        if (scanner != null) return
        scanner = Scanner(tv, { read(it) }) { why ->
            scanner?.stop()
            scanner = null
            blocked = why
            refresh()
        }.also { it.start() }
    }

    /** the answer to the camera permission */
    fun permission(granted: Boolean) {
        if (granted) begin() else {
            blocked = "without the camera the QR code can't be read. [ wi-fi settings ] works without it"
            refresh()
        }
    }

    private fun read(text: String) {
        val w = Ois.parse(text)
        if (w == null) {
            // the camera keeps looking; say so at most every few seconds
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastBad > 3000) {
                lastBad = now
                Logbook.add("QR code isn't a camera's: ${text.take(40)}")
                note.text = "that QR code isn't a camera's Wi-Fi code"
            }
            return
        }
        scanner?.stop()
        scanner = null
        Logbook.add("QR code read: ${w.ssid}")
        act.prefs.ssid = w.ssid
        act.prefs.pass = w.pass
        join(w.ssid, w.pass)
    }

    private fun join(ssid: String, pass: String) {
        failure = null
        note.text = ""
        act.link.join(ssid, pass) { cam ->
            if (cam == null) {
                refresh()
                begin()
            }
        }
        refresh()
    }

    private fun press(i: Int) {
        when (i) {
            0 -> if (asked && !act.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                // asked before and refused for good: only the app's settings page can allow it now
                act.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
            } else {
                asked = true
                act.askCamera()
            }
            1 -> {
                val p = act.prefs
                if (p.ssid.isNotEmpty()) {
                    scanner?.stop()
                    scanner = null
                    join(p.ssid, p.pass)
                }
            }
            2 -> wifiSettings()
        }
    }

    /** the password on the clipboard (marked sensitive, so Android doesn't show it), then Android's Wi-Fi panel */
    private fun wifiSettings() {
        val p = act.prefs
        if (p.pass.isNotEmpty()) {
            val clip = ClipData.newPlainText("camera Wi-Fi password", p.pass)
            if (Build.VERSION.SDK_INT >= 33) {
                clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
            }
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
            note.text = "password copied: join ${p.ssid}, paste it when asked, then come back here"
        } else {
            note.text = "join the camera's Wi-Fi, then come back here"
        }
        runCatching { act.startActivity(Intent(Settings.Panel.ACTION_WIFI)) }
            .onFailure { runCatching { act.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) } }
    }

    /** the words and buttons for how things stand */
    fun refresh() {
        val link = act.link
        val p = act.prefs
        msg.text = link.busy ?: if (link.camera != null) "connected" else "Scan the QR code on the camera's screen"
        val err = failure ?: link.lastError?.takeIf { it != "not connected" }
        if (err != null && link.busy == null) note.text = err
        btns.show(0, !allowed())
        btns.label(1, "join " + p.ssid)
        btns.show(1, p.ssid.isNotEmpty() && link.busy == null)
        btns.show(2, link.busy == null)
        guide.invalidate()
    }

    /** the viewfinder's frame: a plain square in the highlight colour where the QR code should go; or why there is no picture */
    private inner class Guide(ctx: Context) : View(ctx) {
        private val line = Ui.line(Ui.ACC2)
        private val shade = android.graphics.Paint().apply { color = Ui.WHITE }
        private val words = Ui.text(Ui.euro, Ui.GREY)

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val why = blocked
            shade.color = Ui.BG
            words.color = Ui.GREY
            if (why != null || act.link.busy != null) {
                c.drawRect(0f, 0f, w, h, shade)
                words.textSize = 11 * u
                val t = why ?: act.link.busy ?: ""
                // a line or two, broken at spaces, in the middle
                val room = w - 16 * u
                var y = h / 2
                var rest = t
                val lines = ArrayList<String>()
                while (rest.isNotEmpty() && lines.size < 4) {
                    var n = words.breakText(rest, true, room, null)
                    if (n < rest.length) rest.lastIndexOf(' ', n).takeIf { it > 0 }?.let { n = it }
                    lines += rest.substring(0, n).trim()
                    rest = rest.substring(n).trimStart()
                }
                y -= (lines.size - 1) * 8 * u
                for (l in lines) {
                    c.drawText(l, (w - words.measureText(l)) / 2, y, words)
                    y += 16 * u
                }
            }
            val s = min(w, h) * .62f
            line.strokeWidth = 1.3f * u
            line.color = Ui.ACC2
            c.drawRect((w - s) / 2, (h - s) / 2, (w + s) / 2, (h + s) / 2, line)
        }
    }
}
