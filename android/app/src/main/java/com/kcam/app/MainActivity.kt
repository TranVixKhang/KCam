package com.kcam.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * KCam v1.2 — Zero-bloat Activity for instant cold start.
 * - Default filter: Original (Leica Authentic, Leica Vibrant, Tokyo Airy via tap or swipe)
 * - Photo mode: 12.5MP ZSL + SR 50MP 4-frame Rust burst + 0.6x UW + 1x..30x zoom
 * - Video mode: 720p/1080p/4K + 30/60fps separate toggles, OpenGL EGL live filter baking,
 *   H.264/AAC, OIS+EIS, Torch, live zoom, Pause/Resume, filter lock while recording.
 */
class MainActivity : Activity() {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: CameraRenderer
    private lateinit var cameraController: CameraController
    private lateinit var photoSaver: PhotoSaver
    private lateinit var videoRecorder: VideoRecorder

    // Top bar controls (Photo vs Video)
    private lateinit var btnSrMode: TextView
    private lateinit var btnFlash: TextView
    private lateinit var btnVideoRes: TextView
    private lateinit var btnVideoFps: TextView
    private lateinit var btnTorch: TextView
    private lateinit var btnEv: TextView

    // HUD & Viewfinder overlays
    private lateinit var hudLens: TextView
    private lateinit var hudZoom: TextView
    private lateinit var recTimerBadge: TextView
    private lateinit var filterToast: TextView
    private lateinit var focusReticle: View
    private lateinit var shutterFlash: View

    // Controls
    private lateinit var zoomSlider: SeekBar
    private lateinit var modePhotoTab: TextView
    private lateinit var modeVideoTab: TextView
    private lateinit var modeSwitchRow: LinearLayout
    private lateinit var thumbFrame: FrameLayout
    private lateinit var thumbImage: ImageView
    private lateinit var thumbPlaceholder: TextView
    private lateinit var btnPauseResume: TextView
    private lateinit var shutterOuter: FrameLayout
    private lateinit var shutterInner: FrameLayout
    private lateinit var shutterCenterDot: View
    private lateinit var btnFlip: TextView

    private val zoomButtons = mutableMapOf<Float, TextView>()
    private val filterChips = mutableMapOf<FilterPreset, TextView>()

    // Default filter: ORIGINAL (user preference)
    private var currentFilter = FilterPreset.ORIGINAL
    private var lastSavedUri: Uri? = null
    private var lastSavedMime: String = "image/jpeg"
    private var suppressSliderCallback = false

    private val evSteps = floatArrayOf(-1.0f, -0.5f, 0.0f, 0.5f, 1.0f)
    private var evIndex = 2

