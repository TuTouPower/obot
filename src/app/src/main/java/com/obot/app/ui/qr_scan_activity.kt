package com.obot.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.hardware.Camera
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.obot.app.R
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * App 内扫码：系统相机预览 + 纯本地 ZXing core QR 解码，零 GMS、零联网。
 * 只接受能解析成板 MAC 的二维码（明文 MAC 或 `obot://` 参数），
 * 取消、超时或无相机权限时返回取消，由设置页回退到 `obot-*` 尾号候选列表。
 */
class QrScanActivity : AppCompatActivity(), SurfaceHolder.Callback {
    private var camera: Camera? = null
    private var surfaceView: SurfaceView? = null
    private val decoding = AtomicBoolean(false)
    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
            ),
        )
    }
    private var decodeThread: HandlerThread? = null
    private var decodeHandler: Handler? = null

    @Volatile
    private var lastDecodeAtMs = 0L

    @Volatile
    private var finished = false

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            surfaceView?.holder?.let { if (it.surface?.isValid == true) openAndStart() }
        } else {
            finishWithReason(REASON_NO_PERMISSION)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val sheet = intent.getBooleanExtra(EXTRA_SHEET, false)
        if (sheet) setTheme(R.style.Theme_Obot_Transient)
        super.onCreate(savedInstanceState)
        if (sheet) {
            window.setGravity(Gravity.BOTTOM)
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.58).toInt())
            window.setDimAmount(0.4f)
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setFinishOnTouchOutside(true)
        }
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val root = FrameLayout(this)
        val preview = SurfaceView(this).also {
            it.holder.addCallback(this)
            root.addView(
                it,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        surfaceView = preview
        root.addView(
            CornerFrameView(this),
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(4), dp(4), dp(16), dp(4))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(56),
                Gravity.TOP,
            )
        }
        val backButton = ImageButton(this).apply {
            setImageResource(R.drawable.ic_nav_back_on_dark)
            contentDescription = "返回"
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { finishWithReason(REASON_USER_CANCEL) }
        }
        topBar.addView(backButton)
        topBar.addView(TextView(this).apply {
            text = "扫码连接"
            textSize = 17f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        root.addView(topBar)
        val hint = TextView(this).apply {
            text = "对准设备上的配对二维码\n（识别到板 MAC 后自动拉起系统配对弹窗）"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999).toFloat()
                setColor(0x99000000.toInt())
            }
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        root.addView(
            hint,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = dp(28) },
        )
        setContentView(root)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        decodeThread?.quitSafely()
        decodeThread = null
        decodeHandler = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (camera == null &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            surfaceView?.holder?.surface?.isValid == true
        ) {
            openAndStart()
        }
    }

    override fun onPause() {
        releaseCamera()
        super.onPause()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            openAndStart()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        releaseCamera()
    }

    @SuppressLint("MissingPermission")
    private fun openAndStart() {
        if (camera != null || finished) return
        val holder = surfaceView?.holder ?: return
        try {
            val opened = Camera.open()
            val params = opened.parameters
            val target = params.supportedPreviewSizes
                ?.filter { it.width >= 640 && it.height >= 480 }
                ?.minByOrNull { kotlin.math.abs(it.width - 1280) + kotlin.math.abs(it.height - 720) }
            if (target != null) {
                params.setPreviewSize(target.width, target.height)
                opened.parameters = params
            }
            val width = target?.width ?: 1280
            val height = target?.height ?: 720
            opened.setDisplayOrientation(
                if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) 90 else 0,
            )
            opened.setPreviewDisplay(holder)
            if (decodeHandler == null) {
                decodeThread = HandlerThread("qr-decode").apply { start() }
                decodeHandler = Handler(decodeThread!!.looper)
            }
            val frameBytes = width * height * 3 / 2
            opened.addCallbackBuffer(ByteArray(frameBytes))
            opened.setPreviewCallbackWithBuffer({ data, _ ->
                if (data != null && !finished) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastDecodeAtMs >= DECODE_INTERVAL_MS &&
                        decoding.compareAndSet(false, true)
                    ) {
                        lastDecodeAtMs = now
                        val frameCopy = data.copyOf()
                        val posted = decodeHandler?.post {
                            try {
                                decodeFrame(frameCopy, width, height)
                            } finally {
                                decoding.set(false)
                            }
                        } ?: false
                        if (!posted) {
                            try {
                                decodeFrame(frameCopy, width, height)
                            } finally {
                                decoding.set(false)
                            }
                        }
                    }
                }
                runCatching { opened.addCallbackBuffer(data ?: ByteArray(frameBytes)) }
            })
            opened.startPreview()
            camera = opened
        } catch (_: Exception) {
            runCatching { camera?.release() }
            camera = null
            finishWithReason(REASON_NO_CAMERA)
        }
    }

    /** Runs on the decode thread; gating happens in the preview callback. */
    private fun decodeFrame(data: ByteArray, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val source = PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
        val result = runCatching { reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))) }.getOrNull()
        val payload = result?.text?.let { PairingQrPayload.parse(it) } ?: return
        runOnUiThread { finishWithResult(payload.address) }
    }

    private fun finishWithResult(address: String) {
        if (finished) return
        finished = true
        setResult(RESULT_OK, intentFor(address))
        finish()
    }

    private fun finishWithReason(reason: String) {
        if (finished) return
        finished = true
        setResult(RESULT_CANCELED, intentFor(null).putExtra(EXTRA_REASON, reason))
        finish()
    }

    private fun intentFor(address: String?) = android.content.Intent().apply {
        address?.let { putExtra(EXTRA_MAC, it) }
    }

    private fun releaseCamera() {
        val current = camera ?: return
        camera = null
        runCatching { current.setPreviewCallbackWithBuffer(null) }
        runCatching { current.stopPreview() }
        runCatching { current.release() }
    }

    /** Centered viewfinder corner brackets. */
    private class CornerFrameView(context: Context) : View(context) {
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val density = resources.displayMetrics.density
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                strokeWidth = 3 * density
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                alpha = 220
            }
            val size = min(width, height) * 0.72f
            val left = (width - size) / 2f
            val top = (height - size) / 2f
            val right = left + size
            val bottom = top + size
            val len = 28 * density
            // Top-left
            canvas.drawLine(left, top, left + len, top, paint)
            canvas.drawLine(left, top, left, top + len, paint)
            // Top-right
            canvas.drawLine(right - len, top, right, top, paint)
            canvas.drawLine(right, top, right, top + len, paint)
            // Bottom-left
            canvas.drawLine(left, bottom - len, left, bottom, paint)
            canvas.drawLine(left, bottom, left + len, bottom, paint)
            // Bottom-right
            canvas.drawLine(right, bottom - len, right, bottom, paint)
            canvas.drawLine(right - len, bottom, right, bottom, paint)
        }
    }

    companion object {
        const val EXTRA_SHEET = "com.obot.app.extra.PAIRING_SHEET"
        const val EXTRA_MAC = "com.obot.app.extra.PAIRING_MAC"
        const val EXTRA_REASON = "com.obot.app.extra.PAIRING_SCAN_CANCEL_REASON"
        const val REASON_NO_PERMISSION = "camera_permission_denied"
        const val REASON_NO_CAMERA = "camera_unavailable"
        const val REASON_USER_CANCEL = "user_cancel"
        private const val DECODE_INTERVAL_MS = 150L
    }
}
