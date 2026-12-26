package com.kcam.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class VideoResolution(
    val label: String,
    val shortEdge: Int,
    val longEdge: Int,
    val maxFps: Int
) {
    HD_720("720p", 720, 1280, 60),
    FHD_1080("1080p", 1080, 1920, 60),
    UHD_4K("4K", 2160, 3840, 30);

    fun next(): VideoResolution = entries[(ordinal + 1) % entries.size]
}

data class VideoSurfaceConfig(
    val surface: Surface,
    val surfaceWidth: Int,
    val surfaceHeight: Int,
    val rotate90ForEncoder: Boolean
)

data class VideoStopResult(
    val uri: Uri?,
    val thumbnail: Bitmap?,
    val durationMs: Long,
    val error: String? = null
)

/**
 * Hardware H.264 + AAC MediaRecorder driven by an OpenGL EGL input surface,
 * allowing live Leica/Tokyo filters and smooth GPU zoom to be baked directly into the MP4.
 */
class VideoRecorder(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var pfd: ParcelFileDescriptor? = null
    private var pendingUri: Uri? = null
    private var inputSurface: Surface? = null

    @Volatile var isRecording: Boolean = false
        private set
    @Volatile var isPaused: Boolean = false
        private set

    private var startElapsedMs: Long = 0L
    private var pausedAtMs: Long = 0L
    private var accumulatedPausedMs: Long = 0L

    fun start(
        resolution: VideoResolution,
        fps: Int,
        recordAudio: Boolean
    ): VideoSurfaceConfig {
        releaseInternal(deletePending = true)

        val effectiveFps = fps.coerceAtMost(resolution.maxFps)
        val portraitSupported = isAvcSizeSupported(resolution.shortEdge, resolution.longEdge)
        val encW = if (portraitSupported) resolution.shortEdge else resolution.longEdge
        val encH = if (portraitSupported) resolution.longEdge else resolution.shortEdge
        val rotate90 = !portraitSupported

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "KCAM_VID_${stamp}_${resolution.label}${effectiveFps}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/KCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Không tạo được file video trong MediaStore")
        val fd = resolver.openFileDescriptor(uri, "rw")
            ?: run {
                resolver.delete(uri, null, null)
                throw IllegalStateException("Không mở được file descriptor cho video")
            }

        pendingUri = uri
        pfd = fd

        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        try {
            if (recordAudio) {
                mr.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            }
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setOutputFile(fd.fileDescriptor)
            mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            mr.setVideoEncodingBitRate(computeBitrate(resolution, effectiveFps))
            mr.setVideoFrameRate(effectiveFps)
            mr.setVideoSize(encW, encH)
            if (rotate90) {
                mr.setOrientationHint(90)
            }
            if (recordAudio) {
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mr.setAudioEncodingBitRate(128_000)
                mr.setAudioSamplingRate(48_000)
                mr.setAudioChannels(2)
            }

            mr.prepare()
            val surface = mr.surface
            mr.start()

            recorder = mr
            inputSurface = surface
            isRecording = true
            isPaused = false
            startElapsedMs = android.os.SystemClock.elapsedRealtime()
            accumulatedPausedMs = 0L
            pausedAtMs = 0L

            return VideoSurfaceConfig(
                surface = surface,
                surfaceWidth = encW,
                surfaceHeight = encH,
                rotate90ForEncoder = rotate90
            )
        } catch (t: Throwable) {
            try { mr.reset() } catch (_: Throwable) {}
            try { mr.release() } catch (_: Throwable) {}
            releaseInternal(deletePending = true)
            throw t
        }
    }

    fun pause(): Boolean {
        val mr = recorder ?: return false
        if (!isRecording || isPaused) return false
        return try {
            mr.pause()
            isPaused = true
            pausedAtMs = android.os.SystemClock.elapsedRealtime()
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun resume(): Boolean {
        val mr = recorder ?: return false
        if (!isRecording || !isPaused) return false
        return try {
            mr.resume()
            if (pausedAtMs > 0L) {
                accumulatedPausedMs += (android.os.SystemClock.elapsedRealtime() - pausedAtMs)
                pausedAtMs = 0L
            }
            isPaused = false
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun currentDurationMs(): Long {
        if (!isRecording) return 0L
        val now = if (isPaused && pausedAtMs > 0L) pausedAtMs else android.os.SystemClock.elapsedRealtime()
        return (now - startElapsedMs - accumulatedPausedMs).coerceAtLeast(0L)
    }

    fun stop(): VideoStopResult {
        val mr = recorder ?: return VideoStopResult(null, null, 0L, "Chưa bắt đầu quay")
        val duration = currentDurationMs()
        val uri = pendingUri
        var stopError: String? = null

        isRecording = false
        isPaused = false

        try {
            mr.stop()
        } catch (t: Throwable) {
            stopError = t.message ?: "Video quá ngắn"
        }

        try { mr.reset() } catch (_: Throwable) {}
        try { mr.release() } catch (_: Throwable) {}
        recorder = null
        inputSurface = null

        try { pfd?.close() } catch (_: Throwable) {}
        pfd = null

        if (stopError != null || uri == null || duration < 350L) {
            if (uri != null) {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
            }
            pendingUri = null
            return VideoStopResult(null, null, duration, stopError ?: "Video quá ngắn")
        }

        try {
            val finish = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, finish, null, null)
        } catch (_: Throwable) {
        }

        val thumb = extractVideoThumbnail(uri)
        pendingUri = null
        return VideoStopResult(uri = uri, thumbnail = thumb, durationMs = duration)
    }

    private fun releaseInternal(deletePending: Boolean) {
        isRecording = false
        isPaused = false
        try { recorder?.release() } catch (_: Throwable) {}
        recorder = null
        inputSurface = null
        try { pfd?.close() } catch (_: Throwable) {}
        pfd = null
        if (deletePending && pendingUri != null) {
            try { context.contentResolver.delete(pendingUri!!, null, null) } catch (_: Throwable) {}
        }
        pendingUri = null
    }

    private fun extractVideoThumbnail(uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (_: Throwable) {
            null
        } finally {
            try { retriever.release() } catch (_: Throwable) {}
        }
    }

    private fun computeBitrate(res: VideoResolution, fps: Int): Int {
        return when (res) {
            VideoResolution.HD_720 -> if (fps >= 60) 9_000_000 else 6_000_000
            VideoResolution.FHD_1080 -> if (fps >= 60) 18_000_000 else 12_000_000
            VideoResolution.UHD_4K -> 32_000_000
        }
    }

    private fun isAvcSizeSupported(w: Int, h: Int): Boolean {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) continue
                val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities ?: continue
                if (caps.isSizeSupported(w, h)) return true
            }
            false
        } catch (_: Throwable) {
            false
        }
    }
}
