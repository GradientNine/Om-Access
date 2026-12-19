package app.omaccess

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * settings, in its window: the camera's Wi-Fi name and password (filled in by the QR code; typed only if need be),
 * what a save takes (JPEG, RAW or both), the camera's address, and the log of what passed between the app and the
 * camera (to read, or copy and send). every change is kept as it is typed. plain platform widgets, in EuroStyle,
 * with the website's line-style fields; the rows fade in one after another as the window opens.
 */
@SuppressLint("ViewConstructor")
class SettingsView(ctx: Context, private val act: MainActivity) : ScrollView(ctx), Pane {
    private val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val u = Ui.u
    private val log = text(10f, Ui.INK)

    /** [ custom ] and its colour (for the tests) */
    var customPick: AccentPick? = null
        private set

    init {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        col.setPadding(0, 0, 0, (16 * u).toInt())
        addView(col)
        val p = act.prefs

        head("Manual Wi-Fi Setup", first = true)
        field("name, as the camera shows it (E-M1-…)", p.ssid, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD) {
            p.ssid = it
        }
        field("password", p.pass, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD) {
            p.pass = it
        }
        note(
            "filled in when the camera's QR code is scanned. to keep the same password every time, set the camera's " +
                "Wi-Fi connect setting to Private (setup menu, Wi-Fi settings), if your camera has it.",
        )

        head("save")
        val kinds = arrayOf("jpeg", "raw", "both")
        col.addView(BtnRow(ctx, kinds, radio = true, current = kinds.indexOf(p.kind)) {
            p.kind = kinds[it]
            act.gallery?.refreshSaved()
        }, LinearLayout.LayoutParams(-1, -2))
        note("what [ get new ] and [ save ] take from each shot. saved to DCIM/OM-Access on this phone.")

        head("live view")
        val qs = arrayOf("normal", "high")
        col.addView(BtnRow(ctx, qs, radio = true, current = if (p.liveHigh) 1 else 0) { p.liveHigh = it == 1 }, LinearLayout.LayoutParams(-1, -2))
        note("the picture's size: normal is 640 x 480 and quickest; high is the largest your camera offers.")

        head("highlight")
        val names = arrayOf("orange", "green", "blue")
        lateinit var custom: AccentPick
        val presets = BtnRow(ctx, names, radio = true, current = names.indexOf(p.accent)) {
            p.accent = names[it]
            custom.on = false
            act.setAccent(p.accentColour)
        }
        custom = AccentPick(ctx, p.hue, p.shade, p.accent == "custom", { c ->
            for (b in presets.btns) b.on = false
            presets.invalidate()
            act.setAccent(c)
        }) {
            p.hue = custom.hue
            p.shade = custom.shade
            p.accent = "custom"
        }
        col.addView(presets, LinearLayout.LayoutParams(-1, -2))
        col.addView(custom, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (4 * u).toInt() })
        customPick = custom
        note("the colour of the highlighted boxes, buttons and titles. custom opens two bars to set a colour of your own.")

        head("camera address")
        field("192.168.0.10", p.host.takeIf { it != app.omaccess.core.Camera.DEFAULT_HOST } ?: "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI) {
            p.host = it
        }
        note("leave empty for 192.168.0.10, the address of every Olympus / OM camera's own Wi-Fi.")

        head("log")
        col.addView(BtnRow(ctx, arrayOf("show log", "copy log", "licences")) { k ->
            when (k) {
                0 -> showText(Logbook.text())
                1 -> {
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("OM - ACCESS log", Logbook.text()))
                    showText(Logbook.text())
                }
                2 -> showText(runCatching { context.assets.open("licences.txt").use { String(it.readBytes()) } }.getOrDefault(""))
            }
        }, LinearLayout.LayoutParams(-1, -2))
        note("every request to the camera and its answer. if something doesn't work, copy this and send it.")
        log.visibility = View.GONE
        log.setLineSpacing(0f, 1.2f)
        log.setTextIsSelectable(true)
        col.addView(log, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * u).toInt() })

        val v = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: ""
        note("OM - ACCESS $v")
    }

    override fun rows(): List<View> = List(col.childCount) { col.getChildAt(it) }

    /** light or dark changed: the words and fields take the palette's colours again */
    fun retheme() {
        for (i in 0 until col.childCount) when (val v = col.getChildAt(i)) {
            is EditText -> style(v)
            is TextView -> v.setTextColor(if (v === log) Ui.INK else Ui.GREY)
            else -> v.invalidate()
        }
    }

    private fun style(e: EditText) {
        e.setTextColor(Ui.INK)
        e.setHintTextColor(Ui.LOCKED)
        // the website's line-style field: only a bottom rule (a box whose other three sides sit outside it)
        val line = GradientDrawable().apply { setStroke(maxOf(1, (.8f * u).toInt()), Ui.BOX) }
        val k = (3 * u).toInt()
        e.background = InsetDrawable(line, -k, -k, -k, 0)
        e.setPadding(0, (8 * u).toInt(), 0, (6 * u).toInt())
        e.highlightColor = (Ui.ACC2 and 0xFFFFFF) or 0x33000000
        e.textCursorDrawable = GradientDrawable().apply {
            setColor(Ui.ACC2)
            setSize(maxOf(2, (1.2f * u).toInt()), 1)
        }
    }

    override fun hidden() {
        act.hideKeyboard()
    }

    private fun showText(t: String) {
        log.text = t
        log.visibility = View.VISIBLE
        log.alpha = 1f
    }

    private fun text(size: Float, color: Int) = TextView(context).apply {
        typeface = Ui.euro
        setTextSize(TypedValue.COMPLEX_UNIT_PX, size * u)
        setTextColor(color)
    }

    private fun head(t: String, first: Boolean = false) {
        col.addView(text(12.5f, Ui.GREY).apply {
            text = t
            setPadding(0, if (first) 0 else (16 * u).toInt(), 0, (4 * u).toInt())
        })
    }

    private fun note(t: String) {
        col.addView(text(10.5f, Ui.GREY).apply {
            text = t
            setLineSpacing(0f, 1.25f)
            setPadding(0, (6 * u).toInt(), 0, 0)
        })
    }

    private fun field(hint: String, value: String, type: Int, save: (String) -> Unit) {
        val e = EditText(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 15 * u)
            this.hint = hint
            setText(value)
            inputType = type
            // after inputType: a password-style type puts the field back to monospace
            typeface = Ui.euro
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isSingleLine = true
            style(this)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = save(s?.toString() ?: "")
            })
        }
        col.addView(e, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (4 * u).toInt() })
    }

    /** the Wi-Fi name and password changed elsewhere (a QR code was read): show them */
    fun reload() {
        val p = act.prefs
        var n = 0
        for (i in 0 until col.childCount) {
            val e = col.getChildAt(i) as? EditText ?: continue
            val want = when (n++) {
                0 -> p.ssid
                1 -> p.pass
                else -> continue
            }
            if (e.text.toString() != want) e.setText(want)
        }
    }
}
