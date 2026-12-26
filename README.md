# KCam

Fast, lightweight Android camera built with Camera2, OpenGL ES, and Rust.

## Features
- **Instant cold start:** Zero-bloat Kotlin + Camera2 shell with an async Rust native core (`libkcam_core.so`, ~876 KB).
- **Live 60fps OpenGL ES preview & filters:** Original (default), Leica Authentic, Leica Vibrant, and Tokyo Airy — baked identically into photos (Rust) and videos (OpenGL EGL).
- **Multi-frame SR 50MP:** 4-frame burst alignment and noise-reducing fusion in Rust (`rayon`).
- **Zoom & Lenses:** 0.6× ultra-wide to 30× photo zoom, 1×–10× rear video zoom, mirrored front camera (1×–4×).
- **Video Recording:** H.264 + AAC, selectable 720p/1080p/4K and 30/60 FPS, OIS/EIS, torch, live zoom, and pause/resume.

## Build
```bash
./build.sh
```
Requires Rust (`aarch64-linux-android` target), Android NDK, Android SDK (API 35), and Gradle 8.8+.
