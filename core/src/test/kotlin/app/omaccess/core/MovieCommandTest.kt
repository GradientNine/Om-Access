package app.omaccess.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MovieCommandTest {
    private fun list(takemisc: List<String>) =
        "<oishare><cgi name=\"exec_takemotion\"><http_method type=\"get\"><cmd1 name=\"com\">" +
            listOf("assignafframe", "starttake", "stoptake").joinToString("") { "<param1 name=\"$it\"/>" } +
            "</cmd1></http_method></cgi><cgi name=\"exec_takemisc\"><http_method type=\"get\"><cmd1 name=\"com\">" +
            takemisc.joinToString("") { "<param1 name=\"$it\"/>" } + "</cmd1></http_method></cgi></oishare>"

    @Test
    fun noneOnAnE_M1() {
        val c = Camera()
        c.commandXml = list(listOf("startliveview", "stopliveview", "getrecview"))
        assertEquals(listOf("assignafframe", "starttake", "stoptake"), c.paramsOf("exec_takemotion"))
        assertNull(c.movieCommand)
    }

    @Test
    fun aRecordPairIsFound() {
        val c = Camera()
        c.commandXml = list(listOf("startliveview", "stopliveview", "startmovierec", "stopmovierec"))
        assertEquals(Triple("exec_takemisc", "startmovierec", "stopmovierec"), c.movieCommand)
    }
}
