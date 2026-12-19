package app.omaccess

import android.os.Handler
import android.os.Looper
import android.os.Process
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * the app's three threads, and no more: the main thread, one for the disk (thumbnail cache, small files) and one that
 * talks to the camera.
 *
 * the camera gets one request at a time. its little web server is the slow part, and a second connection only makes
 * the two share its Wi-Fi. what goes first: anything the user is waiting on (a listing, the photo they opened), then
 * thumbnails, newest asked first and only if their tile is still on screen, then saving, one file per job, so
 * scrolling the gallery during a long save only waits for the current file.
 */
object Jobs {
    val main = Handler(Looper.getMainLooper())

    val disk: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "disk").apply { isDaemon = true }
    }

    val cam = CamQueue()

    fun ui(r: () -> Unit) {
        main.post(r)
    }
}

class ThumbJob(val wanted: () -> Boolean, val dropped: () -> Unit, val run: () -> Unit)

class CamQueue : Thread("camera") {
    private val lock = Object()
    private val urgent = ArrayDeque<() -> Unit>()
    private val thumbs = ArrayDeque<ThumbJob>()
    private val bulk = ArrayDeque<() -> Unit>()

    init {
        isDaemon = true
        start()
    }

    /** something the user is waiting on: before everything else */
    fun now(job: () -> Unit) = add { urgent.addLast(job) }

    /** a thumbnail: last asked, first fetched; skipped if [ThumbJob.wanted] says its tile has scrolled away */
    fun thumb(job: ThumbJob) = add { thumbs.addFirst(job) }

    /** saving: in order, after everything else */
    fun later(job: () -> Unit) = add { bulk.addLast(job) }

    fun clearThumbs() {
        val gone = synchronized(lock) { ArrayList(thumbs).also { thumbs.clear() } }
        for (t in gone) t.dropped()
    }

    private inline fun add(f: () -> Unit) = synchronized(lock) {
        f()
        lock.notifyAll()
    }

    private fun next(): () -> Unit {
        synchronized(lock) {
            while (true) {
                urgent.removeFirstOrNull()?.let { return it }
                while (thumbs.isNotEmpty()) {
                    val t = thumbs.removeFirst()
                    if (t.wanted()) return t.run
                    Jobs.main.post(t.dropped)
                }
                bulk.removeFirstOrNull()?.let { return it }
                lock.wait()
            }
        }
    }

    override fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
        while (true) {
            val job = next()
            try {
                job()
            } catch (t: Throwable) {
                // every job reports its own failure; nothing here may end the thread
                t.printStackTrace()
            }
        }
    }
}
