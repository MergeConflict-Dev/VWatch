package com.vwatch.audience

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Observer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Phase 0 field-test app: detects faces on the rear camera, counts opportunities
 * to see and viewers, and logs anonymous numbers plus battery and heat to CSV.
 * No image ever leaves memory, and the app has no network permission.
 */
class MainActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var statsText: TextView
    private lateinit var bagOverlay: View
    private lateinit var bagText: TextView
    private lateinit var btnSession: Button
    private lateinit var btnLens: Button

    private val prefs by lazy { getSharedPreferences("vwatch", MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private lateinit var health: DeviceHealth

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var analysis: ImageAnalysis? = null
    private var analyzer: FaceAnalyzer? = null
    private var orientationListener: OrientationEventListener? = null

    // ---- Analysis-thread state (touch only from analysisExecutor) ----
    private var tracker = newTracker()
    private var logger: SessionLogger? = null
    private var stats: SessionStats? = null
    private var fpsEma = 0.0
    private var inferEma = 0.0
    private var lumaEma = 0.0
    private var lastFrameMs = 0L

    // ---- Shared snapshots (written on analysis thread, read on main) ----
    @Volatile private var lastFrame: FrameResult? = null
    @Volatile private var live = Live()
    @Volatile private var analysisRotation = Surface.ROTATION_0
    @Volatile private var calibK: Float? = null
    @Volatile private var bagMode = false
    @Volatile private var zoomRatio = 1f
    @Volatile private var minZoomRatio = 1f

    // ---- Main-thread state ----
    private var sessionActive = false
    private var sessionStartMs = 0L
    private var lastSessionDir: File? = null
    private var tick = 0

    private data class Live(
        val facesNow: Int = 0,
        val facingNow: Int = 0,
        val ots: Int = 0,
        val viewers: Int = 0,
        val positive: Int = 0,
        val fps: Double = 0.0,
        val inferMs: Double = 0.0,
        val luma: Double = 0.0,
    )

    private var wideLens: Boolean
        get() = prefs.getBoolean("wide_lens", true)
        set(v) { prefs.edit().putBoolean("wide_lens", v).apply() }

    private val lensLabel: String get() = if (wideLens) "wide" else "main"

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else statsText.text = "Camera permission is needed to run the test."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        previewView = findViewById(R.id.previewView)
        overlay = findViewById(R.id.overlay)
        statsText = findViewById(R.id.stats)
        bagOverlay = findViewById(R.id.bagOverlay)
        bagText = findViewById(R.id.bagText)
        btnSession = findViewById(R.id.btnSession)
        btnLens = findViewById(R.id.btnLens)
        health = DeviceHealth(this)
        calibK = loadCalibration()

        btnSession.setOnClickListener { if (sessionActive) stopSession() else startSession() }
        btnLens.setOnClickListener {
            wideLens = !wideLens
            calibK = loadCalibration()
            applyLens()
        }
        findViewById<Button>(R.id.btnCalibrate).setOnClickListener { showCalibrationDialog() }
        findViewById<Button>(R.id.btnBag).setOnClickListener { setBagMode(true) }
        findViewById<Button>(R.id.btnShare).setOnClickListener { shareLastSession() }
        bagOverlay.setOnLongClickListener { setBagMode(false); true }

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val rotation = when (orientation) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (rotation != analysisRotation) {
                    // Faces must be upright for ML Kit: follow gravity, not the locked screen.
                    analysisRotation = rotation
                    analysis?.targetRotation = rotation
                }
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestCamera.launch(Manifest.permission.CAMERA)
        }
        main.post(uiTick)
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.enable()
    }

    override fun onPause() {
        super.onPause()
        orientationListener?.disable()
    }

    override fun onDestroy() {
        main.removeCallbacks(uiTick)
        if (sessionActive) stopSession()
        analysisExecutor.execute { analyzer?.close() }
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ camera

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindUseCases()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindUseCases() {
        val provider = cameraProvider ?: return
        provider.unbindAll()

        val analysisSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(Config.ANALYSIS_WIDTH, Config.ANALYSIS_HEIGHT),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                )
            )
            .build()
        val a = ImageAnalysis.Builder()
            .setResolutionSelector(analysisSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setTargetRotation(analysisRotation)
            .build()
        val fa = analyzer ?: FaceAnalyzer(analysisExecutor, ::onFrame).also { analyzer = it }
        a.setAnalyzer(analysisExecutor, fa)
        analysis = a

        val useCases = mutableListOf<UseCase>(a)
        if (!bagMode) {
            val previewSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build()
            useCases += Preview.Builder().setResolutionSelector(previewSelector).build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
        }
        try {
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, *useCases.toTypedArray())
            applyLens()
        } catch (e: Exception) {
            statsText.text = "Camera failed to start: ${e.message}"
        }
    }

    /** Ultra-wide is reached through zoom below 1x on phones whose back camera is a logical multi-camera. */
    private fun applyLens() {
        val cam = camera ?: return
        val zoom = cam.cameraInfo.zoomState
        val apply = { s: ZoomState ->
            minZoomRatio = s.minZoomRatio
            val ratio = if (wideLens) s.minZoomRatio else 1f
            cam.cameraControl.setZoomRatio(ratio)
            zoomRatio = ratio
        }
        val current = zoom.value
        if (current != null) {
            apply(current)
        } else {
            zoom.observe(this, object : Observer<ZoomState> {
                override fun onChanged(value: ZoomState) {
                    zoom.removeObserver(this)
                    apply(value)
                }
            })
        }
    }

    // ---------------------------------------------------------------- analysis

    /** Runs on the analysis thread for every processed frame. */
    private fun onFrame(frame: FrameResult) {
        if (lastFrameMs > 0) {
            val dt = (frame.timestampMs - lastFrameMs).coerceAtLeast(1)
            fpsEma = ema(fpsEma, 1000.0 / dt)
        }
        lastFrameMs = frame.timestampMs
        inferEma = ema(inferEma, frame.inferenceMs.toDouble())
        lumaEma = ema(lumaEma, frame.meanLuma)

        val ended = tracker.update(frame)
        stats?.onFrame(frame)
        logger?.let { lg -> ended.forEach { lg.logTrack(it, lensLabel) } }

        lastFrame = frame
        live = Live(
            facesNow = tracker.facesNow,
            facingNow = tracker.facingNow,
            ots = tracker.otsTotal,
            viewers = tracker.viewersTotal,
            positive = tracker.positiveTotal,
            fps = fpsEma,
            inferMs = inferEma,
            luma = lumaEma,
        )
        val viewerIds = tracker.activeViewerIds()
        val t = tracker
        val showOverlay = !bagMode && analysisRotation == Surface.ROTATION_0
        main.post { overlay.update(frame, viewerIds, showOverlay, t::isFacing, ::distanceFor) }
    }

    private fun ema(prev: Double, x: Double) = if (prev == 0.0) x else prev * 0.9 + x * 0.1

    private fun newTracker() = AudienceTracker(distanceOf = ::distanceFor)

    private fun distanceFor(widthFraction: Float): Float? {
        val k = calibK ?: return null
        return if (widthFraction > 0f) k / widthFraction else null
    }

    // ----------------------------------------------------------------- session

    private fun startSession() {
        val id = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = File(getExternalFilesDir(null), "sessions/$id")
        val h = health.read()
        val now = System.currentTimeMillis()
        analysisExecutor.execute {
            tracker = newTracker()
            logger = SessionLogger(dir, id)
            stats = SessionStats(now, h)
        }
        sessionActive = true
        sessionStartMs = now
        lastSessionDir = dir
        tick = 0
        btnSession.text = "Stop session"
        toast("Session $id started")
    }

    private fun stopSession() {
        sessionActive = false
        btnSession.text = "Start session"
        val h = health.read()
        val lens = lensLabel
        analysisExecutor.execute {
            val lg = logger ?: return@execute
            tracker.finishAll().forEach { lg.logTrack(it, lens) }
            val summary = stats?.summary(System.currentTimeMillis(), h, tracker, lg.dir.name) ?: ""
            lg.finish(summary)
            logger = null
            stats = null
            main.post { toast("Session saved: ${lg.dir.name}") }
        }
    }

    private val uiTick = object : Runnable {
        override fun run() {
            tick++
            val h = health.read()
            if (sessionActive && tick % (Config.HEALTH_LOG_INTERVAL_MS / 1000).toInt() == 0) {
                val l = live
                val lens = lensLabel
                val zoom = zoomRatio
                val bag = bagMode
                analysisExecutor.execute {
                    stats?.onHealth(h)
                    logger?.logHealth(h, l.fps, l.inferMs, l.luma, l.facesNow, l.ots, l.viewers, l.positive, lens, zoom, bag)
                }
            }
            renderStats(h)
            main.postDelayed(this, 1000)
        }
    }

    private fun renderStats(h: DeviceHealth.Snapshot) {
        val l = live
        val viewRate = if (l.ots > 0) 100 * l.viewers / l.ots else 0
        val session = if (sessionActive) {
            val s = (System.currentTimeMillis() - sessionStartMs) / 1000
            String.format(Locale.US, "REC %02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
        } else "not recording"
        val lens = if (wideLens && minZoomRatio >= 1f) "wide unavailable (min zoom 1.0x)" else
            String.format(Locale.US, "%s %.2fx", lensLabel, zoomRatio)
        val rot = when (analysisRotation) {
            Surface.ROTATION_90 -> "90"; Surface.ROTATION_180 -> "180"; Surface.ROTATION_270 -> "270"; else -> "0"
        }
        val text = String.format(
            Locale.US,
            "%s\nFaces now %d | facing %d\nOTS %d | Viewers %d (%d%%) | Smiles %d\n" +
                "FPS %.1f | infer %.0f ms | light %.0f\nLens %s | rot %s\n" +
                "Battery %d%%%s %.1f°C | thermal %s\nDistance calibration: %s",
            session, l.facesNow, l.facingNow, l.ots, l.viewers, viewRate, l.positive,
            l.fps, l.inferMs, l.luma, lens, rot,
            h.batteryPct, if (h.charging) "+" else "", h.batteryTempC, DeviceHealth.thermalName(h.thermalStatus),
            if (calibK != null) "set" else "not set",
        )
        statsText.text = text
        if (bagMode) {
            bagText.text = String.format(
                Locale.US, "%s\nOTS %d  Viewers %d\n%.1f°C  %d%%\n\nlong-press to exit",
                session, l.ots, l.viewers, h.batteryTempC, h.batteryPct,
            )
        }
    }

    // ------------------------------------------------------------- calibration

    private fun calibrationKey() = "calib_k_$lensLabel"

    private fun loadCalibration(): Float? =
        prefs.getFloat(calibrationKey(), -1f).takeIf { it > 0f }

    /**
     * One person stands at a measured distance, facing the camera. Face width scales
     * with 1/distance, so k = widthFraction x distance gives distance = k / widthFraction.
     */
    private fun showCalibrationDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(Config.DEFAULT_CALIBRATION_DISTANCE_M.toString())
        }
        AlertDialog.Builder(this)
            .setTitle("Calibrate distance ($lensLabel lens)")
            .setMessage("Have one adult stand facing the camera at a measured distance. Enter it in metres, then tap Calibrate.")
            .setView(input)
            .setPositiveButton("Calibrate") { _, _ ->
                val dist = input.text.toString().toFloatOrNull()
                val f = lastFrame
                when {
                    dist == null || dist <= 0f -> toast("Enter a distance in metres")
                    f == null || f.faces.size != 1 -> toast("Need exactly one face in view (found ${f?.faces?.size ?: 0})")
                    else -> {
                        val k = f.widthFraction(f.faces[0]) * dist
                        prefs.edit().putFloat(calibrationKey(), k).apply()
                        calibK = k
                        toast("Calibrated for $lensLabel lens")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // -------------------------------------------------------------- bag mode

    private fun setBagMode(on: Boolean) {
        bagMode = on
        bagOverlay.visibility = if (on) View.VISIBLE else View.GONE
        window.attributes = window.attributes.apply {
            screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        bindUseCases() // drops the preview in bag mode to save power and heat
    }

    // ---------------------------------------------------------------- sharing

    private fun shareLastSession() {
        val dir = lastSessionDir ?: File(getExternalFilesDir(null), "sessions")
            .listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
        val files = dir?.listFiles()?.filter { it.isFile }.orEmpty()
        if (files.isEmpty()) {
            toast("No session logs yet")
            return
        }
        val uris = ArrayList<Uri>(files.map { FileProvider.getUriForFile(this, "$packageName.files", it) })
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "text/plain"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            putExtra(Intent.EXTRA_SUBJECT, "VWatch Phase 0 session ${dir!!.name}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Share session logs"))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
