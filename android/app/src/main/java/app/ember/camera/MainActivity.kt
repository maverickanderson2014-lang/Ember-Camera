package app.ember.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.util.Range
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.atan2
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val JPEG_R = 0x1005 // ImageFormat.JPEG_R (Ultra HDR)

@UnstableApi
@SuppressLint("UnsafeOptInUsageError", "ClickableViewAccessibility", "MissingPermission", "SetTextI18n")
class MainActivity : ComponentActivity() {

    // ---------- settings ----------
    private lateinit var prefs: SharedPreferences
    private var videoMode = false
    private var backCamera = true
    private var lookIndex = 0
    private var hideFaces = false
    private var meMode = false
    private var qualityIndex = 0
    private var flashIndex = 0
    private val keepOriginals get() = Settings[Settings.ORIGINALS] == 0

    // Saved index -> name. The first four keep their old numbers so saved choices still work.
    private val qualityNames = listOf("4K 30", "4K 60", "HD 60", "HD 30", "4K 24", "HD 24")
    private val qualityFps = listOf(30, 60, 60, 30, 24, 24)
    private val qualityUhd = listOf(true, true, false, false, true, false)
    /** Order the QUALITY button steps through. */
    private val qualityCycle = listOf(4, 0, 1, 5, 3, 2)
    private val flashNames = listOf("FLASH OFF", "FLASH AUTO", "FLASH ON")

    // ---------- pro (manual) controls ----------
    private var isoIndex = 0          // 0 = auto
    private var shutterIndex = 0      // 0 = auto
    private var wbIndex = 0           // 0 = auto
    private var focusValue = 0        // 0 = auto, 1..100 near -> far
    private var evIndex = 0
    private var isoChoices = listOf<Int>()
    private var shutterChoices = listOf<Long>()
    private var minFocusDiopters = 0f
    @Volatile private var liveIso = 100
    @Volatile private var liveShutterNs = 10_000_000L
    private val wbNames = listOf("AUTO", "DAYLIGHT", "CLOUDY", "SHADE", "TUNGSTEN", "FLUORESCENT")
    private val wbModes = listOf(
        CaptureRequest.CONTROL_AWB_MODE_AUTO,
        CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
        CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
        CaptureRequest.CONTROL_AWB_MODE_SHADE,
        CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
        CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
    )

    // ---------- camera ----------
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var recordFile: File? = null
    private var recordLook: Look = Looks.all[0]
    private var recordHideFaces = false
    private var recordMe = false
    private var recordFps = 30
    private var recordBitrateFactor = 0.2
    private var extensions: ExtensionsManager? = null
    private var activeExtension = ExtensionMode.NONE
    private var captureFormat = ImageCapture.OUTPUT_FORMAT_JPEG
    private var hdrVideoOn = false
    private var countdown: Runnable? = null
    private var rebindAfterRecording = false

    // ---------- views ----------
    private lateinit var root: FrameLayout
    private lateinit var previewBox: FrameLayout
    private lateinit var previewView: PreviewView
    private lateinit var vignetteView: VignetteView
    private lateinit var gridView: GridView
    private lateinit var focusView: FocusView
    private lateinit var topBar: LinearLayout
    private lateinit var flashBtn: TextView
    private lateinit var qualityBtn: TextView
    private lateinit var moreBtn: TextView
    private lateinit var assistView: AssistView
    private lateinit var countView: TextView
    private var settingsOverlay: View? = null
    private lateinit var facesBtn: TextView
    private lateinit var meBtn: TextView
    private lateinit var proBtn: TextView
    private lateinit var timerView: TextView
    private lateinit var statusView: TextView
    private lateinit var bottom: LinearLayout
    private lateinit var lookRow: LinearLayout
    private lateinit var zoomRow: LinearLayout
    private lateinit var photoTab: TextView
    private lateinit var videoTab: TextView
    private lateinit var shutter: ShutterView
    private lateinit var thumb: ImageView
    private lateinit var flipBtn: TextView
    private lateinit var proPanel: LinearLayout
    private val lookChips = ArrayList<TextView>()
    private val zoomChips = ArrayList<Pair<Float, TextView>>()
    private val proRows = HashMap<String, Pair<SeekBar, TextView>>()
    private var insetTop = 0
    private var insetBottom = 0

