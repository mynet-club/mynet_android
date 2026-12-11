package club.mynet.gnb

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean

class QrScanActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SCAN_RESULT = "SCAN_RESULT"
    }

    private lateinit var textureView: TextureView
    private lateinit var torchBtn: Button

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var torchEnabled = false
    private val decoded = AtomicBoolean(false)
    private var lastDecodeMs = 0L

    private val qrReader = MultiFormatReader().apply {
        val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java)
        hints[DecodeHintType.POSSIBLE_FORMATS] = listOf(BarcodeFormat.QR_CODE)
        hints[DecodeHintType.TRY_HARDER] = true
        setHints(hints)
    }

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            tryOpenCamera()
        } else {
            Toast.makeText(this, "未授予相机权限，可点击下方「相册选图」识别二维码", Toast.LENGTH_LONG).show()
        }
    }

    private val galleryPickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) decodeFromGallery(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        window.statusBarColor = Color.BLACK
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        textureView = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    checkPermAndOpenCamera()
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        root.addView(textureView)

        val overlay = ScanOverlayView(this)
        root.addView(overlay)

        // Top bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        val backBtn = Button(this).apply {
            text = "‹ 返回"
            textSize = 14f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#66000000", 18)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { finish() }
        }
        val titleTv = TextView(this).apply {
            text = "扫描设备二维码"
            textSize = 16.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(1))
        }
        topBar.addView(backBtn)
        topBar.addView(titleTv)
        topBar.addView(spacer)
        root.addView(topBar)

        // Bottom controls
        val bottomCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(12), dp(24), dp(24))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }
        bottomCol.addView(TextView(this).apply {
            text = "将 MyNet 控制台设备二维码放入框内自动识别"
            textSize = 13f
            setTextColor(Color.parseColor("#E2E8F0"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(16))
        })

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        torchBtn = Button(this).apply {
            text = "手电筒"
            textSize = 13.5f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#881E293B", 20)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(16) }
            setOnClickListener { toggleTorch() }
        }
        val galleryBtn = Button(this).apply {
            text = "相册选图"
            textSize = 13.5f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#CC2563EB", 20)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            setOnClickListener { galleryPickerLauncher.launch("image/*") }
        }
        btnRow.addView(torchBtn)
        btnRow.addView(galleryBtn)
        bottomCol.addView(btnRow)
        root.addView(bottomCol)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(dp(12), bars.top + dp(10), dp(12), dp(10))
            bottomCol.setPadding(dp(24), dp(12), dp(24), bars.bottom + dp(24))
            insets
        }

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        startBgThread()
        if (textureView.isAvailable) {
            checkPermAndOpenCamera()
        }
    }

    override fun onPause() {
        closeCamera()
        stopBgThread()
        super.onPause()
    }

    private fun startBgThread() {
        bgThread = HandlerThread("QrCameraThread").also { it.start() }
        bgHandler = Handler(bgThread!!.looper)
    }

    private fun stopBgThread() {
        bgThread?.quitSafely()
        runCatching { bgThread?.join(500) }
        bgThread = null
        bgHandler = null
    }

    private fun checkPermAndOpenCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            tryOpenCamera()
        } else {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryOpenCamera() {
        if (cameraDevice != null) return
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val camId = cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: cm.cameraIdList.firstOrNull() ?: return

        val chars = cm.getCameraCharacteristics(camId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: arrayOf(Size(640, 480))
        val targetSize = yuvSizes
            .filter { it.width in 640..1280 && it.height in 480..960 }
            .minByOrNull { Math.abs(it.width - 960) }
            ?: yuvSizes.minByOrNull { it.width * it.height }
            ?: Size(640, 480)

        imageReader?.close()
        imageReader = ImageReader.newInstance(targetSize.width, targetSize.height, ImageFormat.YUV_420_888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    processYuvImage(img)
                } finally {
                    img.close()
                }
            }, bgHandler)
        }

        runCatching {
            cm.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startPreview(camera, targetSize)
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, bgHandler)
        }.onFailure {
            runOnUiThread { Toast.makeText(this, "打开相机失败: ${it.message}", Toast.LENGTH_SHORT).show() }
        }
    }

    private fun startPreview(camera: CameraDevice, size: Size) {
        val st = textureView.surfaceTexture ?: return
        st.setDefaultBufferSize(size.width, size.height)
        val previewSurface = Surface(st)
        val analysisSurface = imageReader?.surface ?: return

        runCatching {
            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                addTarget(analysisSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            previewRequestBuilder = req
            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(previewSurface, analysisSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) return
                        captureSession = session
                        runCatching { session.setRepeatingRequest(req.build(), null, bgHandler) }
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {}
                },
                bgHandler
            )
        }
    }

    private fun toggleTorch() {
        val session = captureSession ?: return
        val req = previewRequestBuilder ?: return
        torchEnabled = !torchEnabled
        req.set(
            CaptureRequest.FLASH_MODE,
            if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
        )
        runCatching { session.setRepeatingRequest(req.build(), null, bgHandler) }
        torchBtn.text = if (torchEnabled) "关闭手电" else "手电筒"
        torchBtn.background = roundBg(if (torchEnabled) "#CCF59E0B" else "#881E293B", 20)
    }

    private fun processYuvImage(image: Image) {
        if (decoded.get()) return
        val now = System.currentTimeMillis()
        if (now - lastDecodeMs < 150) return
        lastDecodeMs = now

        val yPlane = image.planes[0]
        val w = image.width
        val h = image.height
        val rowStride = yPlane.rowStride
        val buf = yPlane.buffer
        val data = ByteArray(w * h)
        if (rowStride == w) {
            buf.get(data, 0, w * h)
        } else {
            val rowBuf = ByteArray(rowStride)
            for (row in 0 until h) {
                val len = if (row == h - 1) minOf(rowStride, buf.remaining()) else rowStride
                buf.get(rowBuf, 0, len)
                System.arraycopy(rowBuf, 0, data, row * w, minOf(w, len))
            }
        }

        val source = PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val text = runCatching { qrReader.decodeWithState(bitmap).text }.getOrNull()
        qrReader.reset()

        if (!text.isNullOrBlank() && decoded.compareAndSet(false, true)) {
            runOnUiThread {
                setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_SCAN_RESULT, text))
                finish()
            }
        }
    }

    private fun decodeFromGallery(uri: Uri) {
        Thread {
            val text = runCatching {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                var sample = 1
                while (opts.outWidth / sample > 1400 || opts.outHeight / sample > 1400) sample *= 2
                val loadOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, loadOpts) }
                    ?: return@runCatching null
                val pixels = IntArray(bmp.width * bmp.height)
                bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                val source = RGBLuminanceSource(bmp.width, bmp.height, pixels)
                val res = qrReader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
                qrReader.reset()
                bmp.recycle()
                res
            }.getOrNull()

            runOnUiThread {
                if (!text.isNullOrBlank()) {
                    setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_SCAN_RESULT, text))
                    finish()
                } else {
                    Toast.makeText(this, "未在所选图片中识别到二维码", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun closeCamera() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
    }

    private fun roundBg(hex: String, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(hex))
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private inner class ScanOverlayView(context: Context) : View(context) {
        private val scrimPaint = Paint().apply { color = Color.parseColor("#88000000") }
        private val clearPaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
        private val borderPaint = Paint().apply {
            color = Color.parseColor("#3B82F6")
            style = Paint.Style.STROKE
            strokeWidth = dp(3).toFloat()
            strokeCap = Paint.Cap.ROUND
            isAntiAlias = true
        }

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
            val boxSize = minOf(width * 0.68f, dp(260).toFloat())
            val left = (width - boxSize) / 2f
            val top = (height - boxSize) / 2f - dp(24)
            val rect = RectF(left, top, left + boxSize, top + boxSize)
            canvas.drawRoundRect(rect, dp(16).toFloat(), dp(16).toFloat(), clearPaint)

            // Four corner brackets
            val corner = dp(24).toFloat()
            // Top-left
            canvas.drawLine(rect.left, rect.top + corner, rect.left, rect.top, borderPaint)
            canvas.drawLine(rect.left, rect.top, rect.left + corner, rect.top, borderPaint)
            // Top-right
            canvas.drawLine(rect.right - corner, rect.top, rect.right, rect.top, borderPaint)
            canvas.drawLine(rect.right, rect.top, rect.right, rect.top + corner, borderPaint)
            // Bottom-left
            canvas.drawLine(rect.left, rect.bottom - corner, rect.left, rect.bottom, borderPaint)
            canvas.drawLine(rect.left, rect.bottom, rect.left + corner, rect.bottom, borderPaint)
            // Bottom-right
            canvas.drawLine(rect.right - corner, rect.bottom, rect.right, rect.bottom, borderPaint)
            canvas.drawLine(rect.right, rect.bottom, rect.right, rect.bottom - corner, borderPaint)
        }
    }
}
