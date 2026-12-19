package app.omaccess.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveTest {
    private fun jpeg(n: Int, seed: Int): ByteArray {
        val b = ByteArray(n) { ((it * 31 + seed) and 0x7F).toByte() }
        b[0] = 0xFF.toByte(); b[1] = 0xD8.toByte(); b[n - 2] = 0xFF.toByte(); b[n - 1] = 0xD9.toByte()
        return b
    }

    /** a frame as the camera sends it: [chunk]-byte pieces, the first with a 3-word header extension, the last marked */
    private fun packets(frame: ByteArray, seq0: Int, chunk: Int = 1000): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var off = 0
        var seq = seq0
        while (off < frame.size) {
            val n = minOf(chunk, frame.size - off)
            val first = off == 0
            val last = off + n == frame.size
            val ext = if (first) byteArrayOf(0x90.toByte(), 0x60, 0, 3) + ByteArray(12) { 7 } else ByteArray(0)
            val h = byteArrayOf(
                (0x80 or if (first) 0x10 else 0).toByte(), ((if (last) 0x80 else 0) or 96).toByte(),
                (seq shr 8).toByte(), seq.toByte(), 0, 0, 0, 1, 0, 0, 0, 2,
            )
            out += h + ext + frame.copyOfRange(off, off + n)
            off += n
            seq = (seq + 1) and 0xFFFF
        }
        return out
    }

    @Test
    fun putsFramesBackTogether() {
        val rtp = RtpJpeg(64)
        val a = jpeg(5300, 1)
        val b = jpeg(2100, 2)
        // the first frame's sequence numbers run over 65535
        var done = 0
        for (p in packets(a, 65533) + packets(b, 3)) {
            if (rtp.push(p, p.size)) {
                done++
                assertContentEquals(if (done == 1) a else b, rtp.buf.copyOf(rtp.len))
            }
        }
        assertEquals(2, done)
        assertEquals(0, rtp.broken)
        assertTrue(rtp.firstHeader!!.startsWith("90 "))
    }

    @Test
    fun dropsAFrameWithAPacketMissing() {
        val rtp = RtpJpeg()
        val ps = packets(jpeg(4000, 3), 10)
        var done = false
        for ((i, p) in ps.withIndex()) if (i != 2) done = done or rtp.push(p, p.size)
        assertFalse(done)
        assertEquals(1, rtp.broken)
        // the next whole frame still comes through
        val next = packets(jpeg(3000, 4), 20)
        assertTrue(next.map { rtp.push(it, it.size) }.last())
    }

    @Test
    fun slotKeepsOnlyTheNewest() {
        val rtp = RtpJpeg()
        val slot = FrameSlot()
        for (s in 1..3) {
            for (p in packets(jpeg(1500, s), s * 10)) if (rtp.push(p, p.size)) slot.put(rtp)
        }
        val n = slot.take(10)
        assertContentEquals(jpeg(1500, 3), slot.frame.copyOf(n))
        assertEquals(2, slot.skipped)
        assertEquals(-1, slot.take(10))
    }

    @Test
    fun readsTheSettings() {
        val xml = """<?xml version="1.0"?><desclist>
            <desc><propname>takemode</propname><attribute>getset</attribute><value>P</value><enum>iAuto P A S M ART movie</enum></desc>
            <desc><propname>shutspeedvalue</propname><attribute>get</attribute><value>1/250</value><enum>60&quot; 1/250 1/8000</enum></desc>
            <desc><propname>touchactiveframe</propname><attribute>get</attribute><value>0034x0102x0571x0274</value></desc>
            </desclist>"""
        val p = Prop.parse(xml)
        assertEquals(listOf("takemode", "shutspeedvalue", "touchactiveframe"), p.map { it.name })
        assertTrue(p[0].settable)
        assertEquals(listOf("iAuto", "P", "A", "S", "M", "ART", "movie"), p[0].choices)
        assertFalse(p[1].settable)
        assertEquals("60\"", p[1].choices[0])
        assertTrue(p[2].choices.isEmpty())
    }

    @Test
    fun readsTheLiveViewSizes() {
        val xml = """<oishare><cgi name="get_imglist"><http_method type="get"/></cgi><cgi name="switch_cammode">
            <http_method type="get"><cmd1 name="mode"><param1 name="play"/><param1 name="rec"><cmd2 name="lvqty">
            <param2 name="1280x0960"/><param2 name="0320x0240"/><param2 name="0640x0480"/></cmd2></param1></cmd1>
            </http_method></cgi><cgi name="x"><param name="9999x9999"/></cgi></oishare>"""
        assertEquals(listOf("0320x0240", "0640x0480", "1280x0960"), Camera.liveSizesIn(xml))
        assertEquals("0005x0480", Camera.point(5, 480))
    }
}
