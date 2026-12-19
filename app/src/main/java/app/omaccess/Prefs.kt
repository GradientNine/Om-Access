package app.omaccess

import android.content.Context
import app.omaccess.core.Camera
import app.omaccess.core.Entry
import app.omaccess.core.Shot

/** the few things settings keeps (Android's own small key-value file) */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("om", Context.MODE_PRIVATE)

    var ssid: String
        get() = p.getString("ssid", "") ?: ""
        set(v) = p.edit().putString("ssid", v).apply()
    var pass: String
        get() = p.getString("pass", "") ?: ""
        set(v) = p.edit().putString("pass", v).apply()
    var host: String
        get() = (p.getString("host", null) ?: "").trim().ifEmpty { Camera.DEFAULT_HOST }
        set(v) = p.edit().putString("host", v.trim()).apply()

    /** dark or light; until it is chosen, as the phone is set */
    fun dark(systemDark: Boolean) = p.getBoolean("dark", systemDark)

    fun setDark(v: Boolean) = p.edit().putBoolean("dark", v).apply()

    /** the highlight colour: "orange", "green", "blue" or "custom" (from [hue] and [shade]) */
    var accent: String
        get() = p.getString("accent", "orange") ?: "orange"
        set(v) = p.edit().putString("accent", v).apply()

    /** the custom highlight's hue (0 to 360) and shade (0 dark, .5 pure, 1 pale) */
    var hue: Float
        get() = p.getFloat("hue", 285f)
        set(v) = p.edit().putFloat("hue", v).apply()
    var shade: Float
        get() = p.getFloat("shade", .5f)
        set(v) = p.edit().putFloat("shade", v).apply()

    val accentColour: Int
        get() = when (accent) {
            "green" -> Ui.GREEN
            "blue" -> Ui.BLUE
            "custom" -> Ui.custom(hue, shade)
            else -> Ui.ORANGE
        }

    /** live view's picture: the camera's larger size ("high") or 640 x 480 ("normal", quicker) */
    var liveHigh: Boolean
        get() = p.getBoolean("liveHigh", false)
        set(v) = p.edit().putBoolean("liveHigh", v).apply()

    /**
     * how a movie starts, in movie mode: the camera's record command (startmovietake) or the shutter's starttake.
     * flipped when a movie the camera answered for left the card's free space as it was (nothing saved)
     */
    var movieViaRecord: Boolean
        get() = p.getBoolean("movieViaRecord", true)
        set(v) = p.edit().putBoolean("movieViaRecord", v).apply()

    /** whether the notification permission has been asked for (it is asked once) */
    var askedNotes: Boolean
        get() = p.getBoolean("askedNotes", false)
        set(v) = p.edit().putBoolean("askedNotes", v).apply()

    /** what "get new" and the viewer's save take from each shot: "jpeg", "raw" or "both" */
    var kind: String
        get() = p.getString("kind", "jpeg") ?: "jpeg"
        set(v) = p.edit().putString("kind", v).apply()

    /** the files to save from [s] under the current setting; a video is always itself, a lone RAW or JPEG is taken */
    fun pick(s: Shot): List<Entry> {
        s.video?.let { return listOf(it) }
        return when (kind) {
            "both" -> s.files
            "raw" -> listOfNotNull(s.raw ?: s.jpeg)
            else -> listOfNotNull(s.jpeg ?: s.raw)
        }
    }
}
