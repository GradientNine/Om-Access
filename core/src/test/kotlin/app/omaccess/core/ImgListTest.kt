package app.omaccess.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImgListTest {
    @Test
    fun parsesTheCameraListing() {
        val body = "VER_100\r\n/DCIM,100OLYMP,0,16,19841,0\r\n/DCIM/100OLYMP,P1010001.JPG,5402124,0,19825,37468\r\n" +
            "/DCIM/100OLYMP,P1010001.ORF,15802124,0,19825,37468\r\nnot,a,line\r\n"
        val e = ImgList.parse(body)
        assertEquals(3, e.size)
        assertTrue(e[0].isDir)
        assertEquals("/DCIM/100OLYMP/P1010001.JPG", e[1].path)
        assertEquals(5402124L, e[1].size)
        // 19825 = 2018-11-17, 37468 = 18:18:56
        assertEquals("2018-11-17T18:18:56", e[1].taken.toString())
        assertTrue(e[2].isRaw)
    }

    @Test
    fun nameWithACommaKeepsItsComma() {
        val e = ImgList.parse("/DCIM/100OLYMP,A,B.JPG,10,0,19825,37468")
        assertEquals("A,B.JPG", e.single().name)
    }

    @Test
    fun badDateIsNull() {
        assertNull(Entry("/DCIM", "X.JPG", 1, 0, 0, 0).taken)
    }

    @Test
    fun groupsRawAndJpegIntoOneShotNewestFirst() {
        val e = ImgList.parse(
            "/DCIM/100OLYMP,P1010001.JPG,1,0,19825,37468\n/DCIM/100OLYMP,P1010001.ORF,2,0,19825,37468\n" +
                "/DCIM/100OLYMP,P1010002.JPG,3,0,19825,37470\n/DCIM/100OLYMP,P1010003.MOV,4,0,19826,0",
        )
        val s = Shot.group(e)
        assertEquals(listOf("MOV", "JPG", "RAW+JPG"), s.map { it.label })
        assertEquals("P1010001.JPG", s[2].face.name)
    }
}
