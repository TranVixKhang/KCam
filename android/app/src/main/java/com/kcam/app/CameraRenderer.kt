package com.kcam.app

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig as Egl14Config
import android.opengl.EGLSurface
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.opengles.GL10

/**
 * 60fps OpenGL ES renderer running directly on Mali-G615 GPU.
 * Renders the exact same Leica/Tokyo filter + live >10x digital zoom to BOTH:
 *   1. On-screen viewfinder surface
 *   2. Optional MediaRecorder EGL input surface (with continuous presentation timestamps across Pause/Resume)
 *
 * Note on front-camera mirroring:
 * Android Camera2's SurfaceTexture transform matrix (uStMatrix) ALREADY mirrors LENS_FACING_FRONT
 * horizontally like a real mirror. We preserve it directly (no double-flip) so viewfinder,
 * front video, and Rust-mirrored front photos all match 100% like a mirror.
 */
class CameraRenderer(
    private val glSurfaceView: GLSurfaceView,
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit
) : GLSurfaceView.Renderer {

    private var program = 0
    private var oesTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private val frameAvailable = AtomicBoolean(false)

    private val stMatrix = FloatArray(16)

    @Volatile var filterId: Int = FilterPreset.ORIGINAL.id
    @Volatile var evBias: Float = 0.0f
    @Volatile var extraZoom: Float = 1.0f
    @Volatile var measuredFps: Float = 0.0f
        private set

    @Volatile private var viewWidth = 1
    @Volatile private var viewHeight = 1
    @Volatile private var bufferWidth = 1440
    @Volatile private var bufferHeight = 1080
    @Volatile private var sensorOrientation = 90

    // Live camera frame-rate meter
    private var fpsFrameCount = 0
    private var fpsWindowStartNs = 0L

    // Dual-surface EGL video encoder state (accessed on GL thread)
    private var encoderSurface: Surface? = null
    private var encoderEglSurface: EGLSurface? = null
    private var encoderWidth = 1080
    private var encoderHeight = 1920
    private var encoderRotate90 = false
    @Volatile private var videoRecordingActive = false
    @Volatile private var videoRecordingPaused = false
    private var pauseStartNs = 0L
    private var totalPausedNs = 0L
    private var lastSubmittedPtsNs = 0L

    private var aPositionLoc = 0
    private var aTexCoordLoc = 0
    private var uStMatrixLoc = 0
    private var uCropScaleLoc = 0
    private var uFilterIdLoc = 0
    private var uEvBiasLoc = 0
    private var uExtraZoomLoc = 0
    private var uRotate90Loc = 0

    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(QUAD_VERTICES); position(0) }

    private val texCoordBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(QUAD_TEX_COORDS); position(0) }

    fun setStreamGeometry(width: Int, height: Int, orientation: Int) {
        bufferWidth = width.coerceAtLeast(1)
        bufferHeight = height.coerceAtLeast(1)
        sensorOrientation = orientation
        fpsFrameCount = 0
        fpsWindowStartNs = 0L
        glSurfaceView.requestRender()
    }

    fun attachVideoSurface(config: VideoSurfaceConfig) {
        glSurfaceView.queueEvent {
            destroyEncoderEglSurface()
            encoderSurface = config.surface
            encoderWidth = config.surfaceWidth
            encoderHeight = config.surfaceHeight
            encoderRotate90 = config.rotate90ForEncoder
            totalPausedNs = 0L
            pauseStartNs = 0L
            lastSubmittedPtsNs = 0L
            videoRecordingPaused = false

            val display = EGL14.eglGetCurrentDisplay()
            val eglConfig = chooseRecordableEgl14Config(display)
            if (eglConfig != null) {
                val attrs = intArrayOf(EGL14.EGL_NONE)
                val surf = EGL14.eglCreateWindowSurface(display, eglConfig, config.surface, attrs, 0)
                if (surf != null && surf != EGL14.EGL_NO_SURFACE) {
                    encoderEglSurface = surf
                    videoRecordingActive = true
                }
            }
        }
    }

    fun setVideoPaused(paused: Boolean) {
        glSurfaceView.queueEvent {
            if (paused && !videoRecordingPaused) {
                videoRecordingPaused = true
                pauseStartNs = System.nanoTime()
            } else if (!paused && videoRecordingPaused) {
                if (pauseStartNs > 0L) {
                    totalPausedNs += (System.nanoTime() - pauseStartNs)
                    pauseStartNs = 0L
                }
                videoRecordingPaused = false
            }
        }
    }

    fun detachVideoSurface(onDetached: (() -> Unit)? = null) {
        glSurfaceView.queueEvent {
            videoRecordingActive = false
            videoRecordingPaused = false
            destroyEncoderEglSurface()
            encoderSurface = null
            onDetached?.invoke()
        }
    }

    private fun destroyEncoderEglSurface() {
        val surf = encoderEglSurface
        if (surf != null && surf != EGL14.EGL_NO_SURFACE) {
            val display = EGL14.eglGetCurrentDisplay()
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglDestroySurface(display, surf)
            }
        }
        encoderEglSurface = null
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uStMatrixLoc = GLES20.glGetUniformLocation(program, "uStMatrix")
        uCropScaleLoc = GLES20.glGetUniformLocation(program, "uCropScale")
        uFilterIdLoc = GLES20.glGetUniformLocation(program, "uFilterId")
        uEvBiasLoc = GLES20.glGetUniformLocation(program, "uEvBias")
        uExtraZoomLoc = GLES20.glGetUniformLocation(program, "uExtraZoom")
        uRotate90Loc = GLES20.glGetUniformLocation(program, "uRotate90")

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTextureId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(oesTextureId)
        st.setOnFrameAvailableListener {
            frameAvailable.set(true)
            glSurfaceView.requestRender()
        }
        surfaceTexture = st
        Matrix.setIdentityM(stMatrix, 0)
        onSurfaceTextureReady(st)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        val hasNewFrame = frameAvailable.compareAndSet(true, false)
        if (hasNewFrame) {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            updateMeasuredFps()
        }

        // 1. Render to screen viewfinder
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
        drawQuad(targetW = viewWidth, targetH = viewHeight, rotate90 = false)

        // 2. Render to MediaRecorder EGL surface when recording & not paused
        val encSurf = encoderEglSurface
        if (hasNewFrame && videoRecordingActive && !videoRecordingPaused && encSurf != null) {
            val display = EGL14.eglGetCurrentDisplay()
            val context = EGL14.eglGetCurrentContext()
            val prevDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            val prevRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)

            if (EGL14.eglMakeCurrent(display, encSurf, encSurf, context)) {
                GLES20.glViewport(0, 0, encoderWidth, encoderHeight)
                drawQuad(targetW = encoderWidth, targetH = encoderHeight, rotate90 = encoderRotate90)

                val rawNow = System.nanoTime() - totalPausedNs
                val pts = if (rawNow <= lastSubmittedPtsNs) lastSubmittedPtsNs + 1_000_000L else rawNow
                lastSubmittedPtsNs = pts
                EGLExt.eglPresentationTimeANDROID(display, encSurf, pts)
                EGL14.eglSwapBuffers(display, encSurf)

                EGL14.eglMakeCurrent(display, prevDraw, prevRead, context)
            }
        }
    }

    private fun updateMeasuredFps() {
        val now = System.nanoTime()
        if (fpsWindowStartNs == 0L) {
            fpsWindowStartNs = now
            fpsFrameCount = 1
            return
        }
        fpsFrameCount++
        val elapsedNs = now - fpsWindowStartNs
        if (elapsedNs >= 500_000_000L) {
            measuredFps = (fpsFrameCount * 1_000_000_000.0 / elapsedNs).toFloat()
            fpsFrameCount = 0
            fpsWindowStartNs = now
        }
    }

    private fun drawQuad(targetW: Int, targetH: Int, rotate90: Boolean) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        val rotatedSensor = (sensorOrientation == 90 || sensorOrientation == 270)
        val camW = (if (rotatedSensor) bufferHeight else bufferWidth).toFloat()
        val camH = (if (rotatedSensor) bufferWidth else bufferHeight).toFloat()
        val camAspect = camW / camH

        val effOutW = (if (rotate90) targetH else targetW).toFloat()
        val effOutH = (if (rotate90) targetW else targetH).toFloat()
        val outAspect = effOutW / effOutH

        var scaleX = 1.0f
        var scaleY = 1.0f
        if (outAspect > camAspect) {
            scaleY = camAspect / outAspect
        } else {
            scaleX = outAspect / camAspect
        }

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glUniform2f(uCropScaleLoc, scaleX, scaleY)
        GLES20.glUniform1i(uFilterIdLoc, filterId)
        GLES20.glUniform1f(uEvBiasLoc, evBias)
        GLES20.glUniform1f(uExtraZoomLoc, extraZoom.coerceAtLeast(1.0f))
        GLES20.glUniform1i(uRotate90Loc, if (rotate90) 1 else 0)

        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
    }

    fun release() {
        destroyEncoderEglSurface()
        surfaceTexture?.release()
        surfaceTexture = null
    }

    private fun chooseRecordableEgl14Config(display: android.opengl.EGLDisplay): Egl14Config? {
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<Egl14Config>(1)
        val num = IntArray(1)
        if (EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0) {
            return configs[0]
        }
        val fallbackAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        )
        EGL14.eglChooseConfig(display, fallbackAttribs, 0, configs, 0, 1, num, 0)
        return configs[0]
    }

    private fun buildProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSource)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        return shader
    }

    class RecordableConfigChooser : GLSurfaceView.EGLConfigChooser {
        override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
            val attribs = intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_RENDERABLE_TYPE, 4,
                EGL_RECORDABLE_ANDROID, 1,
                EGL10.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfig = IntArray(1)
            if (egl.eglChooseConfig(display, attribs, configs, 1, numConfig) && numConfig[0] > 0 && configs[0] != null) {
                return configs[0]!!
            }
            val fallback = intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_RENDERABLE_TYPE, 4,
                EGL10.EGL_NONE
            )
            egl.eglChooseConfig(display, fallback, configs, 1, numConfig)
            return configs[0]!!
        }
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private val QUAD_VERTICES = floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
        )

        private val QUAD_TEX_COORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vScreenUv;
            void main() {
                gl_Position = aPosition;
                vScreenUv = aTexCoord;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            uniform mat4 uStMatrix;
            uniform vec2 uCropScale;
            uniform int uFilterId;
            uniform float uEvBias;
            uniform float uExtraZoom;
            uniform int uRotate90;
            varying vec2 vScreenUv;

            float sCurve(float c, float k) {
                if (c < 0.5) {
                    return 2.0 * c * c * k + c * (1.0 - k);
                } else {
                    float inv = 1.0 - c;
                    return 1.0 - 2.0 * inv * inv * k;
                }
            }

            void main() {
                vec2 uv = vScreenUv;
                if (uRotate90 == 1) {
                    uv = vec2(1.0 - vScreenUv.y, vScreenUv.x);
                }
                vec2 centered = (uv - 0.5) * (uCropScale / uExtraZoom) + 0.5;
                vec2 texCoord = (uStMatrix * vec4(centered, 0.0, 1.0)).xy;
                vec3 col = texture2D(sTexture, texCoord).rgb;

                col *= pow(2.0, uEvBias * 0.25);

                if (uFilterId == 1) {
                    // Leica Authentic
                    col.r = sCurve(col.r, 0.92);
                    col.g = sCurve(col.g, 0.94);
                    col.b = sCurve(col.b, 0.90);
                    float lum = dot(col, vec3(0.299, 0.587, 0.114));
                    col.r = lum + (col.r - lum) * 0.93 + 0.012 * (1.0 - lum);
                    col.g = lum + (col.g - lum) * 0.92;
                    col.b = lum + (col.b - lum) * 0.94 - 0.010 * lum;

                    vec2 d = uv - 0.5;
                    float vig = 1.0 - 0.40 * (dot(d, d) * 2.0);
                    col *= vig;
                } else if (uFilterId == 2) {
                    // Leica Vibrant
                    col = (col - 0.5) * 1.14 + 0.52;
                    float lum = dot(col, vec3(0.299, 0.587, 0.114));
                    col.r = lum + (col.r - lum) * 1.26;
                    col.g = lum + (col.g - lum) * 1.24;
                    col.b = lum + (col.b - lum) * 1.22;
                } else if (uFilterId == 3) {
                    // Tokyo Airy
                    col.r = col.r * 0.88 + 0.06;
                    col.g = col.g * 0.91 + 0.075;
                    col.b = col.b * 0.94 + 0.105;
                    float lum = dot(col, vec3(0.299, 0.587, 0.114));
                    col.r = lum + (col.r - lum) * 0.92 - 0.015;
                    col.g = lum + (col.g - lum) * 0.96 + 0.010;
                    col.b = lum + (col.b - lum) * 1.06 + 0.035;
                }

                gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
            }
        """
    }
}
