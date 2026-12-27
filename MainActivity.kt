package com.amir.handtracking

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.max

class MainActivity : AppCompatActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var overlay: HandOverlay
    private lateinit var status: TextView
    private lateinit var fpsText: TextView
    private lateinit var cameraExecutor: ExecutorService
    private var handLandmarker: HandLandmarker? = null
    private var lastFrameMs = 0L
    private var frameCounter = 0
    private var fpsWindowStart = 0L
    private var isBusy = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else status.text = "Нужен доступ к камере"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cameraExecutor = Executors.newSingleThreadExecutor()
        buildUi()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(7, 17, 29)) }
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
        }
        overlay = HandOverlay(this)
        root.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 14, 18, 14)
            setBackgroundColor(0xCC07111D.toInt())
        }
        val title = TextView(this).apply {
            text = "AMIR HAND TRACKING"
            textSize = 18f
            setTextColor(Color.WHITE)
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        status = TextView(this).apply {
            text = "Запуск трекинга…"
            textSize = 14f
            setTextColor(Color.rgb(82, 230, 194))
        }
        fpsText = TextView(this).apply {
            text = "FPS: —  •  Точки: 0"
            textSize = 13f
            setTextColor(Color.LTGRAY)
        }
        panel.addView(title)
        panel.addView(status)
        panel.addView(fpsText)
        root.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        setContentView(root)
    }

    private fun startCamera() {
        status.text = "Загружаю модель…"
        cameraExecutor.execute {
            try {
                handLandmarker = createLandmarker()
                runOnUiThread { status.text = "Модель готова • задняя камера" }
                val providerFuture = ProcessCameraProvider.getInstance(this)
                providerFuture.addListener({
                    val provider = providerFuture.get()
                    val preview = Preview.Builder().build().also {
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setTargetResolution(android.util.Size(640, 480))
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(cameraExecutor) { image ->
                        analyzeFrame(image)
                    }
                    try {
                        provider.unbindAll()
                        provider.bindToLifecycle(
                            this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
                        )
                    } catch (e: Exception) {
                        runOnUiThread { status.text = "Ошибка камеры: ${e.localizedMessage}" }
                    }
                }, ContextCompat.getMainExecutor(this))
            } catch (e: Exception) {
                runOnUiThread {
                    status.text = "Не удалось загрузить модель: ${e.localizedMessage}"
                }
            }
        }
    }

    private fun createLandmarker(): HandLandmarker {
        fun options(delegate: Delegate): HandLandmarker.HandLandmarkerOptions {
            val base = BaseOptions.builder()
                .setModelAssetPath("hand_landmarker.task")
                .setDelegate(delegate)
                .build()
            return HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.VIDEO)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.5f)
                .setMinHandPresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
                .build()
        }
        // Try GPU first for the fast profile; fall back to CPU if this device/driver cannot use it.
        return try {
            HandLandmarker.createFromOptions(this, options(Delegate.GPU))
        } catch (_: Exception) {
            HandLandmarker.createFromOptions(this, options(Delegate.CPU))
        }
    }

    private fun analyzeFrame(proxy: ImageProxy) {
        if (isBusy) {
            proxy.close()
            return
        }
        isBusy = true
        try {
            val bitmap = proxy.toBitmap()
            val mpImage = BitmapImageBuilder(bitmap).build()
            val rotation = proxy.imageInfo.rotationDegrees
            val processing = ImageProcessingOptions.builder()
                .setRotationDegrees(rotation)
                .build()
            val now = max(SystemClock.uptimeMillis(), lastFrameMs + 1)
            lastFrameMs = now
            val result = handLandmarker?.detectForVideo(mpImage, processing, now)
            mpImage.close()
            if (result != null) {
                val rotatedWidth = if (rotation == 90 || rotation == 270) proxy.height else proxy.width
                val rotatedHeight = if (rotation == 90 || rotation == 270) proxy.width else proxy.height
                updateOverlay(result, rotatedWidth, rotatedHeight)
            }
            frameCounter++
            val current = SystemClock.uptimeMillis()
            if (fpsWindowStart == 0L) fpsWindowStart = current
            if (current - fpsWindowStart >= 1000) {
                val fps = frameCounter * 1000f / (current - fpsWindowStart)
                frameCounter = 0
                fpsWindowStart = current
                runOnUiThread { fpsText.text = "FPS: ${fps.toInt()}  •  Точки: ${overlay.pointCount}" }
            }
        } catch (e: Exception) {
            runOnUiThread { status.text = "Трекинг: ${e.localizedMessage ?: "ошибка кадра"}" }
        } finally {
            proxy.close()
            isBusy = false
        }
    }

    private fun updateOverlay(result: HandLandmarkerResult, sourceW: Int, sourceH: Int) {
        val hands = result.landmarks().map { landmarks ->
            val raw = landmarks.map { PointF(it.x(), it.y()) }
            val cloud = make100Points(raw)
            val gesture = classifyGesture(raw)
            HandFrame(cloud, raw, gesture)
        }
        runOnUiThread {
            overlay.setHands(hands, sourceW, sourceH)
            status.text = if (hands.isEmpty()) "Покажи ладони камере" else
                "Рук: ${hands.size} • " + hands.map { it.gesture }.joinToString(" / ")
        }
    }

    // 20 hand-skeleton edges × 5 samples = exactly 100 rendered points per detected hand.
    // The model's 21 landmarks remain the actual AI-detected anatomical anchors.
    private fun make100Points(p: List<PointF>): List<PointF> {
        if (p.size < 21) return emptyList()
        val edges = arrayOf(
            0 to 1, 1 to 2, 2 to 3, 3 to 4,
            0 to 5, 5 to 6, 6 to 7, 7 to 8,
            5 to 9, 9 to 10, 10 to 11, 11 to 12,
            9 to 13, 13 to 14, 14 to 15, 15 to 16,
            13 to 17, 17 to 18, 18 to 19, 19 to 20
        )
        return buildList(100) {
            edges.forEach { (a, b) ->
                for (step in 0 until 5) {
                    val t = (step + 1) / 6f
                    add(PointF(
                        p[a].x + (p[b].x - p[a].x) * t,
                        p[a].y + (p[b].y - p[a].y) * t
                    ))
                }
            }
        }
    }

    private fun classifyGesture(p: List<PointF>): String {
        if (p.size < 21) return "Hand"
        val wrist = p[0]
        val thumbIndex = distance(p[4], p[8])
        if (thumbIndex < 0.055f) return "PINCH"
        val tips = listOf(8, 12, 16, 20)
        val extended = tips.count { distance(p[it], wrist) > 0.32f }
        return when {
            extended >= 3 -> "OPEN PALM"
            extended <= 1 -> "FIST"
            else -> "HAND"
        }
    }

    private fun distance(a: PointF, b: PointF): Float =
        hypot(a.x - b.x, a.y - b.y)

    override fun onDestroy() {
        super.onDestroy()
        try { handLandmarker?.close() } catch (_: Exception) {}
        cameraExecutor.shutdown()
    }
}

