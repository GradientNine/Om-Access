package app.omaccess

import android.content.Context
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import app.omaccess.core.Camera
import java.net.URL

/**
 * the way to the camera. the camera's Wi-Fi has no internet, and phones handle that badly (most keep using mobile
 * data), so the app never relies on the phone's default network. two ways in:
 *
 * - [probe]: a Wi-Fi network the phone is already on where the camera answers (joined by hand, in Wi-Fi settings).
 *   quiet, no prompts: it runs whenever the app comes to the front without a camera.
 * - [join]: Android joins the camera's network for this app alone (WifiNetworkSpecifier, Android 10+: the system
 *   shows its own "connect" prompt), with the name and password read off the camera's QR code.
 *
 * either way every request goes through that network's own openConnection, so it reaches the camera whatever the
 * phone's default network is; nothing is bound process-wide. everything here runs on the main thread except the
 * requests themselves (on the camera thread).
 */
class Link(private val ctx: Context, private val prefs: Prefs) {
    companion object {
        /** for the tests: a camera host reached without Android's networks (the fake camera in sim/); null in the app */
        @Volatile var direct: String? = null
    }

    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private var request: ConnectivityManager.NetworkCallback? = null
    private var watch: ConnectivityManager.NetworkCallback? = null
    private var network: Network? = null
    private val waiting = ArrayList<(Camera?) -> Unit>()

    /** bumped by every new attempt and by [close]: answers to an older one are dropped */
    private var gen = 0

    /** the camera, once reached; null until then and after it is lost */
    var camera: Camera? = null
        private set

    /** what is being tried now, for the status line ("looking for the camera…"); null when nothing is */
    var busy: String? = null
        private set

    /** why the last attempt failed, or the camera went; null after a success */
    var lastError: String? = null
        private set

    /** told (main thread) whenever [camera], [busy] or [lastError] changes */
    var onChange: () -> Unit = {}

    /** looks for the camera on the Wi-Fi the phone is already on; [done] gets it, or null */
    fun probe(done: (Camera?) -> Unit = {}) {
        camera?.let {
            done(it)
            return
        }
        waiting += done
        if (busy != null) return
        val g = ++gen
        set("looking for the camera…")
        val host = prefs.host
        Jobs.cam.now {
            val found: Pair<Camera, Network?>? = direct?.let { h -> Camera(h).takeIf { reach(it) }?.let { it to null } }
                ?: existing(host)
            Jobs.ui {
                if (g != gen) return@ui
                if (found != null) ready(found.first, found.second)
                else end("not connected")
            }
        }
    }

    /** asks Android to join [ssid] for this app, then looks for the camera on it; [done] gets it, or null */
    fun join(ssid: String, pass: String, done: (Camera?) -> Unit = {}) {
        drop()
        camera = null
        network = null
        val g = ++gen
        waiting += done
        Logbook.add("joining $ssid")
        set("joining $ssid…")
        val host = prefs.host
        direct?.let { h ->
            // tests: there is no Wi-Fi to join; the fake camera answers straight away
            Jobs.cam.now {
                val c = Camera(h)
                val ok = reach(c)
                Jobs.ui { if (g == gen) if (ok) ready(c, null) else end("no fake camera at $h") }
            }
            return
        }
        val spec = try {
            WifiNetworkSpecifier.Builder().setSsid(ssid).apply { if (pass.isNotEmpty()) setWpa2Passphrase(pass) }.build()
        } catch (e: IllegalArgumentException) {
            end("that Wi-Fi password can't be right (it should be 8 to 63 characters)")
            return
        }
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                Logbook.add("Android joined $ssid")
                // the camera hands out an address a moment after the link is up: a few tries
                Jobs.cam.now {
                    var cam: Camera? = null
                    for (attempt in 0 until 6) {
                        if (g != gen) return@now
                        val c = Camera(host, { u: URL -> n.openConnection(u) })
                        if (reach(c)) {
                            cam = c
                            break
                        }
                        Thread.sleep(700)
                    }
                    val got = cam
                    Jobs.ui {
                        if (g != gen) return@ui
                        if (got != null) ready(got, n) else end("joined $ssid, but no camera answered at $host")
                    }
                }
            }

