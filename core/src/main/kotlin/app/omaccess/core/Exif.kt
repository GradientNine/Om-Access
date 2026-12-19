package app.omaccess.core

/**
 * the one EXIF field the app needs: Orientation (tag 0x0112 in the first IFD). a camera stores a picture taken
 * upright as it came off the sensor, on its side, and notes here how it should be turned; Android's decoder ignores
 * it, so the app turns the picture itself.
 */
object Exif {
    /**
     * the Orientation in the first [n] bytes of [b]: a JPEG (its EXIF block, APP1) or a TIFF-based RAW (ORF: its
     * header). 1 to 8 as EXIF has it; 0 if there is no such field, or no EXIF at all.
     */
    fun orientation(b: ByteArray, n: Int = b.size): Int {
        val end = minOf(n, b.size)
        if (end < 8) return 0
        if (u8(b, 0) == 0xFF && u8(b, 1) == 0xD8) {
            // the segments before the picture data; the EXIF block is one of the first
            var i = 2
            while (i + 4 <= end && u8(b, i) == 0xFF) {
                val m = u8(b, i + 1)
                if (m == 0xDA || m == 0xD9) break
                val len = (u8(b, i + 2) shl 8) or u8(b, i + 3)
                if (len < 2) break
                if (m == 0xE1 && i + 10 <= end && b[i + 4] == 'E'.code.toByte() && b[i + 5] == 'x'.code.toByte() &&
                    b[i + 6] == 'i'.code.toByte() && b[i + 7] == 'f'.code.toByte()
                ) return tiff(b, i + 10, minOf(end, i + 2 + len))
                i += 2 + len
            }
            return 0
        }
        return tiff(b, 0, end)
    }

    /** the Orientation in the TIFF structure at [at] (its own byte order; any magic number, as ORF's is not 42) */
    private fun tiff(b: ByteArray, at: Int, end: Int): Int {
        if (at + 8 > end) return 0
        val le = when {
            b[at] == 'I'.code.toByte() && b[at + 1] == 'I'.code.toByte() -> true
            b[at] == 'M'.code.toByte() && b[at + 1] == 'M'.code.toByte() -> false
            else -> return 0
        }
        val ifd = at.toLong() + u32(b, at + 4, le)
        if (ifd < at + 8 || ifd + 2 > end) return 0
        val count = u16(b, ifd.toInt(), le)
        var e = ifd.toInt() + 2
        repeat(count) {
            if (e + 12 > end) return 0
            if (u16(b, e, le) == 0x0112) {
                // SHORT, one of it, kept in the entry itself
                val v = u16(b, e + 8, le)
                return if (v in 1..8) v else 1
            }
            e += 12
        }
        return 0
    }

    /** whether pictures with this orientation stand on their side (width and height trade places once turned) */
    fun sideways(o: Int) = o in 5..8

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    private fun u16(b: ByteArray, i: Int, le: Boolean) =
        if (le) u8(b, i) or (u8(b, i + 1) shl 8) else (u8(b, i) shl 8) or u8(b, i + 1)

    private fun u32(b: ByteArray, i: Int, le: Boolean): Long =
        if (le) (u16(b, i, true).toLong() or (u16(b, i + 2, true).toLong() shl 16))
        else ((u16(b, i, false).toLong() shl 16) or u16(b, i + 2, false).toLong())
}
