package com.kcam.app

object NativeProcessor {
    @Volatile
    private var loaded = false

    fun ensureLoaded() {
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    System.loadLibrary("kcam_core")
                    loaded = true
                }
            }
        }
    }

    external fun processPhoto(
        inputBytes: ByteArray,
        filterId: Int,
        evBias: Float,
        extraZoom: Float,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean
    ): ByteArray

    external fun processBurstPhoto(
        frames: Array<ByteArray>,
        filterId: Int,
        evBias: Float,
        extraZoom: Float,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        upscale2x: Boolean
    ): ByteArray

    external fun engineVersion(): String
}
