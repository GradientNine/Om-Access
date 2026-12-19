package app.omaccess

import android.content.Context
import android.provider.Settings
import android.view.OrientationEventListener

/**
 * which way up the phone is held, from its accelerometer (no permission, a sample every 200 ms or so, only while the
 * app is in front). the screen itself stays upright; what is on it turns to face the person instead, as a camera
 * app's buttons do. [changed] gets how far things should turn: 0, -90 (the phone's left side up) or 90 (its right
 * side up). upside down counts as upright. it follows the phone's auto-rotate setting: with that off, nothing turns.
 *
 * a turn needs the phone within 30 degrees of the new way up, so it doesn't flip back and forth near 45.
 */
class Tilt(private val ctx: Context, private val changed: (Int) -> Unit) : OrientationEventListener(ctx) {
    var angle = 0
        private set

    override fun onOrientationChanged(deg: Int) {
        if (deg == ORIENTATION_UNKNOWN) return // lying flat: keep the way it was
        val a = when {
            deg <= 30 || deg >= 330 || deg in 150..210 -> 0
            deg in 60..120 -> -90
            deg in 240..300 -> 90
            else -> return
        }
        if (a != angle && (a == 0 || autoRotate())) set(a)
    }

    /** starts listening (the app came to the front); back to upright if auto-rotate has been turned off since */
    fun on() {
        if (angle != 0 && !autoRotate()) set(0)
        if (canDetectOrientation()) enable()
    }

    fun off() = disable()

    /** for the tests: as if the phone had turned */
    fun set(a: Int) {
        angle = a
        changed(a)
    }

    private fun autoRotate() =
        Settings.System.getInt(ctx.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
}