    private var activeToast: Toast? = null
    private var lastToastMsg: String = ""
    private var lastToastAtMs: Long = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideToastRunnable = Runnable {
        filterToast.animate().alpha(0f).setDuration(240).start()
    }
    private val hideFocusRunnable = Runnable {
        focusReticle.visibility = View.GONE
    }
    private val timerTickRunnable = object : Runnable {
        override fun run() {
            if (!videoRecorder.isRecording) return
            val sec = videoRecorder.currentDurationMs() / 1000L
            val mm = sec / 60L
            val ss = sec % 60L
            val prefix = if (videoRecorder.isPaused) "❚❚ " else "● "
            recTimerBadge.text = String.format(Locale.US, "%s%02d:%02d", prefix, mm, ss)
            mainHandler.postDelayed(this, 250L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        photoSaver = PhotoSaver(applicationContext)
        videoRecorder = VideoRecorder(applicationContext)
        photoSaver.warmupRust()

        cameraController = CameraController(
            context = applicationContext,
            onStreamConfigured = { previewSize, orientation ->
                renderer.setStreamGeometry(previewSize.width, previewSize.height, orientation)
            },
            onHudUpdated = { hud -> updateHud(hud) },
            onUserMessage = { msg ->
                mainHandler.post { showSingleToast(msg) }
            }
        )

        setContentView(buildRootLayout())
        enableImmersiveBlack()

        if (intent?.action == "android.media.action.VIDEO_CAMERA") {
            switchMode(CameraMode.VIDEO)
        }

        if (hasCameraPermission()) {
            cameraController.startThread()
        } else {
            requestPermissions(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                REQ_PERMISSIONS
            )
        }
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
        cameraController.onActivityResume(hasCameraPermission())
    }

    override fun onPause() {
        if (videoRecorder.isRecording) {
            stopVideoRecording(silent = true)
        }
        cameraController.onActivityPause()
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(timerTickRunnable)
        cameraController.stopThread()
        renderer.release()
        photoSaver.shutdown()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            if (hasCameraPermission()) {
                cameraController.onActivityResume(true)
            } else {
                Toast.makeText(this, "KCam cần quyền Camera để hoạt động", Toast.LENGTH_LONG).show()
            }
        } else if (requestCode == REQ_AUDIO_FOR_VIDEO) {
            startVideoRecordingInternal(recordAudio = hasAudioPermission())
        }
    }

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun enableImmersiveBlack() {
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.BLACK
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.BLACK
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { ctrl ->
                ctrl.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS)
                ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1. Clean Top Bar (no WM, no DIAG)
        // Photo mode: [SR 50] [⚡ OFF] [EV 0]
        // Video mode: [1080p] [60 FPS] [🔦 OFF] [EV 0]
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        btnSrMode = makePillButton("SR 50", active = false) {
            val active = cameraController.toggleSrMode()
            stylePill(btnSrMode, active, activeBorder = 0xFFF59E0B.toInt(), activeBg = 0x33F59E0B)
            showCenterToast(if (active) "SR 50MP · 4 FRAMES" else "FAST 12.5MP")
        }
        btnFlash = makePillButton("⚡ OFF", active = false) {
            val mode = cameraController.cycleFlash()
            btnFlash.text = mode.label
            stylePill(btnFlash, mode != FlashMode.OFF, activeBorder = 0xFFF59E0B.toInt(), activeBg = 0x33F59E0B)
        }
        btnVideoRes = makePillButton("1080p", active = true, activeBorder = 0xFFEF4444.toInt(), activeBg = 0x29EF4444) {
            if (videoRecorder.isRecording) return@makePillButton
            val res = cameraController.cycleVideoResolution()
            showCenterToast("VIDEO ${res.label}")
        }.apply { visibility = View.GONE }

        btnVideoFps = makePillButton("60 FPS", active = true, activeBorder = 0xFFF59E0B.toInt(), activeBg = 0x29F59E0B) {
            if (videoRecorder.isRecording) return@makePillButton
            val before = cameraController.getActiveVideoFps()
            val after = cameraController.toggleVideoFps()
            if (after != before) {
                showCenterToast("$after FPS")
            }
        }.apply {
            visibility = View.GONE
            setOnLongClickListener {
                showFpsDiagnosticsDialog()
                true
            }
        }

        btnTorch = makePillButton("🔦 OFF", active = false) {
            val on = cameraController.toggleTorch()
            btnTorch.text = if (on) "🔦 ON" else "🔦 OFF"
            stylePill(btnTorch, on, activeBorder = 0xFFF59E0B.toInt(), activeBg = 0x33F59E0B)
        }.apply { visibility = View.GONE }

        btnEv = makePillButton("EV 0", active = false) {
            evIndex = (evIndex + 1) % evSteps.size
            val ev = evSteps[evIndex]
            cameraController.setEvBias(ev)
            renderer.evBias = ev
            glView.requestRender()
            btnEv.text = if (ev > 0) "EV +$ev" else if (ev == 0f) "EV 0" else "EV $ev"
            stylePill(btnEv, ev != 0f, activeBorder = 0xFFF59E0B.toInt(), activeBg = 0x33F59E0B)
        }

        listOf(btnSrMode, btnFlash, btnVideoRes, btnVideoFps, btnTorch, btnEv).forEach { btn ->
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
            topBar.addView(btn, lp)
        }
        root.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 2. Viewfinder Container
        val vfContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            setEGLConfigChooser(CameraRenderer.RecordableConfigChooser())
        }
        renderer = CameraRenderer(glView) { st ->
            cameraController.setSurfaceTexture(st)
        }
        renderer.filterId = currentFilter.id
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        attachViewfinderGestures(glView)

        vfContainer.addView(
            glView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        vfContainer.addView(
            GridOverlayView(this),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // Top HUD row: Lens/Mode badge (left) | Rec Timer (center) | Zoom (right)
        val hudRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        hudLens = makeHudChip("23mm · 12.5MP", 0xFFE5E5E5.toInt())
        recTimerBadge = TextView(this).apply {
            text = "● 00:00"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(0xCCDC2626.toInt())
                cornerRadius = dp(12).toFloat()
            }
            visibility = View.INVISIBLE
        }
        hudZoom = makeHudChip("1.0×", 0xFFFCD34D.toInt())
        hudRow.addView(hudLens)
        hudRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        hudRow.addView(recTimerBadge)
        hudRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        hudRow.addView(hudZoom)
        vfContainer.addView(
            hudRow,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )

        // Centered toast
        filterToast = TextView(this).apply {
            text = currentFilter.shortName
            textSize = 13f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.14f
            setTextColor(Color.WHITE)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            background = GradientDrawable().apply {
                setColor(0xB8000000.toInt())
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0x33FFFFFF)
            }
            alpha = 0f
        }
        vfContainer.addView(
            filterToast,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        // Focus reticle
        focusReticle = View(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(2), 0xFFFBBF24.toInt())
                cornerRadius = dp(4).toFloat()
            }
        }
        vfContainer.addView(focusReticle, FrameLayout.LayoutParams(dp(64), dp(64)))

