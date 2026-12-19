package app.omaccess.core

import java.time.LocalDateTime

/**
 * one line of get_imglist.cgi: `/DCIM/100OLYMP,P1010001.JPG,5402124,0,19825,37468`
 * (folder, name, size in bytes, attribute, then the date and time packed the way FAT packs them)
 */
data class Entry(
    val dir: String,
    val name: String,
    val size: Long,
    val attr: Int,
    /** FAT date: bits 15-9 year since 1980, 8-5 month, 4-0 day */
    val date: Int,
    /** FAT time: bits 15-11 hour, 10-5 minute, 4-0 seconds / 2 */
    val time: Int,
) {
    // worked out once: the gallery reads these for every tile on every frame
    val path = if (dir.endsWith("/")) dir + name else "$dir/$name"
    val isDir = attr and 0x10 != 0
    val ext = name.substringAfterLast('.', "").uppercase()
    val base get() = name.substringBeforeLast('.')
    val isRaw = ext in RAW
    val isVideo = ext in VIDEO
    val isJpeg = ext == "JPG" || ext == "JPEG"

    /** one number that orders files by when they were taken (date, then time) */
    val stamp get() = (date.toLong() shl 16) or time.toLong()

    /** when it was taken by the camera's clock (which has no time zone), or null if the camera gave no valid date */
    val taken: LocalDateTime?
        get() = runCatching {
            LocalDateTime.of(
                1980 + (date shr 9 and 0x7f), date shr 5 and 0xf, date and 0x1f,
                time shr 11 and 0x1f, time shr 5 and 0x3f, (time and 0x1f) * 2,
            )
        }.getOrNull()

    /** a key that changes if the file does: the same name on a reformatted card is another photo */
    val key = "$path|$size|$date|$time"

    companion object {
        val RAW = setOf("ORF", "ORI")
        val VIDEO = setOf("MOV", "MP4", "AVI")
    }
}

object ImgList {
    /**
     * the body of get_imglist.cgi. the first line is a version ("VER_100"), then one entry a line. lines that don't
     * parse are skipped, so a camera that adds a field later still lists.
     */
    fun parse(body: String): List<Entry> {
        val out = ArrayList<Entry>()
        for (raw in body.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("VER_")) continue
            val f = line.split(',')
            if (f.size < 6) continue
            // a name could hold a comma: the last four fields are numbers, the first is the folder, the rest the name
            val n = f.size
            val size = f[n - 4].trim().toLongOrNull() ?: continue
            val attr = f[n - 3].trim().toIntOrNull() ?: continue
            val date = f[n - 2].trim().toIntOrNull() ?: continue
            val time = f[n - 1].trim().toIntOrNull() ?: continue
            out += Entry(f[0].trim(), f.subList(1, n - 4).joinToString(","), size, attr, date, time)
        }
        return out
    }
}

/**
 * one shot: the files the camera wrote for one press of the shutter (P1010001.JPG and P1010001.ORF for RAW+JPEG), or
 * a video. the gallery shows one tile per shot.
 */
class Shot(val files: List<Entry>) {
    val jpeg = files.firstOrNull { it.isJpeg }
    val raw = files.firstOrNull { it.isRaw }
    val video = files.firstOrNull { it.isVideo }

    /** the file whose thumbnail stands for the shot: the JPEG, else the RAW, else whatever there is */
    val face = jpeg ?: raw ?: files.first()
    val stamp = files.maxOf { it.stamp }

    /** "JPG", "RAW", "RAW+JPG", "MOV" …: what the shot holds */
    val label: String = when {
        video != null -> video.ext
        raw != null && jpeg != null -> "RAW+JPG"
        raw != null -> "RAW"
        jpeg != null -> "JPG"
        else -> face.ext
    }

    companion object {
        /** groups files by folder and name (without extension), newest shot first */
        fun group(entries: List<Entry>): List<Shot> {
            val m = LinkedHashMap<String, MutableList<Entry>>()
            for (e in entries) if (!e.isDir) m.getOrPut(e.dir + "/" + e.base) { ArrayList(2) } += e
            val out = ArrayList<Shot>(m.size)
            for (v in m.values) out += Shot(v)
            // newest first; same time: the higher file number (P1010009 after P1010008) is the later one
            out.sortWith(compareByDescending<Shot> { it.stamp }.thenByDescending { it.face.dir }.thenByDescending { it.face.name })
            return out
        }
    }
}
