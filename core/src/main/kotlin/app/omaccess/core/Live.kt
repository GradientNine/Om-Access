package app.omaccess.core

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * one shooting setting from get_camprop.cgi's desclist: its [name] (takemode, focalvalue, shutspeedvalue,
 * isospeedvalue, expcomp, wbvalue, ...), current [value], the [choices] the camera offers now, and whether it can be
 * set now ([settable]: in P mode, say, the shutter speed is the camera's to pick).
 */
data class Prop(val name: String, val value: String, val choices: List<String>, val settable: Boolean) {
    companion object {
        /**
         * <desclist><desc><propname>focalvalue</propname><attribute>getset</attribute><value>5.6</value>
         * <enum>2.8 3.2 3.5 ...</enum></desc>...</desclist>
         */
        fun parse(xml: String): List<Prop> = Xml.blocks(xml, "desc").mapNotNull { d ->
            val name = Xml.firstText(d, "propname") ?: return@mapNotNull null
            val attr = Xml.firstText(d, "attribute") ?: ""
            val choices = Xml.firstText(d, "enum")?.split(Regex("\\s+"))?.filter { it.isNotEmpty() } ?: emptyList()
            Prop(name, Xml.firstText(d, "value") ?: "", choices, attr.contains("set"))
        }
    }
}

/**
 * the live view's frames out of its RTP packets. the camera sends each frame as one JPEG cut into UDP packets, each
 * with a 12-byte RTP header (plus any CSRCs); a frame's first packet also carries a header extension (frame
 * information) before the JPEG starts, and its last one has the marker bit set. a frame with a packet missing is
 * dropped whole: the next one is only a few tens of milliseconds away.
 *
 * [push] each packet in turn; when it returns true, [buf] holds a whole JPEG of [len] bytes until [swap].
 */
class RtpJpeg(capacity: Int = 256 * 1024) {
    var buf = ByteArray(capacity)
        private set
    var len = 0
        private set
    private var inFrame = false
    private var next = 0

    /** whole frames so far, and frames lost to a missing packet or a bad start */
    var frames = 0L
        private set
    var broken = 0L
        private set

    /** the start of the first frame's first packet, in hex, for the log (null until one comes) */
    var firstHeader: String? = null
        private set

    fun push(p: ByteArray, n: Int): Boolean {
        if (n < 12) return false
        val b0 = p[0].toInt() and 0xFF
        if (b0 and 0xC0 != 0x80) return false // not RTP version 2
        var end = n
        if (b0 and 0x20 != 0) end -= p[n - 1].toInt() and 0xFF // padding
        val ext = b0 and 0x10 != 0
        var off = 12 + 4 * (b0 and 0x0F)
        if (ext) {
            if (off + 4 > end) return false
            off += 4 + 4 * u16(p, off + 2)
        }
        if (off > end) return false
        val marker = p[1].toInt() and 0x80 != 0
        val seq = u16(p, 2)
        val soi = end - off >= 2 && p[off] == FF && p[off + 1] == SOI
        if (soi || (ext && !inFrame)) {
            if (inFrame) broken++
            if (firstHeader == null) firstHeader = hex(p, minOf(off + 4, 64))
            inFrame = true
            len = 0
        } else if (!inFrame) {
            return false
        } else if (seq != next) {
            broken++
            inFrame = false
            return false
        }
        next = (seq + 1) and 0xFFFF
        append(p, off, end - off)
        val eoi = len >= 2 && buf[len - 2] == FF && buf[len - 1] == EOI
        if (!marker && !eoi) return false
        inFrame = false
        if (len < 4 || buf[0] != FF || buf[1] != SOI) {
            broken++
            return false
        }
        frames++
        return true
    }

    /** takes [spare] to assemble into, handing back the array holding the finished frame */
    fun swap(spare: ByteArray): ByteArray {
        val b = buf
        buf = spare
        len = 0
        return b
    }

    private fun append(p: ByteArray, off: Int, n: Int) {
        if (len + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + n))
        System.arraycopy(p, off, buf, len, n)
        len += n
    }

    private companion object {
        const val FF = 0xFF.toByte()
        const val SOI = 0xD8.toByte()
        const val EOI = 0xD9.toByte()

        fun u16(p: ByteArray, i: Int) = ((p[i].toInt() and 0xFF) shl 8) or (p[i + 1].toInt() and 0xFF)

        fun hex(p: ByteArray, n: Int) = (0 until n).joinToString(" ") { "%02x".format(p[it].toInt() and 0xFF) }
    }
}