        // Shutter white flash
        shutterFlash = View(this).apply {
            setBackgroundColor(Color.WHITE)
            alpha = 0f
            isClickable = false
        }
        vfContainer.addView(
            shutterFlash,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        root.addView(vfContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 3. Zoom Bar (works smoothly in Photo AND during Video recording!)
        val zoomBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(12), dp(8), dp(12), dp(2))
        }

        val zoomBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val zoomSteps = floatArrayOf(0.6f, 1f, 2f, 4f, 10f, 30f)
        for (z in zoomSteps) {
            val label = if (z < 1f) "0.6×" else "${z.toInt()}×"
            val btn = TextView(this).apply {
                text = label
                textSize = 12f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(6), dp(4), dp(6))
                setOnClickListener { applyUserZoom(z) }
            }
            zoomButtons[z] = btn
            zoomBtnRow.addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        zoomBlock.addView(zoomBtnRow)

        zoomSlider = SeekBar(this).apply {
            max = 100
            progress = zoomToProgress(1.0f)
            setPadding(dp(8), dp(4), dp(8), dp(2))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && !suppressSliderCallback) {
                        val z = progressToZoom(progress)
                        cameraController.setZoom(z)
                        syncZoomButtons(cameraController.getZoom())
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        zoomBlock.addView(zoomSlider)
        root.addView(zoomBlock)

        // 4. Filter Chips Strip (locked while recording video)
        val filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.BLACK)
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (preset in FilterPreset.entries) {
            val chip = TextView(this).apply {
                text = preset.displayName
                textSize = 12f
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setOnClickListener {
                    if (videoRecorder.isRecording) return@setOnClickListener
                    selectFilter(preset, showToast = true)
                }
            }
            filterChips[preset] = chip
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = dp(8)
            chipRow.addView(chip, lp)
        }
        filterScroll.addView(chipRow)
        root.addView(filterScroll)

        // 5. Mode Switcher Row: [ ẢNH ]  [ VIDEO ]
        modeSwitchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        modePhotoTab = TextView(this).apply {
            text = "ẢNH"
            textSize = 12f
            letterSpacing = 0.12f
            setPadding(dp(18), dp(5), dp(18), dp(5))
            setOnClickListener { switchMode(CameraMode.PHOTO) }
        }
        modeVideoTab = TextView(this).apply {
            text = "VIDEO"
            textSize = 12f
            letterSpacing = 0.12f
            setPadding(dp(18), dp(5), dp(18), dp(5))
            setOnClickListener { switchMode(CameraMode.VIDEO) }
        }
        modeSwitchRow.addView(modePhotoTab)
        modeSwitchRow.addView(modeVideoTab)
        root.addView(modeSwitchRow)

