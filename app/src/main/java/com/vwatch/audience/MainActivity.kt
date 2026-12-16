package com.vwatch.audience

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.util.Log
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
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
import java.util.UUID
import kotlin.math.atan
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Phase 0 field-test app: detects faces on the rear camera, counts opportunities
 * to see and viewers, and logs anonymous numbers plus battery and heat to CSV.
 * No image ever leaves memory. Only the same anonymous numbers are uploaded, to the
 * VWatch server; a new install registers itself there as a bag ([ensureEnrolled]).
 * During a session the bag's rough location is attached to each record ([LocationTracker]).
 */
class MainActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var message: TextView
    private lateinit var recPill: TextView
    private lateinit var valViewers: TextView
    private lateinit var valOts: TextView
    private lateinit var valRate: TextView
    private lateinit var valSmiles: TextView
    private lateinit var genderLine: TextView
    private lateinit var ageLine: TextView
    private lateinit var uploadPill: TextView
    private lateinit var phonePill: TextView
    private lateinit var diag: TextView
    private lateinit var bagOverlay: View
    private lateinit var bagSession: TextView
    private lateinit var bagViewers: TextView
    private lateinit var bagDetail: TextView
    private lateinit var btnSession: TextView
    private lateinit var btnLens: TextView

    private val prefs by lazy { getSharedPreferences("vwatch", MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val uploadExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private lateinit var outbox: Outbox
    private lateinit var uploader: Uploader
    private lateinit var health: DeviceHealth
    private lateinit var location: LocationTracker
    /** Location permission was asked for since the app started: ask at most once per launch. */
    private var locationAsked = false
    /** Self-registration progress for the upload pill; upload thread writes, UI reads. */
    @Volatile private var enrollState: String? = null
    /** The server refused registration: don't ask again until the app restarts or settings change. */
    @Volatile private var enrollRefused = false

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var analysis: ImageAnalysis? = null
    private var analyzer: FaceAnalyzer? = null
    /** The on-phone gender model; null until loaded, or if it failed to load. Analysis thread only. */
    private var faceModel: FaceAttributes? = null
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
    /** Rear cameras found at start-up; [wideCam] is a separate camera wider than [mainCam]. */
    @Volatile private var mainCam: RearLens? = null
    @Volatile private var wideCam: RearLens? = null

    // ---- Main-thread state ----
    private var sessionActive = false
    private var sessionStartMs = 0L
    private var lastSessionDir: File? = null
    private var tick = 0

    /** Slows analysis when nobody is in view or the phone heats up. */
    private val governor = FrameRateGovernor()

    /** Camera frame-rate range in use, for the diagnostics panel ("" = camera default). */
    private var cameraFps = ""

    private data class Live(
        val facesNow: Int = 0,
        val facingNow: Int = 0,
        val ots: Int = 0,
        val viewers: Int = 0,
        val positive: Int = 0,
        val idFixes: Int = 0,
        val male: Int = 0,
        val female: Int = 0,
        val genderReady: Boolean = false,
        /** Estimated OTS per age band, in [Config.AGE_BANDS] order. */
        val byAge: List<Double> = emptyList(),
        val fps: Double = 0.0,
        val inferMs: Double = 0.0,
        val luma: Double = 0.0,
    )

    /** A rear camera the app can open, with its horizontal field of view. */
    private data class RearLens(val id: String, val fovDeg: Float)

    private var wideLens: Boolean
        get() = prefs.getBoolean("wide_lens", true)
        set(v) { prefs.edit().putBoolean("wide_lens", v).apply() }

    /** The lens in use: "wide" only when a wider view is really available. */
    private val lensLabel: String
        get() = if (wideLens && (wideCam != null || minZoomRatio < 1f)) "wide" else "main"

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else showMessage("VWatch needs the camera to count viewers.\n\nAllow camera access in Settings → Apps → VWatch → Permissions.")
        askLocation()
    }

    private val requestLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        when {
            result.values.none { it } -> toast("Location not allowed: this bag's places won't show on the map")
            location.approximateOnly() -> toast("Only approximate location allowed: places won't show on the map")
        }
        if (sessionActive) location.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        previewView = findViewById(R.id.previewView)
        overlay = findViewById(R.id.overlay)
        message = findViewById(R.id.message)
        recPill = findViewById(R.id.recPill)
        valViewers = findViewById(R.id.valViewers)
        valOts = findViewById(R.id.valOts)
        valRate = findViewById(R.id.valRate)
        valSmiles = findViewById(R.id.valSmiles)
        genderLine = findViewById(R.id.genderLine)
        ageLine = findViewById(R.id.ageLine)
        uploadPill = findViewById(R.id.uploadPill)
        phonePill = findViewById(R.id.phonePill)
        diag = findViewById(R.id.diag)
        bagOverlay = findViewById(R.id.bagOverlay)
        bagSession = findViewById(R.id.bagSession)
        bagViewers = findViewById(R.id.bagViewers)
        bagDetail = findViewById(R.id.bagDetail)
        btnSession = findViewById(R.id.btnSession)
        btnLens = findViewById(R.id.btnLens)
        health = DeviceHealth(this)
        location = LocationTracker(this)
        calibK = loadCalibration()
        analysisExecutor.execute {
            faceModel = runCatching { FaceAttributes(this) }
                .onFailure { Log.w(TAG, "Face model not loaded", it) }.getOrNull()
        }
        outbox = Outbox(File(filesDir, "outbox"))
        uploader = Uploader(outbox, ::uploadTarget)
        uploadExecutor.scheduleWithFixedDelay(::uploadCycle, 2, Config.UPLOAD_INTERVAL_S, TimeUnit.SECONDS)

        btnSession.setOnClickListener { if (sessionActive) stopSession() else startSession() }
        btnLens.setOnClickListener {
            wideLens = !wideLens
            bindUseCases()
        }
        findViewById<View>(R.id.btnCalibrate).setOnClickListener { showCalibrationDialog() }
        findViewById<View>(R.id.btnServer).setOnClickListener { showServerDialog() }
        findViewById<View>(R.id.btnBag).setOnClickListener { setBagMode(true) }
        findViewById<View>(R.id.btnShare).setOnClickListener { shareLastSession() }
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
            askLocation()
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
        location.stop()
        analysisExecutor.execute { analyzer?.close(); faceModel?.close() }
        analysisExecutor.shutdown()
        uploadExecutor.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ camera

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            cameraProvider = provider
            findRearLenses(provider)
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
        val fpsRange = cameraFpsRange(provider)
        val a = ImageAnalysis.Builder()
            .setResolutionSelector(analysisSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setTargetRotation(analysisRotation)
            .also { b -> fpsRange?.let { capFps(b, it) } }
            .build()
        val fa = analyzer ?: FaceAnalyzer(
            analysisExecutor, ::onFrame,
            faceModel = { faceModel.takeIf { governor.faceModelAllowed } },
            wantsReading = { id -> tracker.wantsReading(id) },
            intervalMs = { governor.intervalMs },
        ).also { analyzer = it }
        a.setAnalyzer(analysisExecutor, fa)
        analysis = a

        val useCases = mutableListOf<UseCase>(a)
        if (!bagMode) {
            val previewSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build()
            useCases += Preview.Builder().setResolutionSelector(previewSelector)
                .also { b -> fpsRange?.let { capFps(b, it) } }
                .build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
        }
        try {
            camera = provider.bindToLifecycle(this, selectorFor(lensToOpen()), *useCases.toTypedArray())
            applyLens()
        } catch (e: Exception) {
            showMessage("The camera could not start.\n\n${e.message}")
        }
    }

    /**
     * Lists the rear cameras and their field of view. Many phones (OnePlus, Samsung,
     * Xiaomi) expose the ultra-wide as its own camera; others (Pixel) only through
     * zoom below 1x on the main camera, which [applyLens] handles.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun findRearLenses(provider: ProcessCameraProvider) {
        val infos = provider.availableCameraInfos
        fun idOf(info: CameraInfo) = Camera2CameraInfo.from(info).cameraId
        val rear = infos.filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }.mapNotNull { info ->
            val c2 = Camera2CameraInfo.from(info)
            val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.minOrNull() ?: return@mapNotNull null
            val sensor = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                ?: return@mapNotNull null
            val side = maxOf(sensor.width, sensor.height).toDouble()
            RearLens(c2.cameraId, Math.toDegrees(2 * atan(side / (2 * focal))).toFloat())
        }
        val defaultId = runCatching { CameraSelector.DEFAULT_BACK_CAMERA.filter(infos).firstOrNull() }
            .getOrNull()?.let(::idOf)
        val mainLens = rear.firstOrNull { it.id == defaultId } ?: rear.firstOrNull()
        mainCam = mainLens
        wideCam = mainLens?.let { m -> rear.filter { it.fovDeg > m.fovDeg * WIDER_BY }.maxByOrNull { it.fovDeg } }
        Log.i(TAG, "Rear cameras: ${rear.joinToString { "${it.id} %.0f°".format(Locale.US, it.fovDeg) }}; " +
            "main=${mainCam?.id} wide=${wideCam?.id}")
    }

    private fun lensToOpen(): RearLens? = if (wideLens) wideCam ?: mainCam else mainCam

    /**
     * The frame-rate range to ask the camera for, so it makes about [Config.TARGET_FPS]
     * frames a second instead of 30 that would mostly be dropped. Null = camera default.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun cameraFpsRange(provider: ProcessCameraProvider): Range<Int>? {
        val infos = provider.availableCameraInfos
        val id = lensToOpen()?.id
        val info = infos.firstOrNull { Camera2CameraInfo.from(it).cameraId == id }
            ?: runCatching { CameraSelector.DEFAULT_BACK_CAMERA.filter(infos).firstOrNull() }.getOrNull()
            ?: return null
        val ranges = Camera2CameraInfo.from(info)
            .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { it.lower to it.upper }.orEmpty()
        val pick = FrameRateGovernor.pickFpsRange(ranges, Config.TARGET_FPS)
        Log.i(TAG, "Camera fps ranges $ranges; using $pick")
        cameraFps = pick?.let { "cam ${it.first}-${it.second} fps" } ?: ""
        return pick?.let { Range(it.first, it.second) }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun <T> capFps(builder: androidx.camera.core.ExtendableBuilder<T>, range: Range<Int>) {
        Camera2Interop.Extender(builder).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun selectorFor(lens: RearLens?): CameraSelector {
        lens ?: return CameraSelector.DEFAULT_BACK_CAMERA
        return CameraSelector.Builder()
            .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == lens.id } }
            .build()
    }

    /** With no separate ultra-wide camera, a wide view comes from zoom below 1x, if the phone offers it. */
    private fun applyLens() {
        val cam = camera ?: return
        val zoom = cam.cameraInfo.zoomState
        val apply = { s: ZoomState ->
            minZoomRatio = s.minZoomRatio
            val ratio = if (wideLens && wideCam == null) s.minZoomRatio else 1f
            cam.cameraControl.setZoomRatio(ratio)
            zoomRatio = ratio
            calibK = loadCalibration()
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

        if (Log.isLoggable(TAG, Log.DEBUG)) {
            // Diagnostics only (enable with: adb shell setprop log.tag.VWatch DEBUG). Numbers, never images.
            Log.d(TAG, "frame ${frame.timestampMs} " + frame.faces.joinToString(" ") { f ->
                String.format(Locale.US, "id=%s x=%.0f y=%.0f w=%.0f yaw=%.0f sharp=%.0f",
                    f.trackingId, f.left, f.top, f.width, f.yaw, f.sharpness)
            })
        }
        governor.onFrame(frame.timestampMs, frame.faces.count { it.sharpness >= Config.MIN_FACE_SHARPNESS })
        val ended = tracker.update(frame)
        stats?.onFrame(frame)
        if (ended.isNotEmpty()) logger?.let { lg ->
            val at = location.current()
            ended.forEach { lg.logTrack(it, lensLabel, at) }
        }

        lastFrame = frame
        live = Live(
            facesNow = tracker.facesNow,
            facingNow = tracker.facingNow,
            ots = tracker.otsTotal,
            viewers = tracker.viewersTotal,
            positive = tracker.positiveTotal,
            idFixes = tracker.reidMerges,
            male = tracker.maleOts,
            female = tracker.femaleOts,
            genderReady = faceModel != null,
            byAge = tracker.otsByAge.toList(),
            fps = fpsEma,
            inferMs = inferEma,
            luma = lumaEma,
        )
        val labels = tracker.labels()
        val t = tracker
        val showOverlay = !bagMode && analysisRotation == Surface.ROTATION_0
        main.post { overlay.update(frame, labels, showOverlay, t::isFacing, ::distanceFor) }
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
            logger = SessionLogger(dir, id, if (uploadTarget() != null || autoUpload()) outbox else null)
            stats = SessionStats(now, h)
        }
        sessionActive = true
        sessionStartMs = now
        lastSessionDir = dir
        if (location.hasPermission()) location.start() else askLocation()
        tick = 0
        btnSession.text = "Stop session"
        btnSession.setBackgroundResource(R.drawable.btn_stop)
        toast("Session $id started")
    }

    private fun stopSession() {
        sessionActive = false
        btnSession.text = "Start session"
        btnSession.setBackgroundResource(R.drawable.btn_start)
        val h = health.read()
        val lens = lensLabel
        val at = location.current()
        location.stop()
        analysisExecutor.execute {
            val lg = logger ?: return@execute
            tracker.finishAll().forEach { lg.logTrack(it, lens, at) }
            val summary = stats?.summary(System.currentTimeMillis(), h, tracker, lg.dir.name) ?: ""
            lg.finish(summary)
            logger = null
            stats = null
            main.post { toast("Session saved: ${lg.dir.name}") }
            uploadNow()
        }
    }

    private val uiTick = object : Runnable {
        override fun run() {
            tick++
            val h = health.read()
            governor.onThermal(h.thermalStatus, h.thermalHeadroom)
            if (sessionActive && tick % (Config.HEALTH_LOG_INTERVAL_MS / 1000).toInt() == 0) {
                val l = live
                val lens = lensLabel
                val zoom = zoomRatio
                val bag = bagMode
                val fps = governor.targetFps
                val mode = governor.mode
                val at = location.current()
                analysisExecutor.execute {
                    stats?.onHealth(h)
                    logger?.logHealth(
                        h, l.fps, l.inferMs, l.luma, l.facesNow, l.ots, l.viewers, l.positive, lens, zoom, bag, fps, mode, at,
                    )
                }
            }
            // Location turned on in the phone's settings mid-session: pick it up within half a minute.
            if (sessionActive && !location.running && tick % 30 == 0) location.start()
            if (sessionActive) location.tick()
            renderStats(h)
            main.postDelayed(this, 1000)
        }
    }

    private fun renderStats(h: DeviceHealth.Snapshot) {
        val l = live
        val elapsed = if (sessionActive) {
            val sec = (System.currentTimeMillis() - sessionStartMs) / 1000
            String.format(Locale.US, "%02d:%02d:%02d", sec / 3600, (sec / 60) % 60, sec % 60)
        } else null

        recPill.text = if (elapsed != null) "REC  $elapsed" else "Ready"
        tintDot(recPill, if (elapsed != null) R.color.status_bad else R.color.text_muted)

        valViewers.text = l.viewers.toString()
        valOts.text = l.ots.toString()
        valRate.text = if (l.ots > 0) "${100 * l.viewers / l.ots}%" else "–"
        valSmiles.text = l.positive.toString()
        genderLine.text = if (!l.genderReady) "Male / female estimate unavailable" else {
            val known = l.male + l.female
            if (known == 0) "Male 0 · Female 0" else
                String.format(Locale.US, "Male %d (%d%%) · Female %d (%d%%)",
                    l.male, 100 * l.male / known, l.female, 100 * l.female / known)
        }
        ageLine.visibility = if (l.genderReady) View.VISIBLE else View.GONE
        ageLine.text = Config.AGE_LABELS.indices.joinToString("  ·  ") { i ->
            "${Config.AGE_LABELS[i]} ${Math.round(l.byAge.getOrElse(i) { 0.0 })}"
        }

        uploadPill.text = uploadText()
        tintDot(uploadPill, uploadColor())
        val temp = if (h.batteryTempC.isNaN()) "" else String.format(Locale.US, " · %.0f°C", h.batteryTempC)
        phonePill.text = "${h.batteryPct}%${if (h.charging) "+" else ""}$temp"
        phonePill.setTextColor(getColor(
            if (h.thermalStatus >= 3 || h.batteryTempC >= 45f) R.color.status_bad
            else if (h.thermalStatus >= 2 || h.batteryTempC >= 40f) R.color.status_warn
            else R.color.text_primary
        ))

        val open = lensToOpen()
        val lens = when {
            wideLens && wideCam == null && minZoomRatio >= 1f -> "main (no wide)"
            open != null && zoomRatio == 1f -> String.format(Locale.US, "%s %.0f°", lensLabel, open.fovDeg)
            else -> String.format(Locale.US, "%s %.2fx", lensLabel, zoomRatio)
        }
        btnLens.text = if (lensLabel == "wide") "Wide lens" else "Main lens"
        diag.text = String.format(
            Locale.US,
            "%d faces · %d facing · %d ID fixes\n%.1f fps · %.0f ms · light %.0f · %s\n%s · %d fps target %s\n%s · %s · heat %s\n%s",
            l.facesNow, l.facingNow, l.idFixes,
            l.fps, l.inferMs, l.luma, faceModel?.let { "face model ${it.inferenceMs} ms" } ?: "no face model",
            governor.mode, governor.targetFps, cameraFps.let { if (it.isEmpty()) "" else "· $it" },
            lens, if (calibK != null) "distance set" else "no distance cal.",
            DeviceHealth.thermalName(h.thermalStatus),
            location.statusText(sessionActive),
        )

        if (bagMode) {
            bagSession.text = if (elapsed != null) "Recording  $elapsed" else "Not recording"
            bagViewers.text = l.viewers.toString()
            bagDetail.text = String.format(
                Locale.US, "%d OTS · %d smiles\nMale %d · Female %d\n%d%% battery%s\n%s",
                l.ots, l.positive, l.male, l.female, h.batteryPct, temp, uploadText(),
            )
        }
    }

    /** Asks for location once per launch; Android itself stops asking after the user refuses twice. */
    private fun askLocation() {
        if (locationAsked || location.hasPermission()) return
        locationAsked = true
        requestLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    private fun showMessage(text: String) {
        message.text = text
        message.visibility = View.VISIBLE
    }

    private fun tintDot(v: TextView, colorRes: Int) {
        v.compoundDrawableTintList = ColorStateList.valueOf(getColor(colorRes))
    }

    private fun uploadColor(): Int = when (uploader.status.state) {
        Uploader.State.OK -> if (outbox.rejectedBatches() > 0) R.color.status_warn else R.color.status_ok
        Uploader.State.IDLE -> R.color.text_secondary
        Uploader.State.OFF -> when {
            !autoUpload() -> R.color.text_muted
            enrollRefused -> R.color.status_bad
            else -> R.color.text_secondary
        }
        Uploader.State.OFFLINE, Uploader.State.SERVER_ERROR -> R.color.status_warn
        Uploader.State.KEY_REJECTED -> R.color.status_bad
    }

    // ------------------------------------------------------------- calibration

    private fun calibrationKey() = "calib_k_$lensLabel"

    private fun loadCalibration(): Float? =
        prefs.getFloat(calibrationKey(), -1f).takeIf { it > 0f }

    /**
     * One person stands at a measured distance, facing the camera. Face width scales
     * with 1/distance, so k = widthFraction x distance gives distance = k / widthFraction.
     */
    // ------------------------------------------------------------------ upload

    /** The server and bag key from settings, or null when uploading is off. */
    private fun uploadTarget(): Uploader.Target? {
        val url = prefs.getString("server_url", null)?.takeIf { it.isNotBlank() } ?: return null
        val key = prefs.getString("bag_key", null)?.takeIf { it.isNotBlank() } ?: return null
        return Uploader.Target(url, key)
    }

    private fun uploadNow() {
        if (uploadExecutor.isShutdown) return
        uploadExecutor.execute(::uploadCycle)
    }

    /** Upload thread only: register if needed, then send what is waiting. */
    private fun uploadCycle() {
        runCatching { ensureEnrolled() }.onFailure { Log.e(TAG, "Registration failed", it) }
        runCatching { uploader.runOnce() }.onFailure { Log.e(TAG, "Upload failed", it) }
    }

    /**
     * True when the app should register itself and upload without anyone typing a key:
     * the build carries a server and enrolment code, and nobody tapped Turn off.
     */
    private fun autoUpload(): Boolean =
        BuildConfig.ENROLL_TOKEN.isNotEmpty() && enrollServer().isNotEmpty() && !prefs.getBoolean("upload_off", false)

    private fun enrollServer(): String =
        prefs.getString("server_url", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.SERVER_URL

    /**
     * Upload thread only. A phone with no bag key asks the server for one; the server
     * names it bag-NN after the phone model. Same phone, same bag, even after a reinstall.
     */
    private fun ensureEnrolled() {
        if (uploadTarget() != null || !autoUpload() || enrollRefused) return
        enrollState = "Registering…"
        val server = enrollServer()
        when (val r = Enroller(server, BuildConfig.ENROLL_TOKEN).enroll(installId(), "${Build.MANUFACTURER} ${Build.MODEL}")) {
            is Enroller.Result.Registered -> {
                prefs.edit().putString("server_url", server).putString("bag_key", r.key).apply()
                enrollState = null
                val bag = r.key.substringBefore('.')
                Log.i(TAG, "Registered as $bag")
                main.post { toast("Registered with the server as $bag") }
            }
            is Enroller.Result.Refused -> {
                enrollRefused = true
                enrollState = "Not registered: ${r.reason}"
                Log.w(TAG, "Registration refused: ${r.reason}")
            }
            is Enroller.Result.Failed -> {
                enrollState = "Registering… (offline, will retry)"
                Log.w(TAG, "Registration failed: ${r.reason}")
            }
        }
    }

    /** Hash of Android's per-app phone ID (kept across reinstalls); a saved random ID if there is none. */
    private fun installId(): String {
        val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
        val phoneId = androidId?.takeIf { it.isNotBlank() } ?: prefs.getString("install_uuid", null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString("install_uuid", it).apply() }
        return Enroller.installId(phoneId)
    }

    /** One short line for the upload pill, e.g. "nord-test · Synced 14:05 · 3 waiting". */
    private fun uploadText(): String {
        val s = uploader.status
        val n = outbox.pendingRecords
        val waiting = if (n > 0) " · $n waiting" else ""
        val refused = outbox.rejectedBatches().let { if (it > 0) " · $it refused" else "" }
        val state = when (s.state) {
            Uploader.State.OFF -> return if (autoUpload()) (enrollState ?: "Registering…") + waiting else "Upload off"
            Uploader.State.IDLE -> "Connecting…$waiting"
            Uploader.State.OK -> "Synced " + (s.lastOkMs?.let { hhmm.format(Date(it)) } ?: "") + waiting + refused
            Uploader.State.OFFLINE -> "Offline$waiting"
            Uploader.State.SERVER_ERROR -> "Server error$waiting"
            Uploader.State.KEY_REJECTED -> (if (s.detail.contains("disabled")) "Bag disabled" else "Key rejected") + waiting
        }
        val bag = uploadTarget()?.deviceId
        return if (bag != null) "$bag · $state" else state
    }

    private val hhmm = SimpleDateFormat("HH:mm", Locale.US)

    /**
     * Server address and bag key. Normally the app registers itself and fills these in.
     * A key can still be typed in: it comes from the server admin
     * (python -m app.manage create-device) and is shown there only once.
     */
    private fun showServerDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val url = EditText(this).apply {
            hint = "https://vwatch.example.com"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setText(prefs.getString("server_url", null) ?: BuildConfig.SERVER_URL)
        }
        val key = EditText(this).apply {
            hint = if (BuildConfig.ENROLL_TOKEN.isNotEmpty()) "bag key (empty = register automatically)" else "bag key, e.g. bag-01.Xk3…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
            setText(prefs.getString("bag_key", ""))
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(url)
            addView(key)
        }
        AlertDialog.Builder(this)
            .setTitle("Upload to server")
            .setMessage("Only anonymous counts and phone health are sent. Sessions recorded while a server is set are uploaded.")
            .setView(form)
            .setPositiveButton("Save and test") { _, _ ->
                val u = url.text.toString().trim().trimEnd('/')
                val k = key.text.toString().trim()
                when {
                    !u.startsWith("https://") && !u.startsWith("http://") -> toast("Address must start with https://")
                    k.isEmpty() && BuildConfig.ENROLL_TOKEN.isNotEmpty() -> {
                        prefs.edit().putString("server_url", u).remove("bag_key").putBoolean("upload_off", false).apply()
                        enrollRefused = false
                        enrollState = null
                        toast("Registering with the server…")
                        uploadNow()
                    }
                    !BAG_KEY.matches(k) -> toast("That does not look like a bag key (bag-name.secret)")
                    else -> {
                        prefs.edit().putString("server_url", u).putString("bag_key", k).putBoolean("upload_off", false).apply()
                        testServer(Uploader.Target(u, k))
                    }
                }
            }
            .setNeutralButton("Turn off") { _, _ ->
                prefs.edit().remove("server_url").remove("bag_key").putBoolean("upload_off", true).apply()
                uploadNow()
                toast("Upload off: sessions are saved on the phone only")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun testServer(t: Uploader.Target) {
        toast("Testing connection…")
        uploadExecutor.execute {
            val r = uploader.test(t)
            val msg = when {
                r.code in 200..299 -> "Connected as ${t.deviceId}"
                r.code == 401 -> "Server reached, but the bag key was not accepted"
                r.code == 403 -> "Bag ${t.deviceId} is disabled on the server"
                r.code == 404 -> "No VWatch server at that address"
                r.code < 0 -> "Could not reach the server: ${r.body}"
                else -> "Server answered HTTP ${r.code}"
            }
            main.post { toast(msg) }
            if (r.code in 200..299) uploader.runOnce()
        }
    }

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

    private companion object {
        const val TAG = "VWatch"
        /** A separate rear camera counts as the wide lens if its view is at least this much wider. */
        const val WIDER_BY = 1.15f
        /** Matches the server's device ID rule, then the secret part. */
        val BAG_KEY = Regex("^[a-z0-9][a-z0-9-]{1,62}\\.[A-Za-z0-9_-]{16,}$")
    }
}
