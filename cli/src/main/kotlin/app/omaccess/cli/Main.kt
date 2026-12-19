package app.omaccess.cli

import app.omaccess.core.Camera
import app.omaccess.core.Shot
import java.io.File

/*
 * om-access from a computer, for trying the camera code without the app:
 *   info | list | thumb PATH OUT | resized PATH OUT [SIZE] | get PATH OUT | sync DIR [jpeg|raw|both]
 * the camera is at 192.168.0.10 unless OM_HOST says otherwise (the fake camera: OM_HOST=127.0.0.1:8010)
 */
fun main(args: Array<String>) {
    val cam = Camera(System.getenv("OM_HOST") ?: Camera.DEFAULT_HOST)
    val cmd = args.firstOrNull() ?: "info"
    val info = cam.connect()
    when (cmd) {
        "info" -> println("model=${info.model} commands=${info.commands.sorted()}")
        "list" -> {
            val shots = Shot.group(cam.listAll())
            for (s in shots) println("%-8s %-28s %s %,d".format(s.label, s.face.path, s.face.taken, s.files.sumOf { it.size }))
            println("${shots.size} shots")
        }
        "thumb" -> File(args[2]).writeBytes(cam.thumbnail(args[1]))
        "resized" -> File(args[2]).writeBytes(cam.resized(args[1], args.getOrNull(3)?.toInt() ?: 2048))
        "get" -> File(args[2]).outputStream().use { println("${cam.download(args[1], it)} bytes") }
        "sync" -> {
            val dir = File(args[1]).apply { mkdirs() }
            val kind = args.getOrNull(2) ?: "jpeg"
            val buf = ByteArray(256 * 1024)
            var got = 0
            var bytes = 0L
            val t0 = System.nanoTime()
            for (s in Shot.group(cam.listAll())) {
                val files = when (kind) {
                    "raw" -> listOfNotNull(s.raw ?: s.video ?: s.jpeg)
                    "both" -> s.files
                    else -> listOfNotNull(s.jpeg ?: s.video ?: s.raw)
                }
                for (e in files) {
                    val f = File(dir, e.name)
                    if (f.length() == e.size) continue
                    val part = File(dir, e.name + ".part")
                    part.outputStream().use { bytes += cam.download(e.path, it, buf) }
                    part.renameTo(f)
                    got++
                }
            }
            val s = (System.nanoTime() - t0) / 1e9
            println("%d files, %,d bytes in %.1f s".format(got, bytes, s))
        }
        else -> error("unknown command $cmd")
    }
}
