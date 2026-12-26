package com.kcam.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

enum class CameraMode {
    PHOTO,
    VIDEO
}

enum class FlashMode(val label: String) {
    OFF("⚡ OFF"),
    AUTO("⚡ AUTO"),
    ON("⚡ ON");

    fun next(): FlashMode = entries[(ordinal + 1) % entries.size]
}

data class CameraHudState(
    val mode: CameraMode,
    val isFront: Boolean,
    val zoom: Float,
    val minZoom: Float,
    val maxZoom: Float,
    val extraZoom: Float,
    val eqFocalMm: Int,
    val badgeLabel: String,
    val isSrActive: Boolean,
    val hasUltraWide: Boolean,
    val videoRes: VideoResolution,
    val videoFps: Int,
    val supports60Fps: Boolean,
    val torchOn: Boolean
)

private enum class Fps60Path {
    NONE,
    REGULAR_AE_RANGE,
    REGULAR_MIN_DURATION,
    HIGH_SPEED_SESSION
}

class CameraController(
    private val context: Context,
    private val onStreamConfigured: (previewSize: Size, sensorOrientation: Int) -> Unit,
    private val onHudUpdated: (CameraHudState) -> Unit,
    private val onUserMessage: (String) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private val openGeneration = AtomicInteger(0)
    @Volatile private var activityActive = false

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var highSpeedSession: CameraConstrainedHighSpeedCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var imageReader: ImageReader? = null

    private var rearMainId: String? = null
    private var rearUltraWideId: String? = null
    private var frontId: String? = null

    private var activeCameraId: String? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var isFrontFacing = false
    private var usingDedicatedUltraWide = false

    private var currentMode = CameraMode.PHOTO
    private var videoResolution = VideoResolution.FHD_1080
    private var requestedVideoFps = 60
    private var activeVideoFps = 60
    private var detected60Path = Fps60Path.NONE
    private var activeHighSpeedRange: Range<Int>? = null
    private var activeHighSpeedSize: Size? = null
    private var usingHighSpeedSession = false
    private val failed60CameraIds = mutableSetOf<String>()
    private var last60FailureReason: String = "None"
    @Volatile private var videoFirstFrameArrived = false
    private var video60WatchdogRunnable: Runnable? = null

    private var torchEnabled = false
    @Volatile var isRecordingVideo = false

    private var requestedZoom = 1.0f
    private var minHalZoom = 1.0f
    private var maxHalZoom = 10.0f
    private var currentExtraZoom = 1.0f
    private var srModeEnabled = false
    private var activeCaptureSize = Size(4080, 3060)
    private var activePreviewSize = Size(1440, 1080)
    private var sensorOrientation = 90

    private var flashMode = FlashMode.OFF
    private var evBias = 0.0f

    @Volatile private var pendingCaptureCallback: ((List<ByteArray>, CaptureMeta) -> Unit)? = null
    @Volatile private var pendingCapturePreset: FilterPreset = FilterPreset.ORIGINAL
    @Volatile private var pendingTargetFrames: Int = 1
    @Volatile private var pendingIsSr: Boolean = false
    private val pendingFrames = mutableListOf<ByteArray>()
    @Volatile private var isCapturing = false

    private val burstTimeoutRunnable = Runnable {
        if (isCapturing && pendingFrames.isNotEmpty()) {
            finishBurstCapture()
        } else {
            isCapturing = false
            pendingCaptureCallback = null
        }
    }

    init {
        discoverCameras()
    }

    fun startThread() {
        if (cameraThread == null) {
            cameraThread = HandlerThread("KCam-Camera2", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply {
                start()
            }
            cameraHandler = Handler(cameraThread!!.looper)
        }
    }

    fun stopThread() {
        activityActive = false
        closeCamera()
        cameraThread?.quitSafely()
        try {
            cameraThread?.join(500)
        } catch (_: InterruptedException) {
        }
        cameraThread = null
        cameraHandler = null
    }

    fun onActivityResume(hasPermission: Boolean) {
        activityActive = true
        if (hasPermission && surfaceTexture != null) {
            openActiveCamera()
        }
    }

    fun onActivityPause() {
        activityActive = false
        closeCamera()
    }

    fun setSurfaceTexture(st: SurfaceTexture) {
        surfaceTexture = st
        if (activityActive) {
            openActiveCamera()
        }
    }

    fun getMode(): CameraMode = currentMode
    fun isFrontCamera(): Boolean = isFrontFacing
    fun isSrModeEnabled(): Boolean = srModeEnabled
    fun getZoom(): Float = requestedZoom
    fun getVideoResolution(): VideoResolution = videoResolution
    fun getActiveVideoFps(): Int = activeVideoFps
    fun hasUltraWide(): Boolean = rearUltraWideId != null || minHalZoom < 0.9f

    fun getMinAllowedZoom(): Float {
        if (isFrontFacing || currentMode == CameraMode.VIDEO || isRecordingVideo) return 1.0f
        return if (hasUltraWide()) 0.6f else 1.0f
    }

    fun getMaxAllowedZoom(): Float {
        return when {
            isFrontFacing -> maxHalZoom.coerceIn(1.0f, 4.0f)
            currentMode == CameraMode.VIDEO -> maxHalZoom.coerceIn(1.0f, 10.0f)
            usingDedicatedUltraWide -> 4.0f
            else -> 30.0f
        }
    }

    fun setMode(mode: CameraMode) {
        if (isRecordingVideo || currentMode == mode) return
        currentMode = mode
        if (mode == CameraMode.PHOTO) {
            torchEnabled = false
        } else {
            // Hidden 0.6x UW (ID 2) is Photo-only on HyperOS; return cleanly to main lens for Video
            usingDedicatedUltraWide = false
            requestedZoom = requestedZoom.coerceIn(1.0f, getMaxAllowedZoom())
        }
        openActiveCamera()
    }

    fun cycleVideoResolution(): VideoResolution {
        if (isRecordingVideo) return videoResolution
        val next = videoResolution.next()
        videoResolution = if (next == VideoResolution.UHD_4K && isFrontFacing) {
            VideoResolution.HD_720
        } else {
            next
        }
        if (requestedVideoFps > videoResolution.maxFps) {
            requestedVideoFps = videoResolution.maxFps
        }
        if (currentMode == CameraMode.VIDEO) {
            openActiveCamera()
        } else {
            emitHud()
        }
        return videoResolution
    }

    fun toggleVideoFps(): Int {
        if (isRecordingVideo) return activeVideoFps
        if (videoResolution.maxFps < 60) {
            requestedVideoFps = 30
            activeVideoFps = 30
            onUserMessage("${videoResolution.label} hỗ trợ tối đa 30 FPS")
            emitHud()
            return 30
        }
        if (detected60Path == Fps60Path.NONE) {
            requestedVideoFps = 30
            activeVideoFps = 30
            onUserMessage("HyperOS khóa ống kính này ở 30 FPS (nhấn giữ nút FPS để xem)")
            emitHud()
            return 30
        }

        val target = if (requestedVideoFps >= 60) 30 else 60
        requestedVideoFps = target
        activeVideoFps = target

        if (currentMode == CameraMode.VIDEO) {
            openActiveCamera()
        } else {
            emitHud()
        }
        return activeVideoFps
    }

    fun toggleTorch(): Boolean {
        if (isFrontFacing) {
            onUserMessage("Camera trước không có đèn flash")
            return false
        }
        torchEnabled = !torchEnabled
        applyRepeatingRequest()
        emitHud()
        return torchEnabled
    }

    fun toggleFrontBack() {
        if (isRecordingVideo) return
        if (frontId == null) {
            onUserMessage("Không tìm thấy camera trước")
            return
        }
        isFrontFacing = !isFrontFacing
        usingDedicatedUltraWide = false
        requestedZoom = 1.0f
        if (isFrontFacing) {
            srModeEnabled = false
            torchEnabled = false
            if (videoResolution == VideoResolution.UHD_4K) {
                videoResolution = VideoResolution.FHD_1080
            }
        }
        openActiveCamera()
    }

    fun toggleSrMode(): Boolean {
        if (isFrontFacing || currentMode != CameraMode.PHOTO) {
            onUserMessage("Chế độ SR 50MP chỉ dùng khi chụp cam sau")
            return false
        }
        srModeEnabled = !srModeEnabled
        emitHud()
        return srModeEnabled
    }

    fun cycleFlash(): FlashMode {
        flashMode = flashMode.next()
        applyRepeatingRequest()
        return flashMode
    }

    fun setEvBias(ev: Float) {
        evBias = ev
        applyRepeatingRequest()
    }

    fun setZoom(zoom: Float) {
        val minLimit = getMinAllowedZoom()
        val maxLimit = getMaxAllowedZoom()
        val clamped = zoom.coerceIn(minLimit, maxLimit)
        requestedZoom = clamped

        // Dedicated 0.6x ultra-wide switching is Photo-only (HyperOS freezes video on hidden ID 2)
        if (currentMode == CameraMode.PHOTO && !isFrontFacing && !isRecordingVideo && rearUltraWideId != null) {
            val needDedicatedUw = clamped < 0.95f && minHalZoom >= 0.95f
            if (needDedicatedUw != usingDedicatedUltraWide) {
                usingDedicatedUltraWide = needDedicatedUw
                openActiveCamera()
                return
            }
        }

        applyRepeatingRequest()
        emitHud()
    }

    fun triggerTapFocus(normX: Float, normY: Float) {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        val chars = activeCharacteristics ?: return
        val handler = cameraHandler ?: return

        val sensorRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val sx = (normY.coerceIn(0.05f, 0.95f) * sensorRect.width()).toInt()
        val sy = ((1f - normX.coerceIn(0.05f, 0.95f)) * sensorRect.height()).toInt()
        val half = (sensorRect.width().coerceAtMost(sensorRect.height()) * 0.08f).toInt().coerceAtLeast(80)
        val region = Rect(
            (sx - half).coerceAtLeast(0),
            (sy - half).coerceAtLeast(0),
            (sx + half).coerceAtMost(sensorRect.width()),
            (sy + half).coerceAtMost(sensorRect.height())
        )
        val metering = arrayOf(MeteringRectangle(region, MeteringRectangle.METERING_WEIGHT_MAX - 1))

        handler.post {
            try {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, metering)
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, metering)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                val hs = highSpeedSession
                if (usingHighSpeedSession && hs != null) {
                    hs.captureBurst(hs.createHighSpeedRequestList(builder.build()), null, handler)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                    hs.setRepeatingBurst(hs.createHighSpeedRequestList(builder.build()), null, handler)
                } else {
                    session.capture(builder.build(), null, handler)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                    session.setRepeatingRequest(builder.build(), null, handler)
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun capturePhoto(
        preset: FilterPreset,
        onCaptured: (List<ByteArray>, CaptureMeta) -> Unit
    ) {
        if (currentMode != CameraMode.PHOTO) return
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val reader = imageReader ?: return
        val handler = cameraHandler ?: return
        if (isCapturing) return

        val wantSr = srModeEnabled && !isFrontFacing
        val frameCount = if (wantSr) 4 else 1

        isCapturing = true
        pendingCapturePreset = preset
        pendingIsSr = wantSr
        pendingTargetFrames = frameCount
        pendingCaptureCallback = onCaptured
        synchronized(pendingFrames) { pendingFrames.clear() }

        handler.post {
            try {
                val requests = ArrayList<CaptureRequest>(frameCount)
                for (i in 0 until frameCount) {
                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                    req.addTarget(reader.surface)
                    configureCommonRequestParams(req, isStill = true)
                    req.set(CaptureRequest.JPEG_ORIENTATION, 0)
                    req.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                    requests.add(req.build())
                }

                handler.removeCallbacks(burstTimeoutRunnable)
                handler.postDelayed(burstTimeoutRunnable, if (wantSr) 2800L else 1800L)

                if (frameCount == 1) {
                    session.capture(requests[0], stillCaptureCallback, handler)
                } else {
                    session.captureBurst(requests, stillCaptureCallback, handler)
                }
            } catch (_: Throwable) {
                handler.removeCallbacks(burstTimeoutRunnable)
                isCapturing = false
                pendingCaptureCallback = null
            }
        }
    }

    private val stillCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure
        ) {
            if (pendingIsSr && pendingFrames.isNotEmpty()) return
            cameraHandler?.removeCallbacks(burstTimeoutRunnable)
            isCapturing = false
            pendingCaptureCallback = null
        }
    }

    private fun finishBurstCapture() {
        cameraHandler?.removeCallbacks(burstTimeoutRunnable)
        val framesCopy: List<ByteArray>
        synchronized(pendingFrames) {
            framesCopy = ArrayList(pendingFrames)
            pendingFrames.clear()
        }
        val cb = pendingCaptureCallback
        pendingCaptureCallback = null
        isCapturing = false

        if (cb != null && framesCopy.isNotEmpty()) {
            val meta = CaptureMeta(
                filter = pendingCapturePreset,
                evBias = evBias,
                extraZoom = currentExtraZoom,
                rotationDegrees = sensorOrientation,
                mirrorHorizontal = isFrontFacing,
                isSrBurst = pendingIsSr,
                frameCount = framesCopy.size
            )
            cb(framesCopy, meta)
        }
    }

    fun openActiveCamera() {
        startThread()
        val handler = cameraHandler ?: return
        val gen = openGeneration.incrementAndGet()
        handler.post {
            if (gen != openGeneration.get() || !activityActive) return@post
            closeCameraInternal()
            val targetId = resolveTargetCameraId() ?: return@post
            openCameraInternal(targetId, gen)
        }
    }

    fun closeCamera() {
        openGeneration.incrementAndGet()
        val handler = cameraHandler
        if (handler != null) {
            handler.post { closeCameraInternal() }
        } else {
            closeCameraInternal()
        }
    }

    private fun closeCameraInternal() {
        cameraHandler?.removeCallbacks(burstTimeoutRunnable)
        video60WatchdogRunnable?.let { cameraHandler?.removeCallbacks(it) }
        video60WatchdogRunnable = null
        videoFirstFrameArrived = false
        isCapturing = false
        pendingCaptureCallback = null
        synchronized(pendingFrames) { pendingFrames.clear() }
        usingHighSpeedSession = false
        highSpeedSession = null
        try { captureSession?.close() } catch (_: Throwable) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Throwable) {}
        cameraDevice = null
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null
        try { previewSurface?.release() } catch (_: Throwable) {}
        previewSurface = null
    }

    private fun discoverCameras() {
        try {
            val publicIds = cameraManager.cameraIdList.toList()
            val probedHidden = mutableListOf<String>()

            for (candidate in HIDDEN_ID_CANDIDATES) {
                if (candidate in publicIds) continue
                try {
                    val chars = cameraManager.getCameraCharacteristics(candidate)
                    if (chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) != null) {
                        probedHidden.add(candidate)
                    }
                } catch (_: Throwable) {
                }
            }

            var bestBackId: String? = null
            var bestBackPixels = -1L
            var uwCandidateId: String? = null
            var smallestBackFocal = Float.MAX_VALUE

            for (id in publicIds + probedHidden) {
                val c = try { cameraManager.getCameraCharacteristics(id) } catch (_: Throwable) { continue }
                val facing = c.get(CameraCharacteristics.LENS_FACING) ?: continue
                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
                val maxJpeg = map.getOutputSizes(ImageFormat.JPEG)
                    ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
                val pixels = maxJpeg?.let { it.width.toLong() * it.height.toLong() } ?: 0L
                val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.5f

                if (facing == CameraCharacteristics.LENS_FACING_FRONT && frontId == null) {
                    frontId = id
                } else if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    if (pixels > bestBackPixels) {
                        bestBackPixels = pixels
                        bestBackId = id
                    }
                    if (focal < smallestBackFocal && pixels >= 4_000_000L) {
                        smallestBackFocal = focal
                        uwCandidateId = id
                    }
                }
            }

            rearMainId = bestBackId ?: publicIds.firstOrNull()
            rearUltraWideId = if (uwCandidateId != null && uwCandidateId != rearMainId) uwCandidateId else null
        } catch (_: Throwable) {
        }
    }

    private fun resolveTargetCameraId(): String? {
        return when {
            isFrontFacing -> frontId ?: rearMainId
            usingDedicatedUltraWide && rearUltraWideId != null -> rearUltraWideId
            else -> rearMainId
        }
    }

    private fun detect60FpsCapability(
        cameraId: String,
        chars: CameraCharacteristics,
        streamSize: Size
    ): Fps60Path {
        activeHighSpeedRange = null
        activeHighSpeedSize = null

        if (cameraId in failed60CameraIds) {
            return Fps60Path.NONE
        }

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return Fps60Path.NONE

        // Path 1: Standard AE target FPS ranges explicitly advertise 60fps
        val aeRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
        if (aeRanges.any { it.upper == 60 }) {
            return Fps60Path.REGULAR_AE_RANGE
        }

        // Path 2: Constrained High-Speed Video session explicitly supports 60fps (NEVER match 120/240 slow-mo!)
        try {
            val hsSizes = map.highSpeedVideoSizes ?: emptyArray()
            val chosenHsSize = hsSizes.firstOrNull {
                it.width == videoResolution.longEdge && it.height == videoResolution.shortEdge
            } ?: hsSizes.firstOrNull {
                it.width == 1920 && it.height == 1080
            } ?: hsSizes.firstOrNull {
                it.width == 1280 && it.height == 720
            }
            if (chosenHsSize != null) {
                val hsRanges = map.getHighSpeedVideoFpsRangesFor(chosenHsSize) ?: emptyArray()
                val range60 = hsRanges.firstOrNull { it.lower == 60 && it.upper == 60 }
                    ?: hsRanges.firstOrNull { it.lower == 30 && it.upper == 60 }
                if (range60 != null) {
                    activeHighSpeedSize = chosenHsSize
                    activeHighSpeedRange = range60
                    return Fps60Path.HIGH_SPEED_SESSION
                }
            }
        } catch (_: Throwable) {
        }

        // Path 3: Sensor minFrameDuration for SurfaceTexture stream is <= 17.5ms (guarded by 800ms frame watchdog)
        try {
            val minDurNs = map.getOutputMinFrameDuration(SurfaceTexture::class.java, streamSize)
            if (minDurNs in 1L..17_500_000L) {
                return Fps60Path.REGULAR_MIN_DURATION
            }
        } catch (_: Throwable) {
        }

        return Fps60Path.NONE
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal(cameraId: String, gen: Int) {
        val st = surfaceTexture ?: return
        val handler = cameraHandler ?: return
        if (gen != openGeneration.get() || !activityActive) return

        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            activeCameraId = cameraId
            activeCharacteristics = chars
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                minHalZoom = range?.lower ?: 1.0f
                maxHalZoom = range?.upper ?: (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 10.0f)
            } else {
                minHalZoom = 1.0f
                maxHalZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 10.0f
            }

            val stdMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
            val previewSizes = stdMap.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
            var streamSize = chooseOptimalStreamSize(previewSizes)

            detected60Path = detect60FpsCapability(cameraId, chars, streamSize)
            val want60 = currentMode == CameraMode.VIDEO &&
                requestedVideoFps >= 60 &&
                videoResolution.maxFps >= 60 &&
                detected60Path != Fps60Path.NONE

            activeVideoFps = if (want60) 60 else 30
            usingHighSpeedSession = want60 && detected60Path == Fps60Path.HIGH_SPEED_SESSION && activeHighSpeedSize != null
            if (usingHighSpeedSession && activeHighSpeedSize != null) {
                streamSize = activeHighSpeedSize!!
            }

            activePreviewSize = streamSize

            val chosenJpeg = stdMap.getOutputSizes(ImageFormat.JPEG)
                ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
                ?: Size(4080, 3060)
            activeCaptureSize = chosenJpeg

            st.setDefaultBufferSize(activePreviewSize.width, activePreviewSize.height)
            previewSurface = Surface(st)

            mainHandler.post {
                onStreamConfigured(activePreviewSize, sensorOrientation)
            }

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != openGeneration.get() || !activityActive) {
                        try { camera.close() } catch (_: Throwable) {}
                        return
                    }
                    cameraDevice = camera
                    createSession(camera, chosenJpeg, gen, tryHighSpeed = usingHighSpeedSession, attempting60 = want60)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    try { camera.close() } catch (_: Throwable) {}
                    if (cameraDevice === camera) cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    try { camera.close() } catch (_: Throwable) {}
                    if (cameraDevice === camera) cameraDevice = null
                }
            }, handler)
        } catch (_: Throwable) {
            // Silently ignore transient HAL race conditions
        }
    }

    private fun createSession(
        camera: CameraDevice,
        jpegSize: Size,
        gen: Int,
        tryHighSpeed: Boolean,
        attempting60: Boolean
    ) {
        if (gen != openGeneration.get() || !activityActive) return
        val handler = cameraHandler ?: return
        val pSurface = previewSurface ?: return

        try {
            imageReader?.close()
            imageReader = null

            val outputs = mutableListOf(OutputConfiguration(pSurface))

            if (currentMode == CameraMode.PHOTO) {
                imageReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 6).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                        try {
                            val buffer = img.planes[0].buffer
                            val bytes = ByteArray(buffer.remaining())
                            buffer.get(bytes)

                            val shouldFinish: Boolean
                            synchronized(pendingFrames) {
                                if (pendingCaptureCallback != null) {
                                    pendingFrames.add(bytes)
                                    shouldFinish = pendingFrames.size >= pendingTargetFrames
                                } else {
                                    shouldFinish = false
                                }
                            }
                            if (shouldFinish) {
                                finishBurstCapture()
                            }
                        } finally {
                            img.close()
                        }
                    }, handler)
                }
                outputs.add(OutputConfiguration(imageReader!!.surface))
            }

            val sessionType = if (tryHighSpeed && currentMode == CameraMode.VIDEO) {
                SessionConfiguration.SESSION_HIGH_SPEED
            } else {
                SessionConfiguration.SESSION_REGULAR
            }

            val executor = Executor { cmd -> handler.post(cmd) }
            val sessionConfig = SessionConfiguration(
                sessionType,
                outputs,
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (gen != openGeneration.get() || !activityActive || cameraDevice !== camera) {
                            try { session.close() } catch (_: Throwable) {}
                            return
                        }
                        captureSession = session
                        highSpeedSession = session as? CameraConstrainedHighSpeedCaptureSession
                        usingHighSpeedSession = (tryHighSpeed && highSpeedSession != null)

                        try {
                            val template = if (currentMode == CameraMode.VIDEO) {
                                CameraDevice.TEMPLATE_RECORD
                            } else {
                                CameraDevice.TEMPLATE_PREVIEW
                            }
                            val builder = camera.createCaptureRequest(template).apply {
                                addTarget(pSurface)
                            }
                            previewBuilder = builder
                            configureCommonRequestParams(builder, isStill = false)

                            videoFirstFrameArrived = false
                            val frameMonitor = if (attempting60 && currentMode == CameraMode.VIDEO) {
                                object : CameraCaptureSession.CaptureCallback() {
                                    override fun onCaptureCompleted(
                                        s: CameraCaptureSession,
                                        req: CaptureRequest,
                                        res: android.hardware.camera2.TotalCaptureResult
                                    ) {
                                        videoFirstFrameArrived = true
                                    }
                                }
                            } else {
                                null
                            }

                            // Submit synchronously inside onConfigured so any exception triggers immediate fallback!
                            val hs = highSpeedSession
                            if (usingHighSpeedSession && hs != null) {
                                val burst = hs.createHighSpeedRequestList(builder.build())
                                hs.setRepeatingBurst(burst, frameMonitor, handler)
                            } else {
                                session.setRepeatingRequest(builder.build(), frameMonitor, handler)
                            }

                            emitHud()

                            // Arm 800ms frame watchdog for 60fps: if HAL accepted request but stalled frames, auto-fallback to 30fps
                            if (attempting60 && currentMode == CameraMode.VIDEO) {
                                video60WatchdogRunnable?.let { handler.removeCallbacks(it) }
                                val watchdog = Runnable {
                                    if (gen == openGeneration.get() && activityActive && !videoFirstFrameArrived) {
                                        fallbackFrom60Fps(
                                            camera,
                                            jpegSize,
                                            gen,
                                            reason = "60fps stalled (0 frames in 800ms via $detected60Path)"
                                        )
                                    }
                                }
                                video60WatchdogRunnable = watchdog
                                handler.postDelayed(watchdog, 800L)
                            }
                        } catch (t: Throwable) {
                            if (attempting60 || tryHighSpeed) {
                                fallbackFrom60Fps(
                                    camera,
                                    jpegSize,
                                    gen,
                                    reason = "60fps request error: ${t.javaClass.simpleName}: ${t.message}"
                                )
                            }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (gen != openGeneration.get() || !activityActive) return
                        if (attempting60 || tryHighSpeed) {
                            fallbackFrom60Fps(
                                camera,
                                jpegSize,
                                gen,
                                reason = "60fps session configure failed ($detected60Path)"
                            )
                        }
                    }
                }
            )

            // Provide session parameters for HighSpeedSession as required by Android Camera2 HALs
            if (sessionType == SessionConfiguration.SESSION_HIGH_SPEED && activeHighSpeedRange != null) {
                try {
                    val initReq = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    initReq.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, activeHighSpeedRange!!)
                    sessionConfig.sessionParameters = initReq.build()
                } catch (_: Throwable) {
                }
            }

            camera.createCaptureSession(sessionConfig)
        } catch (t: Throwable) {
            if (attempting60 || tryHighSpeed) {
                fallbackFrom60Fps(
                    camera,
                    jpegSize,
                    gen,
                    reason = "60fps createSession error: ${t.javaClass.simpleName}: ${t.message}"
                )
            }
        }
    }

    private fun fallbackFrom60Fps(camera: CameraDevice, jpegSize: Size, gen: Int, reason: String) {
        video60WatchdogRunnable?.let { cameraHandler?.removeCallbacks(it) }
        video60WatchdogRunnable = null
        last60FailureReason = reason
        activeCameraId?.let { failed60CameraIds.add(it) }
        usingHighSpeedSession = false
        highSpeedSession = null
        detected60Path = Fps60Path.NONE
        activeVideoFps = 30
        requestedVideoFps = 30
        try { captureSession?.close() } catch (_: Throwable) {}
        captureSession = null
        createSession(camera, jpegSize, gen, tryHighSpeed = false, attempting60 = false)
    }

    private fun applyRepeatingRequest() {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        val handler = cameraHandler ?: return

        handler.post {
            try {
                configureCommonRequestParams(builder, isStill = false)
                val hs = highSpeedSession
                if (usingHighSpeedSession && hs != null) {
                    val burst = hs.createHighSpeedRequestList(builder.build())
                    hs.setRepeatingBurst(burst, null, handler)
                } else {
                    session.setRepeatingRequest(builder.build(), null, handler)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun configureCommonRequestParams(builder: CaptureRequest.Builder, isStill: Boolean) {
        val chars = activeCharacteristics ?: return

        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(
            CaptureRequest.CONTROL_AF_MODE,
            if (currentMode == CameraMode.VIDEO) {
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            } else {
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            }
        )
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)

        // Keep hardware OIS active in both Photo and Video (works at both 30fps and 60fps)
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        if (oisModes != null && oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
        }

        if (currentMode == CameraMode.VIDEO) {
            // At 30fps enable software EIS too; at 60fps keep software EIS OFF because MediaTek HAL often clamps EIS to 30fps
            val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            if (eisModes != null) {
                if (activeVideoFps < 60 && eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)) {
                    builder.set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    )
                } else {
                    builder.set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                    )
                }
            }

            if (usingHighSpeedSession && activeHighSpeedRange != null) {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, activeHighSpeedRange!!)
            } else {
                val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
                val desired: Range<Int>? = if (activeVideoFps >= 60) {
                    fpsRanges.firstOrNull { it.lower == 60 && it.upper == 60 }
                        ?: fpsRanges.firstOrNull { it.upper >= 60 }
                        ?: Range(60, 60)
                } else {
                    fpsRanges.firstOrNull { it.lower == 30 && it.upper == 30 }
                        ?: fpsRanges.firstOrNull { it.upper == 30 }
                }
                if (desired != null) {
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, desired)
                }
            }

            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (torchEnabled && !isFrontFacing) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
            )
        } else {
            when (flashMode) {
                FlashMode.OFF -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
                }
                FlashMode.AUTO -> {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH)
                }
                FlashMode.ON -> {
                    builder.set(
                        CaptureRequest.CONTROL_AE_MODE,
                        if (isStill) CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH else CameraMetadata.CONTROL_AE_MODE_ON
                    )
                }
            }
        }

        val aeRange: Range<Int>? = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        if (aeRange != null && aeStep != null && aeStep.toFloat() > 0f) {
            val steps = (evBias / aeStep.toFloat()).roundToInt().coerceIn(aeRange.lower, aeRange.upper)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
        }

        val effectiveTargetZoom = if (usingDedicatedUltraWide) 1.0f else requestedZoom
        val halZoom = effectiveTargetZoom.coerceIn(minHalZoom, maxHalZoom)
        currentExtraZoom = if (effectiveTargetZoom > maxHalZoom) {
            (effectiveTargetZoom / maxHalZoom).coerceAtLeast(1.0f)
        } else {
            1.0f
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, halZoom)
        } else {
            val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (activeArray != null && halZoom > 1.0f) {
                val cropW = (activeArray.width() / halZoom).toInt()
                val cropH = (activeArray.height() / halZoom).toInt()
                val cx = (activeArray.width() - cropW) / 2
                val cy = (activeArray.height() - cropH) / 2
                builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(cx, cy, cx + cropW, cy + cropH))
            }
        }
    }

    private fun chooseOptimalStreamSize(sizes: Array<Size>): Size {
        if (currentMode == CameraMode.VIDEO) {
            val targetW = videoResolution.longEdge
            val targetH = videoResolution.shortEdge
            sizes.firstOrNull { it.width == targetW && it.height == targetH }?.let { return it }
            val ratio16x9 = 16.0 / 9.0
            val candidates = sizes.filter {
                abs((it.width.toDouble() / it.height) - ratio16x9) < 0.08 && it.width <= targetW
            }
            return candidates.maxByOrNull { it.width.toLong() * it.height.toLong() }
                ?: sizes.firstOrNull { it.width == 1920 && it.height == 1080 }
                ?: Size(1920, 1080)
        }

        val targetRatio = 4.0 / 3.0
        val candidates = sizes.filter {
            it.width in 960..1920 && abs((it.width.toDouble() / it.height) - targetRatio) < 0.08
        }
        return candidates.minByOrNull { abs(it.width - 1440) }
            ?: sizes.firstOrNull { it.width <= 1920 }
            ?: Size(1440, 1080)
    }

    private fun computeEqFocalMm(): Int {
        return when {
            isFrontFacing -> (24f * requestedZoom).roundToInt()
            usingDedicatedUltraWide || requestedZoom < 0.95f -> 15
            else -> (23f * requestedZoom).roundToInt()
        }
    }

    private fun computeBadgeLabel(isSr: Boolean): String {
        if (currentMode == CameraMode.VIDEO) {
            return "${videoResolution.label} · ${activeVideoFps}FPS"
        }
        if (isSr && currentExtraZoom <= 1.02f) {
            val srMp = (activeCaptureSize.width.toLong() * activeCaptureSize.height.toLong() * 4L) / 1_000_000.0
            return String.format(Locale.US, "SR %.0fMP", srMp)
        }
        val mp = (activeCaptureSize.width.toLong() * activeCaptureSize.height.toLong()) / 1_000_000.0
        return String.format(Locale.US, "%.1fMP", mp)
    }

    private fun emitHud() {
        val isSr = srModeEnabled && !isFrontFacing && currentMode == CameraMode.PHOTO
        val minZ = getMinAllowedZoom()
        val maxZ = getMaxAllowedZoom()
        requestedZoom = requestedZoom.coerceIn(minZ, maxZ)
        val state = CameraHudState(
            mode = currentMode,
            isFront = isFrontFacing,
            zoom = requestedZoom,
            minZoom = minZ,
            maxZoom = maxZ,
            extraZoom = currentExtraZoom,
            eqFocalMm = computeEqFocalMm(),
            badgeLabel = computeBadgeLabel(isSr),
            isSrActive = isSr,
            hasUltraWide = hasUltraWide(),
            videoRes = videoResolution,
            videoFps = activeVideoFps,
            supports60Fps = detected60Path != Fps60Path.NONE && videoResolution.maxFps >= 60,
            torchOn = torchEnabled
        )
        mainHandler.post { onHudUpdated(state) }
    }

    /** Compact FPS inspector shown when user long-presses the FPS button in Video mode. */
    fun buildFpsDiagnostics(liveMeasuredFps: Float): String {
        val sb = StringBuilder()
        val chars = activeCharacteristics
        sb.appendLine("Active Camera ID: ${activeCameraId ?: "?"}")
        sb.appendLine("Stream: ${activePreviewSize.width}×${activePreviewSize.height}")
        sb.appendLine(String.format(Locale.US, "Real Measured FPS: %.1f fps", liveMeasuredFps))
        sb.appendLine("Active Target: $activeVideoFps fps ($detected60Path)")
        sb.appendLine("HighSpeed Session: ${if (usingHighSpeedSession) "ON" else "OFF"}")
        sb.appendLine("Last 60fps fallback: $last60FailureReason")
        sb.appendLine("────────────────────────")

        if (chars != null) {
            val aeRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
            sb.appendLine("AE FPS Ranges:")
            sb.appendLine("  " + aeRanges.joinToString { "[${it.lower}-${it.upper}]" })

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map != null) {
                val dur1080 = try { map.getOutputMinFrameDuration(SurfaceTexture::class.java, Size(1920, 1080)) } catch (_: Throwable) { 0L }
                val dur720 = try { map.getOutputMinFrameDuration(SurfaceTexture::class.java, Size(1280, 720)) } catch (_: Throwable) { 0L }
                sb.appendLine(String.format(Locale.US, "MinDur 1080p: %.1fms (max %.0f fps)", dur1080 / 1e6, if (dur1080 > 0) 1e9 / dur1080 else 0.0))
                sb.appendLine(String.format(Locale.US, "MinDur 720p: %.1fms (max %.0f fps)", dur720 / 1e6, if (dur720 > 0) 1e9 / dur720 else 0.0))

                val hsSizes = map.highSpeedVideoSizes ?: emptyArray()
                if (hsSizes.isEmpty()) {
                    sb.appendLine("HighSpeedVideo: None (blocked by HyperOS)")
                } else {
                    sb.appendLine("HighSpeedVideo:")
                    for (sz in hsSizes.take(6)) {
                        val ranges = map.getHighSpeedVideoFpsRangesFor(sz) ?: emptyArray()
                        sb.appendLine("  ${sz.width}×${sz.height}: " + ranges.joinToString { "[${it.lower}-${it.upper}]" })
                    }
                }
            }
        }
        return sb.toString()
    }

    companion object {
        private val HIDDEN_ID_CANDIDATES = listOf("2", "3", "4", "5", "6", "7", "20", "21", "22", "23", "100", "101")
    }
}
