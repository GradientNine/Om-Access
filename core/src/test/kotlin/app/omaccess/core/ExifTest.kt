package app.omaccess.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

class ExifTest {
    /** a TIFF block whose first IFD holds a few entries, the orientation among them (or not, for 0) */
    private fun tiff(order: ByteOrder, orientation: Int, magic: Int = 42): ByteArray {
        val tags = listOf(0x010F to 7, 0x0110 to 3) + (if (orientation != 0) listOf(0x0112 to orientation) else emptyList())
        val b = ByteBuffer.allocate(8 + 2 + 12 * tags.size + 4).order(order)
        b.put(if (order == ByteOrder.LITTLE_ENDIAN) "II".toByteArray() else "MM".toByteArray())
        b.putShort(magic.toShort()).putInt(8).putShort(tags.size.toShort())
        for ((tag, v) in tags) b.putShort(tag.toShort()).putShort(3).putInt(1).putShort(v.toShort()).putShort(0)
        b.putInt(0)
        return b.array()
    }

    /** a JPEG's start as a camera writes it: the EXIF block (APP1) first */
    private fun jpeg(tiff: ByteArray?): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        // a JFIF block first, as some writers put one, to be stepped over
        out.write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0, 6, 'J'.code.toByte(), 'F'.code.toByte(), 0, 0))
        if (tiff != null) {
            val body = "Exif\u0000\u0000".toByteArray() + tiff
            out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), ((body.size + 2) shr 8).toByte(), (body.size + 2).toByte()))
            out.write(body)
        }
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 2, 1, 2, 3))
        return out.toByteArray()
    }

    @Test
    fun readsTheOrientation() {
        assertEquals(6, Exif.orientation(jpeg(tiff(ByteOrder.LITTLE_ENDIAN, 6))))
        assertEquals(8, Exif.orientation(jpeg(tiff(ByteOrder.BIG_ENDIAN, 8))))
        assertEquals(1, Exif.orientation(jpeg(tiff(ByteOrder.LITTLE_ENDIAN, 1))))
        // a RAW (ORF): TIFF with its own magic number
        assertEquals(6, Exif.orientation(tiff(ByteOrder.LITTLE_ENDIAN, 6, magic = 0x4F52)))
    }

    @Test
    fun zeroWhenThereIsNone() {
        assertEquals(0, Exif.orientation(jpeg(null)))
        assertEquals(0, Exif.orientation(jpeg(tiff(ByteOrder.LITTLE_ENDIAN, 0))))
        assertEquals(0, Exif.orientation(ByteArray(64)))
        // cut short in the middle of the entries: nothing read past the end
        val whole = jpeg(tiff(ByteOrder.LITTLE_ENDIAN, 6))
        assertEquals(0, Exif.orientation(whole, 40))
        // a RAW whose header points past what was read
        assertEquals(0, Exif.orientation(byteArrayOf(0x49, 0x49, 0x52, 0x4F, 0x7F, 0x7F, 0x7F, 0x7F, 0, 0)))
    }
}