            override fun onUnavailable() = Jobs.ui {
                if (g != gen) return@ui
                request = null
                end(notJoined(ssid))
            }

            override fun onLost(n: Network) = Jobs.ui { if (g == gen && n == network) lost() }
        }
        request = cb
        try {
            cm.requestNetwork(req, cb, 60_000)
        } catch (e: RuntimeException) {
            request = null
            end("Android wouldn't join $ssid (${e.message})")
        }
    }

    /** sends [s]'s traffic over the camera's network (the live view's socket), as the app's requests go */
    fun bind(s: java.net.DatagramSocket) {
        val n = network ?: return
        runCatching { n.bindSocket(s) }.onFailure { Logbook.add("couldn't tie live view to the camera's Wi-Fi: ${Camera.why(it)}") }
    }

    /** gives up the attempt under way, as if it had failed with [why] */
    fun cancel(why: String) {
        if (camera != null) return
        gen++
        end(why)
    }

    /** forgets the camera and stops any attempt (the app is closing, or the camera's address changed) */
    fun close() {
        gen++
        drop()
        camera = null
        network = null
        busy = null
        flush(null)
    }

    private fun notJoined(ssid: String): String {
        val located = ctx.getSystemService(LocationManager::class.java)?.isLocationEnabled != false
        return if (!located) "couldn't find $ssid: Android needs Location on to look for Wi-Fi. turn it on and try again"
        else "couldn't join $ssid. is the camera's Wi-Fi still on?"
    }

    /** connect() with the log hooked up; false if nothing answered */
    private fun reach(c: Camera): Boolean {
        c.log = Logbook::add
        return runCatching { c.connect() }.isSuccess
    }

    /** a Wi-Fi network the phone is already on where the camera answers */
    @Suppress("DEPRECATION") // allNetworks: the one call that lists every network on Android 10 and 11 too
    private fun existing(host: String): Pair<Camera, Network?>? {
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            // a short wait while probing: a network without the camera shouldn't hold things up
            val cam = Camera(host, { u: URL -> n.openConnection(u) }, connectTimeoutMs = 1500, readTimeoutMs = 4000)
            if (reach(cam)) {
                cam.connectTimeoutMs = 4000
                cam.readTimeoutMs = 15000
                return cam to n
            }
        }
        return null
    }

    private fun ready(cam: Camera, n: Network?) {
        camera = cam
        network = n
        busy = null
        lastError = null
        Logbook.add("camera reached: ${cam.model ?: "unnamed"}, connect mode ${cam.connectMode ?: "?"}")
        Logbook.add("commands: " + cam.commands.sorted().joinToString(" "))
        if (n != null) watch(n)
        onChange()
        flush(cam)
    }

    /** notices the camera's network going away, however it was joined */
    private fun watch(n: Network) {
        watch?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(lostN: Network) = Jobs.ui { if (lostN == n && network == n) lost() }
        }
        watch = cb
        runCatching {
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
                cb,
            )
        }
    }

    private fun lost() {
        if (camera == null) return
        Logbook.add("the camera's Wi-Fi went away")
        gen++
        drop()
        camera = null
        network = null
        lastError = "the camera's Wi-Fi went away"
        onChange()
    }

    private fun end(why: String) {
        if (why != "not connected") Logbook.add(why)
        drop()
        busy = null
        lastError = why
        onChange()
        flush(null)
    }

    private fun set(what: String) {
        busy = what
        lastError = null
        onChange()
    }

    private fun flush(cam: Camera?) {
        if (waiting.isEmpty()) return
        val w = ArrayList(waiting)
        waiting.clear()
        for (f in w) f(cam)
    }

    /** lets go of the joined network and the watch on it */
    private fun drop() {
        request?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        request = null
        watch?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        watch = null
    }
}