        // 6. Bottom Shutter / Record Deck
        val bottomDeck = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(28), dp(8), dp(28), dp(16))
        }

        // Left slot: Gallery Thumb (idle) OR Pause/Resume button (while recording)
        val leftSlot = FrameLayout(this)
        thumbFrame = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(0xFF18181B.toInt())
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), 0xFF3F3F46.toInt())
            }
            clipToOutline = true
            setOnClickListener { openLastMedia() }
        }
        thumbImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        thumbPlaceholder = TextView(this).apply {
            text = "IMG"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFF71717A.toInt())
            gravity = Gravity.CENTER
        }
        thumbFrame.addView(thumbImage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        thumbFrame.addView(thumbPlaceholder, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        btnPauseResume = TextView(this).apply {
            text = "❚❚"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF27272A.toInt())
                setStroke(dp(1), 0xFF52525B.toInt())
            }
            setOnClickListener { togglePauseResumeVideo() }
        }

        leftSlot.addView(thumbFrame, FrameLayout.LayoutParams(dp(50), dp(50)))
        leftSlot.addView(btnPauseResume, FrameLayout.LayoutParams(dp(50), dp(50)))
        bottomDeck.addView(leftSlot, LinearLayout.LayoutParams(dp(50), dp(50)))

        bottomDeck.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        // Center Shutter / Record Button
        shutterOuter = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(3), Color.WHITE)
            }
            setOnClickListener { onPrimaryShutterClicked() }
        }
        shutterInner = FrameLayout(this)
        shutterCenterDot = View(this)
        shutterInner.addView(shutterCenterDot, FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER))
        shutterOuter.addView(shutterInner, FrameLayout.LayoutParams(dp(58), dp(58), Gravity.CENTER))
        bottomDeck.addView(shutterOuter, LinearLayout.LayoutParams(dp(74), dp(74)))

        bottomDeck.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        // Right slot: Front / Back Camera Flip Button
        btnFlip = TextView(this).apply {
            text = "⇄"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            contentDescription = "Chuyển camera trước sau"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF18181B.toInt())
                setStroke(dp(1), 0xFF3F3F46.toInt())
            }
            setOnClickListener {
                if (videoRecorder.isRecording) return@setOnClickListener
                vibrateTick()
                animate().rotationBy(180f).setDuration(220).start()
                cameraController.toggleFrontBack()
                showCenterToast(if (cameraController.isFrontCamera()) "FRONT CAMERA" else "REAR CAMERA")
            }
        }
        bottomDeck.addView(btnFlip, LinearLayout.LayoutParams(dp(50), dp(50)))

        root.addView(bottomDeck)

        selectFilter(currentFilter, showToast = false)
        syncModeUi(CameraMode.PHOTO)
        syncZoomButtons(1.0f)
        return root
    }

    private fun attachViewfinderGestures(target: View) {
        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val nextZoom = cameraController.getZoom() * detector.scaleFactor
                applyUserZoom(nextZoom)
                return true
            }
        })

        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                // Lock filter swipe while recording video to prevent accidental changes
                if (videoRecorder.isRecording || e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) > abs(dy) && abs(dx) > dp(45)) {
                    val next = if (dx < 0) currentFilter.next() else currentFilter.prev()
                    selectFilter(next, showToast = true)
                    vibrateTick()
                    return true
                }
                return false
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                val w = target.width.coerceAtLeast(1)
                val h = target.height.coerceAtLeast(1)
                cameraController.triggerTapFocus(e.x / w, e.y / h)
                showFocusReticle(e.x, e.y)
                return true
            }
        })

        target.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (!scaleDetector.isInProgress) {
                gestureDetector.onTouchEvent(event)
            }
            true
        }
    }

    private fun switchMode(mode: CameraMode) {
        if (videoRecorder.isRecording || cameraController.getMode() == mode) return
        vibrateTick()
        cameraController.setMode(mode)
        syncModeUi(mode)
        showCenterToast(if (mode == CameraMode.VIDEO) "VIDEO MODE" else "PHOTO MODE")
    }

    private fun syncModeUi(mode: CameraMode) {
        val isVideo = (mode == CameraMode.VIDEO)
        val isFront = cameraController.isFrontCamera()

        btnSrMode.visibility = if (!isVideo && !isFront) View.VISIBLE else View.GONE
        btnFlash.visibility = if (!isVideo && !isFront) View.VISIBLE else View.GONE
        btnVideoRes.visibility = if (isVideo) View.VISIBLE else View.GONE
        btnVideoFps.visibility = if (isVideo) View.VISIBLE else View.GONE
        btnTorch.visibility = if (isVideo && !isFront) View.VISIBLE else View.GONE

        modePhotoTab.setTextColor(if (!isVideo) Color.WHITE else 0xFF71717A.toInt())
        modePhotoTab.typeface = if (!isVideo) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        modeVideoTab.setTextColor(if (isVideo) 0xFFEF4444.toInt() else 0xFF71717A.toInt())
        modeVideoTab.typeface = if (isVideo) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

        syncZoomVisibility()
        updateShutterAppearance(isVideo = isVideo, isRecording = videoRecorder.isRecording)
    }

    private fun updateShutterAppearance(isVideo: Boolean, isRecording: Boolean) {
        if (!isVideo) {
            shutterInner.layoutParams = FrameLayout.LayoutParams(dp(58), dp(58), Gravity.CENTER)
            shutterInner.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            shutterCenterDot.visibility = View.VISIBLE
            shutterCenterDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFDC2626.toInt())
            }
        } else if (!isRecording) {
            shutterInner.layoutParams = FrameLayout.LayoutParams(dp(54), dp(54), Gravity.CENTER)
            shutterInner.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFDC2626.toInt())
            }
            shutterCenterDot.visibility = View.GONE
        } else {
            shutterInner.layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
            shutterInner.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6).toFloat()
                setColor(0xFFDC2626.toInt())
            }
            shutterCenterDot.visibility = View.GONE
        }
    }

    private fun onPrimaryShutterClicked() {
        if (cameraController.getMode() == CameraMode.PHOTO) {
            triggerPhotoShutter()
        } else {
            if (videoRecorder.isRecording) {
                stopVideoRecording(silent = false)
            } else {
                startVideoRecording()
            }
        }
    }

    private fun triggerPhotoShutter() {
        vibrateTick()
        shutterFlash.alpha = 0.85f
        shutterFlash.animate().alpha(0f).setDuration(180).start()
        if (cameraController.isSrModeEnabled() && !cameraController.isFrontCamera()) {
            showCenterToast("SR · 4 FRAMES…")
        }

        cameraController.capturePhoto(currentFilter) { frameList, meta ->
            photoSaver.processAndSaveBurst(frameList, meta) { result ->
                if (result.error != null) {
                    showSingleToast("Lỗi lưu ảnh: ${result.error}")
                    return@processAndSaveBurst
                }
                lastSavedUri = result.uri
                lastSavedMime = "image/jpeg"
                if (result.thumbnail != null) {
                    thumbImage.setImageBitmap(result.thumbnail)
                    thumbImage.visibility = View.VISIBLE
                    thumbPlaceholder.visibility = View.GONE
                }
                val tag = if (result.isSrBurst) "SR ${result.frameCount}F" else "SAVED"
                showCenterToast("$tag · ${result.elapsedMs}ms")
            }
        }
    }

    private fun startVideoRecording() {
        if (!hasAudioPermission()) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO_FOR_VIDEO)
            return
        }
        startVideoRecordingInternal(recordAudio = true)
    }

    private fun startVideoRecordingInternal(recordAudio: Boolean) {
        vibrateTick()
        try {
            val res = cameraController.getVideoResolution()
            val fps = cameraController.getActiveVideoFps()
            val config = videoRecorder.start(res, fps, recordAudio)
            cameraController.isRecordingVideo = true
            renderer.attachVideoSurface(config)

            setRecordingUiState(recording = true, paused = false)
            mainHandler.removeCallbacks(timerTickRunnable)
            mainHandler.post(timerTickRunnable)
            if (!recordAudio) {
                showSingleToast("Đang quay không tiếng (chưa cấp quyền Micro)")
            }
        } catch (t: Throwable) {
            cameraController.isRecordingVideo = false
            setRecordingUiState(recording = false, paused = false)
            showSingleToast("Không bắt đầu quay được: ${t.message}")
        }
    }

    private fun togglePauseResumeVideo() {
        if (!videoRecorder.isRecording) return
        vibrateTick()
        if (videoRecorder.isPaused) {
            if (videoRecorder.resume()) {
                renderer.setVideoPaused(false)
                setRecordingUiState(recording = true, paused = false)
                showCenterToast("TIẾP TỤC QUAY")
            }
        } else {
            if (videoRecorder.pause()) {
                renderer.setVideoPaused(true)
                setRecordingUiState(recording = true, paused = true)
                showCenterToast("TẠM DỪNG")
            }
        }
    }

    private fun stopVideoRecording(silent: Boolean) {
        if (!videoRecorder.isRecording) return
        if (!silent) vibrateTick()
        mainHandler.removeCallbacks(timerTickRunnable)
        cameraController.isRecordingVideo = false

        renderer.detachVideoSurface {
            val result = videoRecorder.stop()
            mainHandler.post {
                setRecordingUiState(recording = false, paused = false)
                if (result.error != null) {
                    if (!silent) showSingleToast(result.error)
                    return@post
                }
                lastSavedUri = result.uri
                lastSavedMime = "video/mp4"
                if (result.thumbnail != null) {
                    thumbImage.setImageBitmap(result.thumbnail)
                    thumbImage.visibility = View.VISIBLE
                    thumbPlaceholder.visibility = View.GONE
                }
                if (!silent) {
                    val sec = (result.durationMs / 1000.0)
                    showCenterToast(String.format(Locale.US, "VIDEO SAVED · %.1fs", sec))
                }
            }
        }
    }

    private fun setRecordingUiState(recording: Boolean, paused: Boolean) {
        updateShutterAppearance(isVideo = true, isRecording = recording)

        recTimerBadge.visibility = if (recording) View.VISIBLE else View.INVISIBLE
        recTimerBadge.background = GradientDrawable().apply {
            setColor(if (paused) 0xCCF59E0B.toInt() else 0xCCDC2626.toInt())
            cornerRadius = dp(12).toFloat()
        }

        thumbFrame.visibility = if (recording) View.GONE else View.VISIBLE
        btnPauseResume.visibility = if (recording) View.VISIBLE else View.GONE
        btnPauseResume.text = if (paused) "▶" else "❚❚"

        modeSwitchRow.visibility = if (recording) View.INVISIBLE else View.VISIBLE
        btnFlip.alpha = if (recording) 0.3f else 1.0f
        btnVideoRes.alpha = if (recording) 0.45f else 1.0f
        btnVideoFps.alpha = if (recording) 0.45f else 1.0f

        filterChips.values.forEach { chip ->
            chip.alpha = if (recording) 0.45f else 1.0f
        }
        syncZoomVisibility()
    }

    private fun syncZoomVisibility() {
        val minZ = cameraController.getMinAllowedZoom()
        val maxZ = cameraController.getMaxAllowedZoom()
        zoomButtons.forEach { (z, btn) ->
            val supported = (z >= minZ - 0.01f) && (z <= maxZ + 0.01f)
            btn.visibility = if (supported) View.VISIBLE else View.GONE
        }
    }

    private fun selectFilter(preset: FilterPreset, showToast: Boolean) {
        currentFilter = preset
        renderer.filterId = preset.id
        glView.requestRender()

        filterChips.forEach { (p, view) ->
            val active = (p == preset)
            view.setTextColor(if (active) Color.WHITE else 0xFF9CA3AF.toInt())
            view.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            view.background = GradientDrawable().apply {
                setColor(if (active) 0x33DC2626 else 0xFF111113.toInt())
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), if (active) 0xFFDC2626.toInt() else 0xFF27272A.toInt())
            }
        }

        if (showToast) {
            showCenterToast(preset.shortName)
        }
    }

    private fun applyUserZoom(zoom: Float) {
        cameraController.setZoom(zoom)
        val actual = cameraController.getZoom()
        suppressSliderCallback = true
        zoomSlider.progress = zoomToProgress(actual)
        suppressSliderCallback = false
        syncZoomButtons(actual)
    }

    private fun syncZoomButtons(zoom: Float) {
        zoomButtons.forEach { (btnZoom, view) ->
            val active = abs(btnZoom - zoom) < (if (btnZoom >= 10f) 2.5f else 0.25f)
            view.setTextColor(if (active) 0xFFFCD34D.toInt() else 0xFF9CA3AF.toInt())
            view.background = if (active) {
                GradientDrawable().apply {
                    setColor(0xFF27272A.toInt())
                    cornerRadius = dp(16).toFloat()
                }
            } else {
                null
            }
        }
    }

    private fun updateHud(hud: CameraHudState) {
        renderer.extraZoom = hud.extraZoom
        glView.requestRender()

        val lensPrefix = if (hud.isFront) "FRONT" else "${hud.eqFocalMm}mm"
        hudLens.text = "$lensPrefix · ${hud.badgeLabel}"
        hudZoom.text = String.format(Locale.US, "%.1f×", hud.zoom)

        val isVideo = (hud.mode == CameraMode.VIDEO)
        btnSrMode.visibility = if (!isVideo && !hud.isFront) View.VISIBLE else View.GONE
        btnFlash.visibility = if (!isVideo && !hud.isFront) View.VISIBLE else View.GONE
        btnVideoRes.visibility = if (isVideo) View.VISIBLE else View.GONE
        btnVideoFps.visibility = if (isVideo) View.VISIBLE else View.GONE
        btnTorch.visibility = if (isVideo && !hud.isFront) View.VISIBLE else View.GONE

        btnVideoRes.text = hud.videoRes.label
        btnVideoFps.text = "${hud.videoFps} FPS"
        stylePill(
            btnVideoFps,
            hud.videoFps >= 60,
            activeBorder = 0xFFF59E0B.toInt(),
            activeBg = 0x29F59E0B
        )
        btnTorch.text = if (hud.torchOn) "🔦 ON" else "🔦 OFF"
        stylePill(btnTorch, hud.torchOn, activeBorder = 0xFFF59E0B.toInt(), activeBg = 0x33F59E0B)

        // Automatically hide any zoom preset outside the active mode/lens supported range
        zoomButtons.forEach { (z, btn) ->
            val supported = (z >= hud.minZoom - 0.01f) && (z <= hud.maxZoom + 0.01f)
            btn.visibility = if (supported) View.VISIBLE else View.GONE
        }

        stylePill(
            btnSrMode,
            hud.isSrActive,
            activeBorder = 0xFFF59E0B.toInt(),
            activeBg = 0x33F59E0B
        )

        suppressSliderCallback = true
        zoomSlider.progress = zoomToProgress(hud.zoom)
        suppressSliderCallback = false
        syncZoomButtons(hud.zoom)
    }

    private fun showSingleToast(msg: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (msg == lastToastMsg && (now - lastToastAtMs) < 2500L) {
            return
        }
        activeToast?.cancel()
        lastToastMsg = msg
        lastToastAtMs = now
        activeToast = Toast.makeText(this, msg, Toast.LENGTH_SHORT).also { it.show() }
    }

    private fun showCenterToast(msg: String) {
        filterToast.text = msg
        filterToast.animate().cancel()
        filterToast.alpha = 1f
        mainHandler.removeCallbacks(hideToastRunnable)
        mainHandler.postDelayed(hideToastRunnable, 900)
    }

    private fun showFocusReticle(x: Float, y: Float) {
        val half = dp(32)
        focusReticle.translationX = x - half
        focusReticle.translationY = y - half
        focusReticle.scaleX = 1.3f
        focusReticle.scaleY = 1.3f
        focusReticle.visibility = View.VISIBLE
        focusReticle.animate().scaleX(1f).scaleY(1f).setDuration(180).start()
        mainHandler.removeCallbacks(hideFocusRunnable)
        mainHandler.postDelayed(hideFocusRunnable, 1100)
    }

    private fun showFpsDiagnosticsDialog() {
        val report = cameraController.buildFpsDiagnostics(renderer.measuredFps)
        val tv = TextView(this).apply {
            text = report
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFE5E7EB.toInt())
            setPadding(dp(18), dp(14), dp(18), dp(14))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF111114.toInt())
            addView(tv)
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("KCam · FPS Diagnostics")
            .setView(scroll)
            .setPositiveButton("Đóng", null)
            .show()
    }

    private fun openLastMedia() {
        val uri = lastSavedUri
        if (uri == null) {
            showSingleToast("Chưa có ảnh/video nào trong phiên này")
            return
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, lastSavedMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (_: Throwable) {
            showSingleToast("File đã lưu tại DCIM/KCam")
        }
    }

    private fun vibrateTick() {
        try {
            @Suppress("DEPRECATION")
            val vib = getSystemService(VIBRATOR_SERVICE) as? Vibrator ?: return
            vib.vibrate(VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Throwable) {
        }
    }

    private fun makePillButton(
        text: String,
        active: Boolean,
        activeBorder: Int = 0xFFF59E0B.toInt(),
        activeBg: Int = 0x33F59E0B,
        onClick: () -> Unit
    ): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 11f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(4), dp(7), dp(4), dp(7))
            stylePill(this, active, activeBorder, activeBg)
            setOnClickListener { onClick() }
        }
    }

    private fun stylePill(view: TextView, active: Boolean, activeBorder: Int, activeBg: Int) {
        view.setTextColor(if (active) Color.WHITE else 0xFFD4D4D8.toInt())
        view.background = GradientDrawable().apply {
            setColor(if (active) activeBg else 0xFF111113.toInt())
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), if (active) activeBorder else 0xFF3F3F46.toInt())
        }
    }

    private fun makeHudChip(initial: String, textColor: Int): TextView {
        return TextView(this).apply {
            text = initial
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(textColor)
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = GradientDrawable().apply {
                setColor(0x8A000000.toInt())
                cornerRadius = dp(8).toFloat()
            }
        }
    }

    private fun zoomToProgress(z: Float): Int {
        val minZ = cameraController.getMinAllowedZoom()
        val maxZ = cameraController.getMaxAllowedZoom()
        if (maxZ <= minZ) return 0
        val clamped = z.coerceIn(minZ, maxZ)
        return ((ln(clamped / minZ) / ln(maxZ / minZ)) * 100.0).roundToInt().coerceIn(0, 100)
    }

    private fun progressToZoom(progress: Int): Float {
        val minZ = cameraController.getMinAllowedZoom()
        val maxZ = cameraController.getMaxAllowedZoom()
        if (maxZ <= minZ) return minZ
        return (minZ * (maxZ / minZ).toDouble().pow(progress / 100.0)).toFloat()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private class GridOverlayView(context: android.content.Context) : View(context) {
        private val paint = android.graphics.Paint().apply {
            color = 0x33FFFFFF
            strokeWidth = 1.5f
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawLine(w / 3f, 0f, w / 3f, h, paint)
            canvas.drawLine(2f * w / 3f, 0f, 2f * w / 3f, h, paint)
            canvas.drawLine(0f, h / 3f, w, h / 3f, paint)
            canvas.drawLine(0f, 2f * h / 3f, w, 2f * h / 3f, paint)
        }
    }

    companion object {
        private const val REQ_PERMISSIONS = 1001
        private const val REQ_AUDIO_FOR_VIDEO = 1002
    }
}
