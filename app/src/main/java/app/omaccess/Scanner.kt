package app.omaccess

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import android.view.TextureView
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.max

/** reads a QR code out of a picture's brightness (one byte a pixel, rows packed), with ZXing's QR reader alone */
object Qr {
    private val reader = QRCodeReader()
    private val hints = mapOf(DecodeHintType.TRY_HARDER to true)

    @Synchronized
    fun decode(luma: ByteArray, w: Int, h: Int): String? = try {
        reader.decode(BinaryBitmap(HybridBinarizer(PlanarYUVLuminanceSource(luma, w, h, 0, 0, w, h, false))), hints).text
    } catch (e: ReaderException) {
        null
    } finally {
        reader.reset()
    }
}

/**
 * the phone's camera, looking for a QR code: a live picture in [view] and, about eight times a second, the latest
 * frame's brightness handed to [Qr]. Camera2 straight from the platform: the picture goes to the screen without
 * passing through the app, and the frames for reading come at a modest 1280 x 720 or so, copied into one reused
 * array. everything camera-side runs on its own thread; [found] and [failed] are called on the main thread.
 * the caller checks the camera permission first.
 */
class Scanner(
    private val view: TextureView,
    private val found: (String) -> Unit,
    private val failed: (String) -> Unit,
) : TextureView.SurfaceTextureListener {
    private val cm = view.context.getSystemService(CameraManager::class.java)
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    // the camera's side, touched only on its thread
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var luma = ByteArray(0)
    private var lastScan = 0L
    @Volatile private var live = false

    // what the picture needs to sit upright on screen, set before the main thread is asked to use it
    @Volatile private var size: Size? = null
    @Volatile private var sensor = 90

    fun start() {
        if (thread != null) return
        val t = HandlerThread("scan").apply { start() }
        thread = t
        handler = Handler(t.looper)
        live = true
        view.surfaceTextureListener = this
        if (view.isAvailable) handler?.post { open() }
    }

    fun stop() {
        if (thread == null) return
        live = false
        val h = handler
        val t = thread
        handler = null
        thread = null
        h?.post {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            session = null
            device = null
            reader = null
            t?.quitSafely()
        }
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
        handler?.post { open() }
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = transform()

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        stop()
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    private fun fail(why: String) {
        Logbook.add("QR camera: $why")
        Jobs.ui { if (live) failed(why) }
    }

    /** the back camera if there is one, else any */
    private fun pick(): String? {
        val ids = cm.cameraIdList
        return ids.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
            ?: ids.firstOrNull()
    }

    /** a size both the screen's picture and the frames for reading can have: near 1280 x 720, landscape */
    private fun choose(yuv: Array<Size>, screen: Array<Size>): Size {
        val both = yuv.filter { y -> screen.any { it == y } && y.width <= 1920 && y.width >= y.height }
        val pool = both.ifEmpty { yuv.filter { it.width <= 1920 }.ifEmpty { yuv.toList() } }
        return pool.minBy { abs(it.width * it.height - 1280 * 720) }
    }

    @SuppressLint("MissingPermission") // the connect window checks it before starting
    private fun open() {
        if (!live || device != null) return
        try {
            val id = pick() ?: return fail("this phone has no camera")
            val ch = cm.getCameraCharacteristics(id)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return fail("the camera gave no picture sizes")
            val sz = choose(map.getOutputSizes(ImageFormat.YUV_420_888), map.getOutputSizes(SurfaceTexture::class.java))
            sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            size = sz
            val af = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                ?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true
            Jobs.ui { transform() }
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (!live) {
                        d.close()
                        return
                    }
                    device = d
                    begin(d, sz, af)
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (device === d) device = null
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    if (device === d) device = null
                    fail(if (error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE) "another app is using the camera" else "the camera stopped (error $error)")
                }
            }, handler)
        } catch (e: Exception) {
            fail("the camera couldn't be opened (${e.message ?: e.javaClass.simpleName})")
        }
    }

    private fun begin(d: CameraDevice, sz: Size, af: Boolean) {
        val h = handler ?: return
        val st = view.surfaceTexture ?: return
        st.setDefaultBufferSize(sz.width, sz.height)
        val screen = Surface(st)
        val r = ImageReader.newInstance(sz.width, sz.height, ImageFormat.YUV_420_888, 2)
        r.setOnImageAvailableListener({ frame(it) }, h)
        reader = r
        val run = Executor { h.post(it) }
        val outs = listOf(OutputConfiguration(screen), OutputConfiguration(r.surface))
        try {
            d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, run, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!live) {
                        s.close()
                        return
                    }
                    session = s
                    try {
                        val rq = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(screen)
                            addTarget(r.surface)
                            if (af) set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }
                        s.setRepeatingRequest(rq.build(), null, h)
                    } catch (e: Exception) {
                        fail("the camera wouldn't start (${e.message ?: e.javaClass.simpleName})")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) = fail("the camera wouldn't start")
            }))
        } catch (e: Exception) {
            fail("the camera wouldn't start (${e.message ?: e.javaClass.simpleName})")
        }
    }

    /** the newest frame, at most every [SCAN_MS]: its brightness copied out, the frame handed back, then read */
    private fun frame(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        val w = img.width
        val h = img.height
        try {
            val now = SystemClock.uptimeMillis()
            if (now - lastScan < SCAN_MS) return
            lastScan = now
            val plane = img.planes[0]
            val buf = plane.buffer
            val stride = plane.rowStride
            if (luma.size != w * h) luma = ByteArray(w * h)
            if (stride == w) buf.get(luma, 0, w * h)
            else for (y in 0 until h) {
                buf.position(y * stride)
                buf.get(luma, y * w, w)
            }
        } finally {
            img.close()
        }
        val text = Qr.decode(luma, w, h) ?: return
        Jobs.ui { if (live) found(text) }
    }

    /**
     * the picture upright and filling the view, cropped rather than squeezed. the view stretches the camera's picture
     * (already turned upright for the phone's natural way up) to its own shape; this undoes the stretch, turns it
     * for the way the screen is turned now, and scales it to cover.
     */
    private fun transform() {
        val sz = size ?: return
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val rot = (view.display?.rotation ?: Surface.ROTATION_0) * 90
        val side = sensor % 180 == 90
        val dw = (if (side) sz.height else sz.width).toFloat()
        val dh = (if (side) sz.width else sz.height).toFloat()
        val sw = if (rot % 180 == 90) dh else dw
        val sh = if (rot % 180 == 90) dw else dh
        val cx = vw / 2
        val cy = vh / 2
        val m = Matrix()
        m.setScale(dw / vw, dh / vh, cx, cy)
        m.postRotate(-rot.toFloat(), cx, cy)
        val s = max(vw / sw, vh / sh)
        m.postScale(s, s, cx, cy)
        view.setTransform(m)
    }

    private companion object {
        const val SCAN_MS = 120L
    }
}