data class HandFrame(
    val points100: List<PointF>,
    val anchors21: List<PointF>,
    val gesture: String
)

class HandOverlay(context: android.content.Context) : View(context) {
    private var hands: List<HandFrame> = emptyList()
    private var sourceWidth = 640
    private var sourceHeight = 480
    var pointCount: Int = 0
        private set

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(82, 230, 194)
        style = Paint.Style.FILL
    }
    private val anchorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAA52E6C2.toInt()
        strokeWidth = 2.2f
        style = Paint.Style.STROKE
    }

    fun setHands(newHands: List<HandFrame>, width: Int, height: Int) {
        hands = newHands
        sourceWidth = width.coerceAtLeast(1)
        sourceHeight = height.coerceAtLeast(1)
        pointCount = newHands.size * 100
        invalidate()
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val scale = max(width.toFloat() / sourceWidth, height.toFloat() / sourceHeight)
        val dx = (width - sourceWidth * scale) / 2f
        val dy = (height - sourceHeight * scale) / 2f

        fun px(p: PointF) = (p.x * sourceWidth * scale + dx) to
            (p.y * sourceHeight * scale + dy)

        hands.forEach { hand ->
            // Draw 100 derived samples per hand.
            hand.points100.forEach { p ->
                val (x, y) = px(p)
                canvas.drawCircle(x, y, 3.2f, dotPaint)
            }
            // Draw the 21 model landmarks larger so the detected anchors are distinguishable.
            hand.anchors21.forEach { p ->
                val (x, y) = px(p)
                canvas.drawCircle(x, y, 5.0f, anchorPaint)
            }
        }
    }
}
