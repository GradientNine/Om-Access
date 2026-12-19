package app.omaccess

import java.time.LocalTime

/**
 * the last 200 things that passed between the app and the camera (every request and its answer, joining, losing the
 * Wi-Fi), newest last: settings shows it and copies it, so a problem on the phone can be read off it.
 * any thread.
 */
object Logbook {
    private const val MAX = 200
    private val lines = ArrayDeque<String>(MAX)

    @Synchronized
    fun add(line: String) {
        if (lines.size == MAX) lines.removeFirst()
        lines.addLast(LocalTime.now().toString().take(12).padEnd(12, '0') + "  " + line)
    }

    @Synchronized
    fun text(): String = if (lines.isEmpty()) "nothing yet" else lines.joinToString("\n")
}