/**
 * the newest whole frame, handed from the thread that receives to the one that decodes. three arrays go round (one
 * being filled, one waiting, one being decoded), so nothing is copied; if a frame comes before the last one was taken,
 * the older is skipped: the picture stays as fresh as the decoder can manage, never queueing up behind it.
 */
class FrameSlot(capacity: Int = 256 * 1024) {
    private val lock = Object()
    private var waiting = ByteArray(capacity)
    private var waitingLen = -1
    private var closed = false

    /** the frame [take] last returned; its bytes stay put until the next take */
    var frame = ByteArray(capacity)
        private set

    var skipped = 0L
        private set

    fun put(rtp: RtpJpeg) = synchronized(lock) {
        if (waitingLen >= 0) skipped++
        val n = rtp.len
        waiting = rtp.swap(waiting)
        waitingLen = n
        lock.notifyAll()
    }

    /** waits up to [ms] for a frame: its length (in [frame]), or -1 if none came or the slot was closed */
    fun take(ms: Long): Int = synchronized(lock) {
        val until = System.currentTimeMillis() + ms
        while (waitingLen < 0 && !closed) {
            val left = until - System.currentTimeMillis()
            if (left <= 0) return -1
            lock.wait(left)
        }
        if (closed) return -1
        val f = frame
        frame = waiting
        waiting = f
        val n = waitingLen
        waitingLen = -1
        return n
    }

    fun close() = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }
}

/**
 * the live view's receiving end: a UDP socket on a free port (tell the camera with [Camera.startLive]) and a thread
 * putting its packets together into frames, the newest of which waits in [slot]. [prepare] gets the socket first (the
 * Android app binds it to the camera's Wi-Fi). [stop] closes it all.
 */
class LiveReceiver(prepare: (DatagramSocket) -> Unit = {}) {
    private val socket = DatagramSocket(null as java.net.SocketAddress?)
    private val rtp = RtpJpeg()
    val slot = FrameSlot()

    @Volatile private var stopped = false

    /** packets and bytes so far, when the last whole frame came (System.nanoTime, 0 before the first), and why it ended */
    @Volatile var packets = 0L
        private set
    @Volatile var bytes = 0L
        private set
    @Volatile var lastFrameNs = 0L
        private set
    @Volatile var error: String? = null
        private set

    val frames get() = rtp.frames
    val broken get() = rtp.broken
    val firstHeader get() = rtp.firstHeader

    init {
        socket.reuseAddress = true
        socket.receiveBufferSize = 1 shl 20
        socket.soTimeout = 500
        socket.bind(InetSocketAddress(0))
        prepare(socket)
    }

    val port: Int = socket.localPort

    private val thread = Thread({ run() }, "live").apply { isDaemon = true }

    fun start() = thread.start()

    fun stop() {
        stopped = true
        socket.close()
        slot.close()
    }

    private fun run() {
        val b = ByteArray(65536)
        val dp = DatagramPacket(b, b.size)
        while (!stopped) {
            dp.setData(b) // receive shrinks the packet's length to what came: back to the whole buffer
            try {
                socket.receive(dp)
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: IOException) {
                if (!stopped) error = Camera.why(e)
                break
            }
            packets++
            bytes += dp.length
            if (rtp.push(b, dp.length)) {
                lastFrameNs = System.nanoTime()
                slot.put(rtp)
            }
        }
    }
}
