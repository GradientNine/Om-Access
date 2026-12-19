package app.omaccess

/**
 * what the camera's connection screen QR code holds: its Wi-Fi name and password.
 *
 * Olympus / OM bodies write `OIS1,<name>,<password>` (newer ones `OIS2,<version>,<name>,<password>,…` or
 * `OIS3,<version>,<x>,<name>,<password>,…`), each field lightly scrambled: over the QR code's own characters
 * 0-9 A-Z $ % * + - /, character number i stands for character number 41 - i ('0' for '/', 'A' for 'V', and back).
 * anything else is left as it is. a plain `WIFI:S:<name>;P:<password>;;` code works too.
 */
object Ois {
    data class Wifi(val ssid: String, val pass: String)

    private const val SET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ$%*+-/"

    fun unscramble(s: String) = buildString(s.length) {
        for (ch in s) {
            val i = SET.indexOf(ch)
            append(if (i < 0) ch else SET[SET.length - 1 - i])
        }
    }

    fun parse(raw: String): Wifi? {
        val t = raw.trim()
        if (t.startsWith("WIFI:")) return wifi(t)
        val f = t.split(',')
        val (n, p) = when (f[0]) {
            "OIS1" -> 1 to 2
            "OIS2" -> 2 to 3
            "OIS3" -> 3 to 4
            else -> return null
        }
        if (f.size <= p) return null
        val ssid = unscramble(f[n])
        return if (ssid.isBlank()) null else Wifi(ssid, unscramble(f[p]))
    }

    /** the common Wi-Fi QR format: fields S (name) and P (password), separated by ;, with \ escaping */
    private fun wifi(t: String): Wifi? {
        var ssid = ""
        var pass = ""
        var i = 5
        while (i < t.length) {
            val key = t[i]
            if (i + 1 >= t.length || t[i + 1] != ':') break
            val v = StringBuilder()
            var j = i + 2
            while (j < t.length && t[j] != ';') {
                if (t[j] == '\\' && j + 1 < t.length) j++
                v.append(t[j])
                j++
            }
            when (key) {
                'S' -> ssid = v.toString()
                'P' -> pass = v.toString()
            }
            i = j + 1
        }
        return if (ssid.isEmpty()) null else Wifi(ssid, pass)
    }
}