    private var lastUri: Uri? = null
    private var lastIsVideo = false
    private val jobLock = Mutex()
    private var jobsWaiting = 0

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.CAMERA] == true) startCamera()
            else toast("Ember needs the camera permission to work.")
        }

    private val orientationListener by lazy {
        object : OrientationEventListener(this@MainActivity) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val r = when (o) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                imageCapture?.targetRotation = r
                if (recording == null) videoCapture?.targetRotation = r
            }
        }
    }

    // =====================================================================
    // Setup
    // =====================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        prefs = getSharedPreferences("ember", MODE_PRIVATE)
        Settings.prefs = prefs
        if (prefs.contains("grid")) {
            // Older Ember kept the grid and originals choices under other names.
            Settings.set(Settings.GRID, if (prefs.getBoolean("grid", false)) 1 else 0)
            Settings.set(Settings.ORIGINALS, if (prefs.getBoolean("originals", true)) 0 else 1)
            prefs.edit().remove("grid").remove("originals").apply()
        }
        lookIndex = prefs.getInt("look", 0).coerceIn(0, Looks.all.size - 1)
        hideFaces = prefs.getBoolean("faces", false)
        meMode = prefs.getBoolean("me", false)
        qualityIndex = prefs.getInt("quality", 0).coerceIn(0, qualityNames.size - 1)
        videoMode = prefs.getBoolean("video", false)
        buildUi()
        refreshAll()

        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) startCamera()
        else permissionLauncher.launch(needed)
    }

    override fun onResume() {
        super.onResume()
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
        startHelpers()
    }

    override fun onPause() {
        super.onPause()
        orientationListener.disable()
        cancelCountdown()
        stopHelpers()
        if (recording != null) stopRecording()
    }

    private fun savePrefs() {
        prefs.edit()
            .putInt("look", lookIndex).putBoolean("faces", hideFaces).putBoolean("me", meMode)
            .putInt("quality", qualityIndex).putBoolean("video", videoMode)
            .apply()
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).roundToInt()

    private fun label(text: String, size: Float = 12f, bold: Boolean = true): TextView = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(Color.WHITE)
        letterSpacing = 0.14f
        typeface = Typeface.create("sans-serif-medium", if (bold) Typeface.BOLD else Typeface.NORMAL)
        gravity = Gravity.CENTER
        setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        // Preview area
        previewBox = FrameLayout(this)
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        vignetteView = VignetteView(this)
        gridView = GridView(this)
        focusView = FocusView(this)
        assistView = AssistView(this)
        countView = label("", 64f).apply { visibility = View.GONE; setShadowLayer(12f, 0f, 0f, Color.BLACK) }
        previewBox.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        previewBox.addView(vignetteView, FrameLayout.LayoutParams(-1, -1))
        previewBox.addView(assistView, FrameLayout.LayoutParams(-1, -1))
        previewBox.addView(gridView, FrameLayout.LayoutParams(-1, -1))
        previewBox.addView(focusView, FrameLayout.LayoutParams(-1, -1))
        previewBox.addView(countView, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        root.addView(previewBox, FrameLayout.LayoutParams(-1, -1))
        setupGestures()
        previewView.previewStreamState.observe(this) { state ->
            if (state == PreviewView.StreamState.STREAMING) applyPreviewLook()
        }

        // Top bar
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        flashBtn = label("FLASH OFF")
        qualityBtn = label("4K 30")
        moreBtn = label("MORE")
        facesBtn = label("FACES")
        meBtn = label("2D ME")
        proBtn = label("PRO")
        listOf(flashBtn, qualityBtn, facesBtn, meBtn, proBtn, moreBtn).forEach {
            it.textSize = 11f
            it.setPadding(dp(4f), dp(8f), dp(4f), dp(8f))
            topBar.addView(it, LinearLayout.LayoutParams(0, -2, 1f))
        }
        flashBtn.setOnClickListener { cycleFlash() }
        qualityBtn.setOnClickListener {
            if (recording != null) return@setOnClickListener
            if (!videoMode) {
                // In photo mode this button flips through Samsung's processing modes (Night, HDR...).
                val modes = allowedOptions(Settings.PROCESS) ?: listOf(0)
                if (modes.size <= 1) {
                    toast(if (extensions == null) "Still checking for Night and HDR modes…" else "Night and HDR modes aren't available on this camera")
                    return@setOnClickListener
                }
                val at = modes.indexOf(Settings[Settings.PROCESS])
                Settings.set(Settings.PROCESS, modes[(at + 1) % modes.size])
                resetManual(); bindCamera()
                if (Settings[Settings.PROCESS] == 3) toast("NIGHT: hold still for a moment after you tap")
                return@setOnClickListener
            }
            val at = qualityCycle.indexOf(qualityIndex)
            qualityIndex = qualityCycle[(at + 1) % qualityCycle.size]
            savePrefs(); refreshAll(); bindCamera()
        }
        moreBtn.setOnClickListener { openSettings() }
        facesBtn.setOnClickListener {
            hideFaces = !hideFaces; savePrefs(); refreshAll()
            toast(if (hideFaces) "Faces will be covered with the orange circle after you shoot" else "Face circle off")
        }
        meBtn.setOnClickListener {
            meMode = !meMode; savePrefs(); refreshAll()
            toast(if (meMode) "After you record, you turn into a ${BodyStyle.at(Settings[Settings.STYLE]).label.lowercase()} drawing. Change the style in MORE." else "2D ME off")
        }
        proBtn.setOnClickListener {
            if (activeExtension != ExtensionMode.NONE) {
                toast("Pro controls are off while ${Settings.text(Settings.PROCESS)} processing is on (change it in MORE)")
                return@setOnClickListener
            }
            proPanel.visibility = if (proPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE; refreshAll()
        }
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        timerView = label("", 14f).apply {
            visibility = View.GONE
            background = GradientDrawable().apply { setColor(CORAL); cornerRadius = dp(14f).toFloat() }
            setPadding(dp(12f), dp(4f), dp(12f), dp(4f))
        }
        root.addView(timerView, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        statusView = label("", 11f).apply {
            visibility = View.GONE
            background = GradientDrawable().apply { setColor(Color.argb(200, 20, 20, 20)); cornerRadius = dp(14f).toFloat() }
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
        }
        root.addView(statusView, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        // Bottom controls
        bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.argb(230, 0, 0, 0), Color.argb(120, 0, 0, 0), Color.TRANSPARENT)
            )
        }

        proPanel = buildProPanel()
        proPanel.visibility = View.GONE
        bottom.addView(proPanel, LinearLayout.LayoutParams(-1, -2))

        zoomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        bottom.addView(zoomRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f) })

        val lookScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        lookRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(dp(12f), 0, dp(12f), 0) }
        Looks.all.forEachIndexed { i, look ->
            val chip = label(look.name, 11f)
            chip.setOnClickListener { lookIndex = i; savePrefs(); refreshAll(); applyPreviewLook() }
            lookChips.add(chip)
            lookRow.addView(chip)
        }
        lookScroll.addView(lookRow, FrameLayout.LayoutParams(-2, -2))
        bottom.addView(lookScroll, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4f) })

        val shutterRow = FrameLayout(this)
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.rgb(30, 30, 30))
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) { outline.setOval(0, 0, view.width, view.height) }
            }
            clipToOutline = true
            setOnClickListener { openLast() }
        }
        shutter = ShutterView(this).apply { setOnClickListener { onShutter() } }
        flipBtn = label("FLIP", 11f).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.rgb(30, 30, 30)) }
            setOnClickListener {
                if (recording != null) return@setOnClickListener
                backCamera = !backCamera; resetManual(); bindCamera()
            }
        }
        shutterRow.addView(thumb, FrameLayout.LayoutParams(dp(50f), dp(50f), Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = dp(36f) })
        shutterRow.addView(shutter, FrameLayout.LayoutParams(dp(78f), dp(78f), Gravity.CENTER))
        shutterRow.addView(flipBtn, FrameLayout.LayoutParams(dp(50f), dp(50f), Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = dp(36f) })
        bottom.addView(shutterRow, LinearLayout.LayoutParams(-1, dp(96f)).apply { topMargin = dp(4f) })

        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        photoTab = label("PHOTO", 12f)
        videoTab = label("VIDEO", 12f)
        photoTab.setOnClickListener { setVideoMode(false) }
        videoTab.setOnClickListener { setVideoMode(true) }
        modeRow.addView(photoTab)
        modeRow.addView(videoTab)
        bottom.addView(modeRow, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(4f) })

        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            insetTop = bars.top
            insetBottom = bars.bottom
            topBar.setPadding(0, insetTop + dp(4f), 0, 0)
            bottom.setPadding(0, dp(10f), 0, insetBottom + dp(6f))
            (timerView.layoutParams as FrameLayout.LayoutParams).topMargin = insetTop + dp(52f)
            (statusView.layoutParams as FrameLayout.LayoutParams).topMargin = insetTop + dp(84f)
            layoutPreview()
            insets
        }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layoutPreview() }
        setContentView(root)
    }

    /** Photo = 3:4 frame under the top bar. Video = 9:16 frame from the top. */
    private fun layoutPreview() {
        val w = root.width
        if (w == 0) return
        val h = if (videoMode) w * 16 / 9 else w * 4 / 3
        val top = if (videoMode) insetTop else insetTop + dp(48f)
        val lp = previewBox.layoutParams as FrameLayout.LayoutParams
        if (lp.height != h || lp.topMargin != top) {
            lp.width = w; lp.height = h; lp.topMargin = top; lp.gravity = Gravity.TOP
            previewBox.layoutParams = lp
        }
    }

    // =====================================================================
    // UI state
    // =====================================================================

    private fun refreshAll() {
        val dim = Color.argb(140, 255, 255, 255)
        flashBtn.text = if (videoMode) (if (flashIndex == 2) "LIGHT ON" else "LIGHT OFF") else flashNames[flashIndex]
        if (videoMode) {
            qualityBtn.text = qualityNames[qualityIndex] + if (hdrVideoOn) " HDR" else ""
            qualityBtn.setTextColor(Color.WHITE)
        } else {
            val on = activeExtension != ExtensionMode.NONE
            qualityBtn.text = if (on) Settings.text(Settings.PROCESS) else "NORMAL"
            qualityBtn.setTextColor(if (on) CORAL else dim)
        }
        moreBtn.setTextColor(dim)
        gridView.visibility = if (Settings.on(Settings.GRID)) View.VISIBLE else View.GONE
        assistView.levelOn = Settings.on(Settings.LEVEL)
        assistView.histTop = if (videoMode) dp(52f).toFloat() else 0f
        facesBtn.text = if (hideFaces) "FACES ●" else "FACES ○"
        facesBtn.setTextColor(if (hideFaces) CORAL else dim)
        meBtn.text = if (meMode) "2D ME ●" else "2D ME ○"
        meBtn.setTextColor(if (meMode) CORAL else dim)
        meBtn.visibility = if (videoMode) View.VISIBLE else View.GONE
        proBtn.setTextColor(if (activeExtension == ExtensionMode.NONE && (proPanel.visibility == View.VISIBLE || isManual())) CORAL else dim)
        if (activeExtension != ExtensionMode.NONE && proPanel.visibility == View.VISIBLE) proPanel.visibility = View.GONE
        lookChips.forEachIndexed { i, chip -> chip.setTextColor(if (i == lookIndex) CORAL else dim) }
        photoTab.setTextColor(if (!videoMode) Color.WHITE else dim)
        videoTab.setTextColor(if (videoMode) Color.WHITE else dim)
        shutter.videoMode = videoMode
        shutter.recording = recording != null
        vignetteView.strength = Looks.all[lookIndex].vignette
        layoutPreview()
        refreshPro()
    }

    private fun setVideoMode(on: Boolean) {
        if (recording != null || videoMode == on) return
        videoMode = on
        if (flashIndex == 1) flashIndex = 0
        savePrefs(); resetManual(); refreshAll(); bindCamera()
    }

    private fun cycleFlash() {
        if (videoMode) {
            flashIndex = if (flashIndex == 2) 0 else 2
            camera?.cameraControl?.enableTorch(flashIndex == 2)
        } else {
            flashIndex = (flashIndex + 1) % 3
            imageCapture?.flashMode = flashModeNow()
        }
        refreshAll()
    }

    private fun flashModeNow() = when (flashIndex) {
        1 -> ImageCapture.FLASH_MODE_AUTO
        2 -> ImageCapture.FLASH_MODE_ON
        else -> ImageCapture.FLASH_MODE_OFF
    }

    /** Tints the live preview so you see the look while you frame the shot. */
    private fun applyPreviewLook() {
        val tv = findTexture(previewView) ?: return
        val look = Looks.all[lookIndex]
        if (look.isClean) tv.setLayerPaint(null)
        else tv.setLayerPaint(Paint().apply { colorFilter = ColorMatrixColorFilter(look.previewMatrix()) })
    }

    private fun findTexture(v: View): TextureView? {
        if (v is TextureView) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findTexture(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun setStatus(text: String?) {
        if (text == null) statusView.visibility = View.GONE
        else { statusView.text = text; statusView.visibility = View.VISIBLE }
    }

    // =====================================================================
    // Camera
    // =====================================================================

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val p = future.get()
            provider = p
            bindCamera()
            // Samsung's own photo processing (Night, HDR, Portrait...) comes through "extensions".
            try {
                val ef = ExtensionsManager.getInstanceAsync(this, p)
                ef.addListener({
                    extensions = try { ef.get() } catch (e: Exception) { null }
                    if (!videoMode && Settings[Settings.PROCESS] != 0) bindCamera()
                }, ContextCompat.getMainExecutor(this))
            } catch (_: Throwable) { }
        }, ContextCompat.getMainExecutor(this))
        prepareFullBodyFinder()
    }

    /** Asks Google Play to download the full-body finder ahead of time (it's small). */
    private fun prepareFullBodyFinder() {
        if (Settings[Settings.FINDER] != 0) return
        try {
            val seg = FaceFinder.subjectSegmenter()
            val req = com.google.android.gms.common.moduleinstall.ModuleInstallRequest.newBuilder().addApi(seg).build()
            com.google.android.gms.common.moduleinstall.ModuleInstall.getClient(this).installModules(req)
                .addOnCompleteListener { try { seg.close() } catch (_: Exception) { } }
        } catch (_: Throwable) { }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            result.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY)?.let { liveIso = it }
            result.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME)?.let { liveShutterNs = it }
        }
    }

    private fun baseSelector() = if (backCamera) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA

    /** PROCESSING choice -> CameraX extension mode. */
    private fun extensionFor(i: Int) = when (i) {
        1 -> ExtensionMode.AUTO
        2 -> ExtensionMode.HDR
        3 -> ExtensionMode.NIGHT
        4 -> ExtensionMode.BOKEH
        5 -> ExtensionMode.FACE_RETOUCH
        else -> ExtensionMode.NONE
    }

    private fun extensionAvailable(mode: Int): Boolean {
        val em = extensions ?: return false
        return try { em.isExtensionAvailable(baseSelector(), mode) } catch (e: Exception) { false }
    }

    /** Which settings options this camera can actually do right now (null = all of them). */
    private fun allowedOptions(s: Setting): List<Int>? {
        val p = provider
        return when (s) {
            Settings.PROCESS -> listOf(0) + (1..5).filter { extensionAvailable(extensionFor(it)) }
            Settings.FORMAT -> {
                val info = currentPhotoInfo(p) ?: return listOf(0)
                val f = try { ImageCapture.getImageCaptureCapabilities(info).supportedOutputFormats } catch (e: Exception) { emptySet() }
                listOf(0) + listOfNotNull(
                    1.takeIf { ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR in f },
                    2.takeIf { ImageCapture.OUTPUT_FORMAT_RAW_JPEG in f },
                )
            }
            Settings.HDR_VIDEO -> {
                val info = try { p?.getCameraInfo(baseSelector()) } catch (e: Exception) { null } ?: return listOf(0)
                val ok = try { Recorder.getVideoCapabilities(info).supportedDynamicRanges.contains(DynamicRange.HLG_10_BIT) } catch (e: Exception) { false }
                if (ok) listOf(0, 1) else listOf(0)
            }
            else -> null
        }
    }

    private fun currentPhotoInfo(p: ProcessCameraProvider?): CameraInfo? {
        p ?: return null
        val mode = extensionFor(Settings[Settings.PROCESS])
        val sel = if (mode != ExtensionMode.NONE && extensionAvailable(mode)) {
            try { extensions!!.getExtensionEnabledCameraSelector(baseSelector(), mode) } catch (e: Exception) { baseSelector() }
        } else baseSelector()
        return try { p.getCameraInfo(sel) } catch (e: Exception) { null }
    }

    private fun bindCamera() {
        val p = provider ?: return
        p.unbindAll()
        camera = null
        imageCapture = null
        videoCapture = null
        activeExtension = ExtensionMode.NONE
        hdrVideoOn = false
        val base = baseSelector()
        var selector = base
        if (!videoMode) {
            val mode = extensionFor(Settings[Settings.PROCESS])
            if (mode != ExtensionMode.NONE && extensionAvailable(mode)) {
                try {
                    selector = extensions!!.getExtensionEnabledCameraSelector(base, mode)
                    activeExtension = mode
                } catch (_: Exception) { }
            }
        }
        val info: CameraInfo? = try { p.getCameraInfo(selector) } catch (e: Exception) { null }

        val ratio = if (videoMode) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val previewBuilder = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build())
        if (activeExtension == ExtensionMode.NONE) Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(captureCallback)

        val cases = ArrayList<UseCase>()
        if (videoMode) {
            val uhd = qualityUhd[qualityIndex]
            var fps = qualityFps[qualityIndex]
            if (fps == 24 && info != null && info.supportedFrameRateRanges.none { it.lower <= 24 && it.upper >= 24 }) {
                toast("24 fps isn't available here, using 30")
                fps = 30
            }
            recordFps = fps
            recordBitrateFactor = when (Settings[Settings.BITRATE]) { 1 -> 0.32; 2 -> 0.12; else -> 0.2 }
            val caps = info?.let { try { Recorder.getVideoCapabilities(it) } catch (e: Exception) { null } }
            val wantHdr = Settings[Settings.HDR_VIDEO] == 1 && caps?.supportedDynamicRanges?.contains(DynamicRange.HLG_10_BIT) == true
            val quality = if (uhd) Quality.UHD else Quality.FHD
            val px = if (uhd) 3840 * 2160 else 1920 * 1080
            val maxRate = if (Settings[Settings.BITRATE] == 1) 200_000_000L else 120_000_000L
            val bitrate = (px.toLong() * fps * recordBitrateFactor).toLong().coerceIn(16_000_000L, maxRate).toInt()
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(quality, FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD)))
                .setTargetVideoEncodingBitRate(bitrate)
                .build()
            val vb = VideoCapture.Builder(recorder)
            if (fps != 30) vb.setTargetFrameRate(Range(fps, fps))
            if (wantHdr) { vb.setDynamicRange(DynamicRange.HLG_10_BIT); hdrVideoOn = true }
            when (Settings[Settings.STAB]) {
                1 -> {
                    val previewStab = info?.let { try { Preview.getPreviewCapabilities(it).isStabilizationSupported } catch (e: Exception) { false } } == true
                    if (previewStab) previewBuilder.setPreviewStabilizationEnabled(true)
                    else if (caps?.isStabilizationSupported == true) vb.setVideoStabilizationEnabled(true)
                }
                2 -> vb.setVideoStabilizationEnabled(false)
                else -> if (caps?.isStabilizationSupported == true) vb.setVideoStabilizationEnabled(true)
            }
            videoCapture = vb.build()
            cases.add(videoCapture!!)
        } else {
            val formats = info?.let { try { ImageCapture.getImageCaptureCapabilities(it).supportedOutputFormats } catch (e: Exception) { null } } ?: emptySet()
            captureFormat = when {
                Settings[Settings.FORMAT] == 1 && ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR in formats -> ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR
                Settings[Settings.FORMAT] == 2 && ImageCapture.OUTPUT_FORMAT_RAW_JPEG in formats -> ImageCapture.OUTPUT_FORMAT_RAW_JPEG
                else -> ImageCapture.OUTPUT_FORMAT_JPEG
            }
            val res = ResolutionSelector.Builder()
                .setAspectRatioStrategy(ratio)
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            if (Settings[Settings.SIZE] == 1 && activeExtension == ExtensionMode.NONE) res.setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
            val ib = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setJpegQuality(jpegQuality())
                .setFlashMode(flashModeNow())
                .setResolutionSelector(res.build())
            if (captureFormat != ImageCapture.OUTPUT_FORMAT_JPEG) ib.setOutputFormat(captureFormat)
            if (activeExtension == ExtensionMode.NONE && info != null) applyDetail(ib, info)
            imageCapture = ib.build()
            cases.add(imageCapture!!)
        }
        val preview = previewBuilder.build()
        preview.setSurfaceProvider(previewView.surfaceProvider)
        cases.add(0, preview)

        camera = try {
            p.bindToLifecycle(this, selector, *cases.toTypedArray())
        } catch (e: Exception) {
            // Some phones can't do every combo (for example 4K 60 HDR on the front camera). Fall back safely.
            when {
                videoMode && Settings[Settings.HDR_VIDEO] == 1 -> {
                    toast("HDR video isn't available with ${qualityNames[qualityIndex]} here, turned HDR off")
                    Settings.set(Settings.HDR_VIDEO, 0); bindCamera(); return
                }
                videoMode && Settings[Settings.STAB] == 1 -> {
                    Settings.set(Settings.STAB, 0); bindCamera(); return
                }
                videoMode && qualityIndex != 3 -> {
                    toast("${qualityNames[qualityIndex]} isn't available here, using HD 30")
                    qualityIndex = 3; savePrefs(); refreshAll(); bindCamera(); return
                }
                // Undo the riskiest photo setting first, one at a time.
                !videoMode && Settings[Settings.SIZE] == 1 && activeExtension == ExtensionMode.NONE -> {
                    toast("MAXIMUM photo size didn't work here, using STANDARD")
                    Settings.set(Settings.SIZE, 0); bindCamera(); return
                }
                !videoMode && captureFormat != ImageCapture.OUTPUT_FORMAT_JPEG -> {
                    toast("${Settings.text(Settings.FORMAT)} didn't work here, using JPEG")
                    Settings.set(Settings.FORMAT, 0); bindCamera(); return
                }
                !videoMode && activeExtension != ExtensionMode.NONE -> {
                    toast("${Settings.text(Settings.PROCESS)} processing didn't start here, using NORMAL")
                    Settings.set(Settings.PROCESS, 0); bindCamera(); return
                }
            }
            toast("Camera couldn't start: ${e.message}")
            null
        }
        val cam = camera ?: return
        if (videoMode && flashIndex == 2) cam.cameraControl.enableTorch(true)
        readCapabilities(cam)
        buildZoomChips(cam)
        applyManual()
        applyPreviewLook()
        refreshAll()
    }

    private fun jpegQuality() = when (Settings[Settings.JPEG]) { 1 -> 95; 2 -> 90; else -> 100 }

    /** DETAIL: how the camera sharpens and cleans up noise in still photos. */
    private fun applyDetail(b: ImageCapture.Builder, info: CameraInfo) {
        val choice = Settings[Settings.DETAIL]
        if (choice == 0) return
        val c2 = Camera2CameraInfo.from(info)
        val edges = c2.getCameraCharacteristic(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
        val nr = c2.getCameraCharacteristic(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
        val ext = Camera2Interop.Extender(b)
        if (choice == 1) {
            if (CaptureRequest.EDGE_MODE_HIGH_QUALITY in edges) ext.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
            if (CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL in nr) ext.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
            else if (CaptureRequest.NOISE_REDUCTION_MODE_FAST in nr) ext.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        } else {
            if (CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY in nr) ext.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            if (CaptureRequest.EDGE_MODE_FAST in edges) ext.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
        }
    }

    private fun readCapabilities(cam: Camera) {
        if (activeExtension != ExtensionMode.NONE) {
            isoChoices = emptyList(); shutterChoices = emptyList(); return
        }
        try { readCapabilitiesInner(cam) } catch (e: Exception) { isoChoices = emptyList(); shutterChoices = emptyList() }
    }

    private fun readCapabilitiesInner(cam: Camera) {
        val info = Camera2CameraInfo.from(cam.cameraInfo)
        val isoRange: Range<Int>? = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val expRange: Range<Long>? = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        minFocusDiopters = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val caps = info.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val manual = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val allIso = listOf(50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400)
        isoChoices = if (manual && isoRange != null) allIso.filter { it in isoRange.lower..isoRange.upper } else emptyList()
        val denoms = listOf(8000, 6400, 5000, 4000, 3200, 2500, 2000, 1600, 1250, 1000, 800, 640, 500, 400, 320, 250, 200, 160, 125, 100, 80, 60, 50, 48, 40, 30, 25, 20, 15, 10, 8, 6, 4, 3, 2)
        val allShutter = denoms.map { 1_000_000_000L / it } + listOf(1_000_000_000L)
        val maxForVideo = 1_000_000_000L / recordFps
        shutterChoices = if (manual && expRange != null) {
            allShutter.filter { it in expRange.lower..expRange.upper && (!videoMode || it <= maxForVideo) }
        } else emptyList()
        // Pro rows that this camera can't do get hidden.
        proRows["ISO"]?.let { setRowEnabled("ISO", isoChoices.isNotEmpty(), isoChoices.size) }
        proRows["SHUTTER"]?.let { setRowEnabled("SHUTTER", shutterChoices.isNotEmpty(), shutterChoices.size) }
        proRows["FOCUS"]?.let { setRowEnabled("FOCUS", minFocusDiopters > 0f, 100) }
        val ev = cam.cameraInfo.exposureState
        proRows["EV"]?.first?.max = max(0, ev.exposureCompensationRange.upper - ev.exposureCompensationRange.lower)
        proRows["EV"]?.first?.progress = evIndex - ev.exposureCompensationRange.lower
    }

    private fun setRowEnabled(key: String, on: Boolean, choices: Int) {
        val (bar, value) = proRows[key] ?: return
        (bar.parent as View).visibility = if (on) View.VISIBLE else View.GONE
        bar.max = choices
        if (!on) value.text = "AUTO"
    }

    private fun buildZoomChips(cam: Camera) {
        zoomRow.removeAllViews()
        zoomChips.clear()
        val zs = cam.cameraInfo.zoomState.value
        val minZ = zs?.minZoomRatio ?: 1f
        val maxZ = zs?.maxZoomRatio ?: 1f
        val stops = ArrayList<Float>()
        if (minZ < 0.95f) stops.add(minZ)
        stops.add(1f)
        if (maxZ >= 2f) stops.add(2f)
        if (maxZ >= 3f) stops.add(3f)
        if (maxZ >= 10f && backCamera) stops.add(10f)
        for (z in stops) {
            val t = label(zoomText(z), 11f).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(140, 30, 30, 30)) }
                setOnClickListener { camera?.cameraControl?.setZoomRatio(z); highlightZoom(z) }
            }
            zoomRow.addView(t, LinearLayout.LayoutParams(dp(42f), dp(42f)).apply { marginStart = dp(4f); marginEnd = dp(4f) })
            zoomChips.add(z to t)
        }
        highlightZoom(zs?.zoomRatio ?: 1f)
    }

    private fun zoomText(z: Float): String {
        val s = if (z < 1f) String.format(java.util.Locale.US, "%.1f", z).removePrefix("0") else if (z % 1f == 0f) z.toInt().toString() else String.format(java.util.Locale.US, "%.1f", z)
        return s + "×"
    }

    private fun highlightZoom(z: Float) {
        var best: TextView? = null
        var bestD = Float.MAX_VALUE
        for ((stop, view) in zoomChips) {
            val d = kotlin.math.abs(stop - z)
            if (d < bestD) { bestD = d; best = view }
            view.setTextColor(Color.argb(170, 255, 255, 255))
        }
        best?.setTextColor(CORAL)
    }

    private fun setupGestures() {
        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val cam = camera ?: return true
                val zs = cam.cameraInfo.zoomState.value ?: return true
                val z = (zs.zoomRatio * d.scaleFactor).coerceIn(zs.minZoomRatio, zs.maxZoomRatio)
                cam.cameraControl.setZoomRatio(z)
                highlightZoom(z)
                return true
            }
        })
        previewView.setOnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev)
            if (ev.action == MotionEvent.ACTION_UP && !scaleDetector.isInProgress && ev.eventTime - ev.downTime < 300) {
                focusAt(ev.x, ev.y)
            }
            true
        }
    }

    private fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        if (focusValue != 0) { focusValue = 0; applyManual(); refreshPro() }
        val point = previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB)
            .setAutoCancelDuration(4, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)
        focusView.show(x, y)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // Volume buttons work as a shutter, like the built-in camera.
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event?.repeatCount == 0) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // =====================================================================
    // Pro controls
    // =====================================================================

    private fun isManual() = isoIndex != 0 || shutterIndex != 0 || wbIndex != 0 || focusValue != 0 || evIndex != 0

    private fun resetManual() {
        isoIndex = 0; shutterIndex = 0; wbIndex = 0; focusValue = 0; evIndex = 0
        proRows.values.forEach { it.first.progress = 0 }
        camera?.cameraInfo?.exposureState?.let { proRows["EV"]?.first?.progress = -it.exposureCompensationRange.lower }
    }

    private fun buildProPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(8f), dp(16f), dp(4f))
            background = GradientDrawable().apply { setColor(Color.argb(170, 0, 0, 0)); cornerRadius = dp(18f).toFloat() }
        }
        fun row(key: String, onChange: (Int) -> Unit) {
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val name = label(key, 10f).apply { gravity = Gravity.START; setPadding(0, dp(4f), 0, dp(4f)) }
            val bar = SeekBar(this).apply {
                progressTintList = ColorStateList.valueOf(CORAL)
                thumbTintList = ColorStateList.valueOf(Color.WHITE)
                progressBackgroundTintList = ColorStateList.valueOf(Color.argb(90, 255, 255, 255))
            }
            val value = label("AUTO", 10f).apply { gravity = Gravity.END; setPadding(0, dp(4f), 0, dp(4f)) }
            value.setOnClickListener { bar.progress = 0; onChange(0) }
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) onChange(p) }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
            line.addView(name, LinearLayout.LayoutParams(dp(78f), -2))
            line.addView(bar, LinearLayout.LayoutParams(0, -2, 1f))
            line.addView(value, LinearLayout.LayoutParams(dp(92f), -2))
            panel.addView(line)
            proRows[key] = bar to value
        }
        row("ISO") { isoIndex = it; applyManual(); refreshPro() }
        row("SHUTTER") { shutterIndex = it; applyManual(); refreshPro() }
        row("WHITE BAL") { wbIndex = it; applyManual(); refreshPro() }
        row("FOCUS") { focusValue = it; applyManual(); refreshPro() }
        row("EV") { p ->
            val ev = camera?.cameraInfo?.exposureState
            if (ev != null) {
                evIndex = p + ev.exposureCompensationRange.lower
                camera?.cameraControl?.setExposureCompensationIndex(evIndex)
            }
            refreshPro()
        }
        proRows["WHITE BAL"]?.first?.max = wbNames.size - 1
        proRows["EV"]?.second?.setOnClickListener {
            val ev = camera?.cameraInfo?.exposureState
            evIndex = 0
            camera?.cameraControl?.setExposureCompensationIndex(0)
            if (ev != null) proRows["EV"]?.first?.progress = -ev.exposureCompensationRange.lower
            refreshPro()
        }
        val reset = label("RESET ALL TO AUTO", 10f).apply {
            setTextColor(CORAL)
            setOnClickListener {
                resetManual()
                camera?.cameraControl?.setExposureCompensationIndex(0)
                camera?.let { readCapabilities(it) }
                applyManual(); refreshPro()
            }
        }
        panel.addView(reset)
        return panel
    }

    private fun shutterText(ns: Long): String =
        if (ns >= 500_000_000L) String.format(java.util.Locale.US, "%.1fs", ns / 1e9) else "1/${(1e9 / ns).roundToInt()}"

    private fun refreshPro() {
        if (!::proPanel.isInitialized) return
        proRows["ISO"]?.second?.text = if (isoIndex == 0) "AUTO $liveIso" else "${isoChoices.getOrNull(isoIndex - 1) ?: liveIso}"
        proRows["SHUTTER"]?.second?.text = if (shutterIndex == 0) "AUTO ${shutterText(liveShutterNs)}"
            else shutterText(shutterChoices.getOrNull(shutterIndex - 1) ?: liveShutterNs)
        proRows["WHITE BAL"]?.second?.text = wbNames[wbIndex.coerceIn(0, wbNames.size - 1)]
        proRows["FOCUS"]?.second?.text = when {
            focusValue == 0 -> "AUTO"
            focusValue >= 100 -> "FAR ∞"
            else -> {
                val d = focusDiopters()
                if (d <= 0f) "FAR ∞" else String.format(java.util.Locale.US, "%.2fm", 1f / d)
            }
        }
        val ev = camera?.cameraInfo?.exposureState
        proRows["EV"]?.second?.text = if (ev == null || evIndex == 0) "0" else {
            val v = evIndex * ev.exposureCompensationStep.toFloat()
            (if (v > 0) "+" else "") + String.format(java.util.Locale.US, "%.1f", v)
        }
        proPanel.removeCallbacks(proTicker)
        if (proPanel.visibility == View.VISIBLE) proPanel.postDelayed(proTicker, 500)
    }

    private val proTicker = Runnable { refreshPro() }

    private fun focusDiopters(): Float = minFocusDiopters * (1f - (focusValue - 1) / 99f)

    private fun applyManual() {
        val cam = camera ?: return
        if (activeExtension != ExtensionMode.NONE) { refreshAll(); return }
        val b = CaptureRequestOptions.Builder()
        if ((isoIndex != 0 && isoChoices.isNotEmpty()) || (shutterIndex != 0 && shutterChoices.isNotEmpty())) {
            val iso = isoChoices.getOrNull(isoIndex - 1) ?: liveIso
            val exp = shutterChoices.getOrNull(shutterIndex - 1) ?: liveShutterNs
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            val frame = if (videoMode) 1_000_000_000L / recordFps else max(exp, 33_333_333L)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, max(frame, exp))
        }
        if (wbIndex != 0) b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, wbModes[wbIndex])
        if (focusValue != 0 && minFocusDiopters > 0f) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopters().coerceAtLeast(0f))
        }
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(b.build())
        refreshAll()
    }

    // =====================================================================
    // Shooting
    // =====================================================================

    private fun onShutter() {
        if (videoMode) {
            if (recording == null) startRecording() else stopRecording()
        } else if (countdown != null) {
            cancelCountdown()
        } else {
            val secs = when (Settings[Settings.TIMER]) { 1 -> 3; 2 -> 10; else -> 0 }
            if (secs == 0) takePhoto() else startCountdown(secs)
        }
    }

    private fun startCountdown(secs: Int) {
        var left = secs
        countView.visibility = View.VISIBLE
        val r = object : Runnable {
            override fun run() {
                if (left == 0) {
                    countView.visibility = View.GONE
                    countdown = null
                    takePhoto()
                    return
                }
                countView.text = left.toString()
                countView.scaleX = 1.3f; countView.scaleY = 1.3f
                countView.animate().scaleX(1f).scaleY(1f).setDuration(300).start()
                left--
                countView.postDelayed(this, 1000)
            }
        }
        countdown = r
        r.run()
    }

    private fun cancelCountdown() {
        countdown?.let { countView.removeCallbacks(it) }
        countdown = null
        countView.visibility = View.GONE
    }

    private fun takePhoto() {
        val ic = imageCapture ?: return
        shutter.pulse()
        previewBox.animate().alpha(0.3f).setDuration(60).withEndAction { previewBox.animate().alpha(1f).setDuration(160).start() }.start()
        val look = Looks.all[lookIndex]
        val faces = hideFaces
        if (captureFormat == ImageCapture.OUTPUT_FORMAT_RAW_JPEG) { takeRawPhoto(ic, look, faces); return }
        if (activeExtension == ExtensionMode.NIGHT) setStatus("Hold still…")
        ic.takePicture(ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val rotation = image.imageInfo.rotationDegrees
                var bytes: ByteArray? = null
                var bmp: Bitmap? = null
                try {
                    // JPEG and Ultra HDR JPEG (JPEG_R) both arrive as finished JPEG bytes.
                    if (image.format == android.graphics.ImageFormat.JPEG || image.format == JPEG_R) {
                        val buf = image.planes[0].buffer
                        bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                    } else bmp = image.toBitmap()
                } finally { image.close() }
                setStatus(null)
                lifecycleScope.launch { handlePhoto(bytes, bmp, rotation, look, faces) }
            }

            override fun onError(exception: ImageCaptureException) {
                setStatus(null)
                toast("Photo didn't save: ${exception.message}")
            }
        })
    }

    /** RAW + JPEG: the DNG goes straight to the album, the JPEG gets the look like any photo. */
    private fun takeRawPhoto(ic: ImageCapture, look: Look, faces: Boolean) {
        val stamp = System.nanoTime()
        val rawFile = File(cacheDir, "raw_$stamp.dng")
        val jpgFile = File(cacheDir, "jpg_$stamp.jpg")
        var left = 2
        setStatus("Saving RAW…")
        val done = {
            lifecycleScope.launch {
                try {
                    if (rawFile.exists() && rawFile.length() > 0) {
                        withContext(Dispatchers.IO) { MediaSaver.saveFile(this@MainActivity, rawFile, "image/x-adobe-dng", "dng") }
                    } else toast("The RAW file didn't save")
                    if (jpgFile.exists() && jpgFile.length() > 0) {
                        val bytes = withContext(Dispatchers.IO) { jpgFile.readBytes() }
                        val rotation = withContext(Dispatchers.IO) { MediaSaver.exifRotation(jpgFile) }
                        handlePhoto(bytes, null, rotation, look, faces)
                    }
                } finally {
                    rawFile.delete(); jpgFile.delete()
                    setStatus(null)
                }
            }
        }
        ic.takePicture(
            ImageCapture.OutputFileOptions.Builder(rawFile).build(),
            ImageCapture.OutputFileOptions.Builder(jpgFile).build(),
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(results: ImageCapture.OutputFileResults) {
                    if (--left == 0) done()
                }

                override fun onError(exception: ImageCaptureException) {
                    toast("Photo problem: ${exception.message}")
                    if (--left == 0) done()
                }
            },
        )
    }

    private suspend fun handlePhoto(bytes: ByteArray?, raw: Bitmap?, rotation: Int, look: Look, faces: Boolean) {
        try {
            if (look.isClean && !faces && bytes != null) {
                // Untouched, full-quality photo straight from the camera.
                val uri = withContext(Dispatchers.IO) { MediaSaver.saveJpegBytes(this@MainActivity, bytes) }
                val small = withContext(Dispatchers.Default) { decodeSmall(bytes, rotation) }
                setLast(uri, false, small)
                return
            }
            setStatus(if (faces) "Hiding faces…" else "Developing…")
            val bmp = withContext(Dispatchers.Default) {
                val decoded = raw ?: BitmapFactory.decodeByteArray(bytes!!, 0, bytes.size, BitmapFactory.Options().apply { inMutable = true })
                rotate(decoded, rotation)
            }
            if (!look.isClean) PhotoLook.grade(bmp, look)
            var count = 0
            if (faces) count = PhotoLook.hideFaces(bmp)
            val quality = jpegQuality()
            val uri = withContext(Dispatchers.IO) {
                if (keepOriginals && bytes != null && faces) MediaSaver.saveJpegBytes(this@MainActivity, bytes, original = true)
                MediaSaver.saveBitmap(this@MainActivity, bmp, quality, bytes)
            }
            val small = Bitmap.createScaledBitmap(bmp, 200, 200 * bmp.height / bmp.width, true)
            bmp.recycle()
            setLast(uri, false, small)
            if (faces) toast(if (count == 0) "No faces found" else "Covered $count face${if (count == 1) "" else "s"}")
        } catch (e: Throwable) {
            // If anything goes wrong, never lose the shot.
            if (bytes != null) {
                val uri = withContext(Dispatchers.IO) { MediaSaver.saveJpegBytes(this@MainActivity, bytes) }
                setLast(uri, false, null)
                toast("Saved without the look (${e.javaClass.simpleName})")
            } else toast("Photo didn't save: ${e.message}")
        } finally {
            setStatus(null)
        }
    }

    private fun rotate(src: Bitmap, deg: Int): Bitmap {
        if (deg == 0) return if (src.isMutable) src else src.copy(Bitmap.Config.ARGB_8888, true)
        val m = Matrix().apply { postRotate(deg.toFloat()) }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (out !== src) src.recycle()
        return if (out.isMutable) out else out.copy(Bitmap.Config.ARGB_8888, true)
    }

    private fun decodeSmall(bytes: ByteArray, rotation: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inSampleSize = 16 }
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        return rotate(b, rotation)
    }

    private fun startRecording() {
        val vc = videoCapture ?: return
        val file = File(cacheDir, "rec_${MediaSaver.stamp()}.mp4")
        recordFile = file
        recordLook = Looks.all[lookIndex]
        recordHideFaces = hideFaces
        recordMe = meMode
        val fpsAtStart = recordFps
        var pending = vc.output.prepareRecording(this, FileOutputOptions.Builder(file).build())
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        recording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    timerView.text = "● 00:00"
                    timerView.visibility = View.VISIBLE
                    refreshAll()
                }
                is VideoRecordEvent.Status -> {
                    val s = event.recordingStats.recordedDurationNanos / 1_000_000_000L
                    timerView.text = String.format("● %02d:%02d", s / 60, s % 60)
                }
                is VideoRecordEvent.Finalize -> {
                    timerView.visibility = View.GONE
                    recording = null
                    refreshAll()
                    if (rebindAfterRecording) { rebindAfterRecording = false; bindCamera() }
                    if (!event.hasError() || event.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE) {
                        onVideoRecorded(file, recordLook, recordHideFaces, recordMe, fpsAtStart)
                    } else {
                        toast("Video didn't save (error ${event.error})")
                        file.delete()
                        if (jobsWaiting == 0) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }
        }
        refreshAll()
    }

    private fun stopRecording() {
        recording?.stop()
    }

    /** After recording: find faces, bake in the look and circles, then save. */
    private fun onVideoRecorded(file: File, look: Look, faces: Boolean, me: Boolean, fps: Int) {
        jobsWaiting++
        lifecycleScope.launch {
            jobLock.withLock {
                try {
                    processVideo(file, look, faces, me, fps)
                } finally {
                    jobsWaiting--
                    if (jobsWaiting == 0) {
                        setStatus(null)
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }
        }
    }

    private suspend fun processVideo(file: File, look: Look, faces: Boolean, me: Boolean, fps: Int) {
        if (look.isClean && !faces && !me) {
            saveUntouched(file)
            return
        }
        var people: MaskStore? = null
        var body: MaskStore? = null
        try {
            val rotation = FaceFinder.readRotation(file.absolutePath)
            var otherFaces: FaceTimeline? = null
            var myFaces: FaceTimeline? = null
            var dispW = 1
            var dispH = 1
            val style = BodyStyle.at(Settings[Settings.STYLE])
            val rate = when (Settings[Settings.RATE]) { 1 -> 8; 2 -> 24; else -> 12 }
            val outline = when (Settings[Settings.OUTLINE]) { 1 -> 0.0032f; 2 -> 0f; else -> 0.0062f }
            val circleOnMe = Settings[Settings.MY_FACE] == 0
            val fullBody = Settings[Settings.FINDER] == 0
            if (faces || me) {
                val label = if (me) "Finding you" else "Finding faces"
                setStatus("$label 0%")
                val tps = if (me) rate else FaceFinder.FACE_TICKS
                val scan = withContext(Dispatchers.Default) {
                    FaceFinder.scanVideo(file.absolutePath, me, fullBody, tps, cacheDir) { p ->
                        runOnUiThread { setStatus("$label ${(p * 100).toInt()}%") }
                    }
                }
                if (me && fullBody && !scan.usedFullBody) {
                    toast("The full-body finder is still downloading, so the fast finder was used this time")
                    prepareFullBodyFinder()
                }
                people = scan.people
                dispW = scan.displayW
                dispH = scan.displayH
                val tracked = Tracker.assign(scan.timeline.samples)

                val meTracks: Set<Int>? = if (me) {
                    val list = Tracker.people(tracked)
                    if (list.isEmpty()) toast("Couldn't find a face to know which person is you")
                    val chosen = when {
                        list.isEmpty() -> null
                        list.size == 1 -> list[0].track
                        else -> askWhichIsYou(file, tracked, list)
                    }
                    if (chosen != null) Tracker.joinMe(tracked, chosen) else null
                } else null

                val ppl = people
                if (meTracks != null && ppl != null) {
                    setStatus("Drawing you 0%")
                    val out = MaskStore(File(cacheDir, "me_${System.nanoTime()}.bin"), ppl.w, ppl.h)
                    val made = withContext(Dispatchers.Default) {
                        BodyMaker.build(ppl, tracked, meTracks, rate, out) { p ->
                            runOnUiThread { setStatus("Drawing you ${(p * 100).toInt()}%") }
                        }
                    }
                    if (made > 0) body = out else { out.delete(); toast("Couldn't find your body in that video") }
                }
                people?.delete()
                people = null

                val mine: Set<Int> = meTracks ?: emptySet()
                fun only(keep: (FaceBox) -> Boolean) =
                    FaceTimeline(tracked.map { s -> FaceSample(s.timeUs, s.faces.filter(keep)) }, dispW, dispH).takeIf { it.hasFaces }
                // Your circle rides on your drawing. With FACES on, everyone's face is covered (yours too).
                if (meTracks != null && (circleOnMe || faces)) myFaces = only { it.track in mine }
                if (faces) otherFaces = only { it.track !in mine }
                if (faces && !me && otherFaces == null) toast("No faces found in that video")
            }
            if (look.isClean && otherFaces == null && myFaces == null && body == null) {
                saveUntouched(file)
                return
            }
            val out = File(cacheDir, "out_${MediaSaver.stamp()}.mp4")
            val what = when {
                body != null -> "Drawing you in ${style.label.lowercase()}"
                otherFaces != null || myFaces != null -> "Hiding faces"
                else -> "Applying ${look.name.lowercase()}"
            }
            setStatus("$what 0%")
            val bitrate = videoBitrate(file, fps)
            val plan = VideoPlan(look, otherFaces, myFaces, body, rate, style, outline, rotation, dispW, dispH)
            val error = suspendCancellableCoroutine<Throwable?> { cont ->
                VideoProcessor.process(
                    this, file, out, plan, bitrate,
                    onProgress = { setStatus("$what $it%") },
                    onDone = { if (cont.isActive) cont.resume(it) },
                )
            }
            if (error != null || !out.exists() || out.length() == 0L) throw error ?: IllegalStateException("empty output")
            val uri = withContext(Dispatchers.IO) {
                if (keepOriginals) MediaSaver.saveVideo(this@MainActivity, file, original = true)
                MediaSaver.saveVideo(this@MainActivity, out)
            }
            setLast(uri, true, videoThumb(out))
            out.delete()
            file.delete()
        } catch (e: Throwable) {
            // Never lose the clip: save the untouched recording instead.
            saveUntouched(file)
            toast("Saved the video without the look (${e.javaClass.simpleName}: ${e.message?.take(60)})")
        } finally {
            people?.delete()
            body?.delete()
        }
    }

    private suspend fun saveUntouched(file: File) {
        val uri = withContext(Dispatchers.IO) { MediaSaver.saveVideo(this@MainActivity, file) }
        setLast(uri, true, videoThumb(file))
        file.delete()
    }

    /** Shows a frame with everyone's face numbered and waits for a tap on yours. */
    private suspend fun askWhichIsYou(file: File, tracked: List<FaceSample>, people: List<Tracker.Person>): Int? {
        val wanted = people.map { it.track }.toSet()
        // The moment where the most of these people are on screen at once.
        val best = tracked.maxByOrNull { s -> s.faces.count { it.track in wanted } * 10 + s.faces.sumOf { it.r.toDouble() } }
            ?: return people[0].track
        val shown = best.faces.filter { it.track in wanted }
        if (shown.size <= 1) return people[0].track
        val frame = withContext(Dispatchers.IO) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(file.absolutePath)
                mmr.getScaledFrameAtTime(best.timeUs, MediaMetadataRetriever.OPTION_CLOSEST, 1280, 1280)
            } catch (e: Exception) { null } finally { mmr.release() }
        } ?: return people[0].track
        setStatus(null)
        return suspendCancellableCoroutine { cont ->
            val overlay = FrameLayout(this).apply { setBackgroundColor(Color.argb(240, 0, 0, 0)); isClickable = true }
            val title = label("TAP YOUR FACE", 14f).apply { setTextColor(CORAL) }
            val hint = label("so only you get drawn in 2D", 11f, bold = false)
            val skip = label("I'M NOT IN THIS VIDEO", 11f)
            val pick = PickView(this, frame, shown) { track ->
                root.removeView(overlay)
                if (cont.isActive) cont.resume(track)
            }
            skip.setOnClickListener {
                root.removeView(overlay)
                if (cont.isActive) cont.resume(null)
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(16f), insetTop + dp(16f), dp(16f), insetBottom + dp(16f))
            }
            col.addView(title)
            col.addView(hint)
            col.addView(pick, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(10f); bottomMargin = dp(10f) })
            col.addView(skip)
            overlay.addView(col, FrameLayout.LayoutParams(-1, -1))
            root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        }
    }

    private fun videoBitrate(file: File, fps: Int): Int {
        val mmr = MediaMetadataRetriever()
        val factor = when (Settings[Settings.BITRATE]) { 1 -> 0.32; 2 -> 0.12; else -> 0.2 }
        val cap = if (Settings[Settings.BITRATE] == 1) 200_000_000L else 120_000_000L
        return try {
            mmr.setDataSource(file.absolutePath)
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1920
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1080
            // Edited videos get a little extra so the drawing's fine lines and grain stay sharp.
            (w.toLong() * h * fps * factor * 1.15).toLong().coerceIn(16_000_000L, cap).toInt()
        } catch (e: Exception) { 50_000_000 } finally { mmr.release() }
    }

    private suspend fun videoThumb(file: File): Bitmap? = withContext(Dispatchers.IO) {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(file.absolutePath)
            mmr.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 200, 200)
        } catch (e: Exception) { null } finally { mmr.release() }
    }

    private fun setLast(uri: Uri, video: Boolean, small: Bitmap?) {
        lastUri = uri
        lastIsVideo = video
        if (small != null) thumb.setImageBitmap(small)
    }

    private fun openLast() {
        val uri = lastUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, if (lastIsVideo) "video/*" else "image/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { startActivity(intent) } catch (e: Exception) { toast("No gallery app found") }
    }

    // =====================================================================
    // Settings sheet
    // =====================================================================

    private fun openSettings() {
        if (settingsOverlay != null) return
        val sheet = SettingsSheet(this, ::allowedOptions, ::onSettingChanged) { closeSettings() }
        val v = sheet.build(insetTop, insetBottom)
        settingsOverlay = v
        root.addView(v, FrameLayout.LayoutParams(-1, -1))
    }

    private fun closeSettings() {
        settingsOverlay?.let { root.removeView(it) }
        settingsOverlay = null
        refreshAll()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (settingsOverlay != null) { closeSettings(); return }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun onSettingChanged(s: Setting) {
        when (s) {
            Settings.PROCESS, Settings.FORMAT, Settings.SIZE, Settings.JPEG, Settings.DETAIL -> {
                if (!videoMode) { resetManual(); bindCamera() }
                if (s == Settings.PROCESS && Settings[s] != 0) toast("${Settings.text(s)}: Samsung's processing. Pro controls are off while it's on.")
                if (s == Settings.FORMAT && Settings[s] == 2) toast("Each photo also saves a .dng RAW file in DCIM/Ember")
            }
            Settings.HDR_VIDEO, Settings.BITRATE, Settings.STAB -> {
                if (videoMode && recording == null) bindCamera() else if (recording != null) rebindAfterRecording = true
                if (s == Settings.HDR_VIDEO && Settings[s] == 1) toast("HDR stays HDR with the NATURAL look. Other looks, faces and 2D ME save a normal video.")
            }
            Settings.FINDER -> prepareFullBodyFinder()
            Settings.GRID, Settings.LEVEL, Settings.HISTOGRAM, Settings.PEAKING, Settings.ZEBRAS -> {
                refreshAll(); startHelpers()
            }
            else -> {}
        }
    }

    // =====================================================================
    // Screen helpers: level, histogram, focus peaking, zebras
    // =====================================================================

    private var sensorManager: SensorManager? = null
    private var helperRunning = false
    private var assistBusy = false
    private var assistIn: Bitmap? = null
    private val assistOut = arrayOfNulls<Bitmap>(2)
    private var assistFlip = 0
    private var assistPhase = 0

    private val gravityListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val gx = e.values[0]
            val gy = e.values[1]
            val gz = e.values[2]
            val flat = abs(gz) > 8.6f
            assistView.roll = if (flat) Float.NaN else Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
            assistView.invalidate()
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val assistTick = object : Runnable {
        override fun run() {
            if (!helperRunning) return
            runAssist()
            previewBox.postDelayed(this, 150)
        }
    }

    private fun startHelpers() {
        stopHelpers()
        if (Settings.on(Settings.LEVEL)) {
            val sm = getSystemService(SENSOR_SERVICE) as SensorManager
            sensorManager = sm
            val g = sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (g != null) sm.registerListener(gravityListener, g, SensorManager.SENSOR_DELAY_UI)
        }
        val any = Settings.on(Settings.HISTOGRAM) || Settings.on(Settings.PEAKING) || Settings.on(Settings.ZEBRAS)
        if (any) {
            helperRunning = true
            previewBox.post(assistTick)
        } else {
            assistView.overlay = null
            assistView.histogram = null
        }
        assistView.levelOn = Settings.on(Settings.LEVEL)
        assistView.invalidate()
    }

    private fun stopHelpers() {
        helperRunning = false
        if (::previewBox.isInitialized) previewBox.removeCallbacks(assistTick)
        sensorManager?.unregisterListener(gravityListener)
        sensorManager = null
        if (::assistView.isInitialized) assistView.roll = Float.NaN
    }

    /** Takes a small copy of the preview and works out the helpers on another thread. */
    private fun runAssist() {
        if (assistBusy || settingsOverlay != null) return
        val tv = findTexture(previewView) ?: return
        if (tv.width == 0 || tv.height == 0 || !tv.isAvailable) return
        val peaking = Settings.on(Settings.PEAKING)
        val zebras = Settings.on(Settings.ZEBRAS)
        val histo = Settings.on(Settings.HISTOGRAM)
        val long = if (peaking || zebras) 360f else 160f
        val scale = long / max(tv.width, tv.height)
        val w = max(8, (tv.width * scale).roundToInt())
        val h = max(8, (tv.height * scale).roundToInt())
        val input = assistIn?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        assistIn = input
        try { tv.getBitmap(input) } catch (e: Exception) { return }
        assistBusy = true
        val slot = assistFlip
        val reuse = assistOut[slot]
        val phase = assistPhase++
        lifecycleScope.launch(Dispatchers.Default) {
            val r = try { Assist.analyze(input, peaking, zebras, histo, phase, reuse) } catch (e: Exception) { null }
            withContext(Dispatchers.Main) {
                assistBusy = false
                if (r == null || !helperRunning) return@withContext
                assistOut[slot] = r.overlay
                assistFlip = 1 - slot
                assistView.texture = tv
                assistView.overlay = r.overlay
                assistView.histogram = r.histogram
                assistView.invalidate()
            }
        }
    }
}
