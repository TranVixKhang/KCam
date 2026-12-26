# KCam Design Specification

- **App Name:** KCam
- **Package ID:** `com.kcam.app`
- **Target Device:** Xiaomi Redmi Note 14 Pro 5G Global (Dimensity 7300-Ultra, Mali-G615 MC2, HyperOS stock unrooted, Android 14/15)
- **Min SDK / Target SDK:** 29 / 35
- **ABI:** `arm64-v8a` (`aarch64-linux-android`)

## Architecture
1. **Ultra-thin Kotlin + Camera2 Shell:**
   - Single `MainActivity` with no Jetpack Compose, no CameraX, no AppCompat bloat — pure `android.app.Activity` + AndroidX minimal or raw platform APIs for sub-250ms cold start.
   - Parallel camera initialization on dedicated high-priority `HandlerThread` while UI surface inflates.
   - Supports rear multi-lens (`0.6x` Ultra-Wide + `1x..30x` Main 200MP) AND front camera toggle (`Flip` button), with horizontal mirror correction on front preview and capture.
   - `200MP` mode queries `SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION` (API 31+) and `SCALER_STREAM_CONFIGURATION_MAP` at runtime, picking the highest available resolution and gracefully falling back if HyperOS locks third-party 200MP access.
   - Built-in **Camera2 Diagnostics** modal reading live `CameraCharacteristics` from the device.
2. **Real-Time 60fps OpenGL ES 3.0 Preview (`GLSurfaceView` + `SurfaceTexture`):**
   - External OES texture shader renders live camera frames on Mali-G615 GPU with zero CPU readback.
   - Fragment shader implements the exact mathematical transforms of the 4 presets (`Original`, `Leica Authentic`, `Leica Vibrant`, `Tokyo Airy`), live digital zoom preview beyond HAL limits, and EV preview adjustment.
3. **Rust Core (`libkcam_core.so` via JNI):**
   - Processes captured JPEG bytes on background worker thread.
   - Decodes JPEG → applies software crop + bicubic upscale + unsharp mask for zoom beyond HAL max (up to 30x) → applies preset color grading matching the GLSL shader → optionally renders the Leica-style white bottom watermark strip (`KCAM`, `REDMI NOTE 14 PRO 5G · <FILTER>`, red dot, focal length, aperture, exposure/ISO, date, MP) → encodes JPEG (quality 94) → writes to MediaStore `DCIM/KCam`.
   - Unit-tested natively with `cargo test`.

## Presets
1. `0` — **Original**: Clean sensor output.
2. `1` — **Leica Authentic**: Deep S-curve contrast, subtle warm midtones / cool shadows, optical radial vignette.
3. `2` — **Leica Vibrant**: Lifted clarity, crisp contrast, rich saturation.
4. `3` — **Tokyo Airy**: Lifted shadows, gentle contrast, cool cyan/blue Japanese street aesthetic.
