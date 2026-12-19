package app.omaccess

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

/** the camera's QR code: what it holds (Ois), and reading it out of a camera frame's brightness (Qr) */
class QrTest {
    /** the camera's scrambling is its own inverse: scrambling the plain text gives what the camera writes */
    private fun scrambled(s: String) = Ois.unscramble(s)

    @Test
    fun parsesEachVersion() {
        val ssid = "E-M1-P-ABC123456"
        val pass = "12345678"
        val s = scrambled(ssid)
        val p = scrambled(pass)
        assertEquals(Ois.Wifi(ssid, pass), Ois.parse("OIS1,$s,$p"))
        assertEquals(Ois.Wifi(ssid, pass), Ois.parse("OIS2,1,$s,$p"))
        assertEquals(Ois.Wifi(ssid, pass), Ois.parse("OIS3,3,1,$s,$p,BLE,1234"))
        assertEquals(Ois.Wifi("Cam Net", "pa;ss"), Ois.parse("WIFI:T:WPA;S:Cam Net;P:pa\\;ss;;"))
        assertNull(Ois.parse("https://example.com"))
        assertNull(Ois.parse("OIS1,onlyone"))
    }

    @Test
    fun scramblingIsTheCamerasMapping() {
        // character i of 0-9 A-Z $ % * + - / stands for character 41 - i
        assertEquals("/", Ois.unscramble("0"))
        assertEquals("V", Ois.unscramble("A"))
        assertEquals("1", Ois.unscramble("-"))
        assertEquals("E-M1", Ois.unscramble(Ois.unscramble("E-M1")))
    }

    /** a QR code as the phone's camera sees one on the camera's screen: grey on grey, soft, noisy, off centre */
    @Test
    fun readsACodeFromAFrame() {
        val text = "OIS1,${scrambled("E-M1-P-ABC123456")},${scrambled("12345678")}"
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0)
        val w = 1280
        val h = 720
        val luma = ByteArray(w * h)
        val rnd = Random(7)
        val px = 7
        val ox = 420
        val oy = 150
        for (y in 0 until h) for (x in 0 until w) {
            val mx = (x - ox) / px
            val my = (y - oy) / px
            val dark = x >= ox && y >= oy && mx < m.width && my < m.height && m[mx, my]
            val v = (if (dark) 55 else 190) + rnd.nextInt(-25, 26)
            luma[y * w + x] = v.coerceIn(0, 255).toByte()
        }
        // a little blur, as from a phone camera not quite in focus
        val soft = luma.copyOf()
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            var s = 0
            for (dy in -1..1) for (dx in -1..1) s += luma[(y + dy) * w + x + dx].toInt() and 0xFF
            soft[y * w + x] = (s / 9).toByte()
        }
        assertEquals(text, Qr.decode(soft, w, h))
        val wifi = Ois.parse(Qr.decode(soft, w, h)!!)!!
        assertEquals("E-M1-P-ABC123456", wifi.ssid)
        assertEquals("12345678", wifi.pass)
        // a frame with no code in it
        assertNull(Qr.decode(ByteArray(w * h) { (rnd.nextInt(256)).toByte() }, w, h))
    }
}
