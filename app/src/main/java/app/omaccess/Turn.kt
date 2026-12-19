package app.omaccess

import android.graphics.Bitmap
import android.graphics.Matrix

/**
 * turning a picture the way its EXIF Orientation says (`Exif.orientation`: 1 to 8, where 0 and 1 leave it be). a
 * camera held upright still stores the picture as the sensor saw it, on its side; Android's decoder doesn't turn it.
 */
object Turn {
    /** [m] set to turn (and for 2, 4, 5 and 7 also mirror) a picture about the origin */
    fun matrix(o: Int, m: Matrix): Matrix {
        when (o) {
            2 -> m.setScale(-1f, 1f)
            3 -> m.setRotate(180f)
            4 -> m.setRotate(180f).also { m.postScale(-1f, 1f) }
            5 -> m.setRotate(90f).also { m.postScale(-1f, 1f) }
            6 -> m.setRotate(90f)
            7 -> m.setRotate(-90f).also { m.postScale(-1f, 1f) }
            8 -> m.setRotate(-90f)
            else -> m.reset()
        }
        return m
    }

    /** an upright copy of a small picture (a thumbnail); [b] itself if it is upright already */
    fun upright(b: Bitmap, o: Int): Bitmap =
        if (o <= 1) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, matrix(o, Matrix()), true)
}
