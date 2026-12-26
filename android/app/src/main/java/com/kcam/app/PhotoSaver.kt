package com.kcam.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

data class CaptureMeta(
    val filter: FilterPreset,
    val evBias: Float,
    val extraZoom: Float,
    val rotationDegrees: Int,
    val mirrorHorizontal: Boolean,
    val isSrBurst: Boolean,
    val frameCount: Int
)

data class SavedPhotoResult(
    val uri: Uri?,
    val thumbnail: Bitmap?,
    val elapsedMs: Long,
    val sizeKb: Int,
    val isSrBurst: Boolean,
    val frameCount: Int,
    val error: String? = null
)

class PhotoSaver(private val context: Context) {
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "KCam-RustWorker").apply { priority = Thread.NORM_PRIORITY + 1 }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    fun warmupRust() {
        worker.execute {
            try {
                NativeProcessor.ensureLoaded()
            } catch (_: Throwable) {
            }
        }
    }

    fun processAndSaveBurst(
        rawFrames: List<ByteArray>,
        meta: CaptureMeta,
        onComplete: (SavedPhotoResult) -> Unit
    ) {
        if (rawFrames.isEmpty()) return
        worker.execute {
            val start = System.nanoTime()
            try {
                NativeProcessor.ensureLoaded()

                val processedBytes = if (rawFrames.size > 1 || meta.isSrBurst) {
                    NativeProcessor.processBurstPhoto(
                        frames = rawFrames.toTypedArray(),
                        filterId = meta.filter.id,
                        evBias = meta.evBias,
                        extraZoom = meta.extraZoom,
                        rotationDegrees = meta.rotationDegrees,
                        mirrorHorizontal = meta.mirrorHorizontal,
                        upscale2x = meta.isSrBurst
                    )
                } else {
                    NativeProcessor.processPhoto(
                        inputBytes = rawFrames[0],
                        filterId = meta.filter.id,
                        evBias = meta.evBias,
                        extraZoom = meta.extraZoom,
                        rotationDegrees = meta.rotationDegrees,
                        mirrorHorizontal = meta.mirrorHorizontal
                    )
                }

                val uri = writeToMediaStore(processedBytes, meta.filter, meta.isSrBurst)
                val thumb = decodeSmallThumbnail(processedBytes)
                val elapsedMs = (System.nanoTime() - start) / 1_000_000L

                mainHandler.post {
                    onComplete(
                        SavedPhotoResult(
                            uri = uri,
                            thumbnail = thumb,
                            elapsedMs = elapsedMs,
                            sizeKb = processedBytes.size / 1024,
                            isSrBurst = meta.isSrBurst,
                            frameCount = rawFrames.size
                        )
                    )
                }
            } catch (t: Throwable) {
                val elapsedMs = (System.nanoTime() - start) / 1_000_000L
                mainHandler.post {
                    onComplete(
                        SavedPhotoResult(
                            uri = null,
                            thumbnail = null,
                            elapsedMs = elapsedMs,
                            sizeKb = 0,
                            isSrBurst = meta.isSrBurst,
                            frameCount = rawFrames.size,
                            error = t.message ?: "Save failed"
                        )
                    )
                }
            }
        }
    }

    private fun writeToMediaStore(jpegBytes: ByteArray, filter: FilterPreset, isSr: Boolean): Uri? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val tag = if (isSr) "SR50_" else ""
        val fileName = "KCAM_${tag}${stamp}_${filter.name}.jpg"

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/KCam")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(uri)?.use { it.write(jpegBytes) }

        val finish = ContentValues().apply {
            put(MediaStore.Images.Media.IS_PENDING, 0)
        }
        resolver.update(uri, finish, null, null)
        return uri
    }

    private fun decodeSmallThumbnail(jpegBytes: ByteArray): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
        var sample = 1
        while ((opts.outWidth / sample) > 256 && (opts.outHeight / sample) > 256) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, decodeOpts)
    }

    fun shutdown() {
        worker.shutdown()
    }
}
