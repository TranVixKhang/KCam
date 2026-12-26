#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"

echo "==> 1. Running Rust unit tests..."
(cd "$ROOT_DIR/rust" && cargo test)

echo "==> 2. Cross-compiling libkcam_core.so (aarch64-linux-android)..."
(cd "$ROOT_DIR/rust" && cargo build --release --target aarch64-linux-android)

echo "==> 3. Copying native library into Android jniLibs..."
mkdir -p "$ROOT_DIR/android/app/src/main/jniLibs/arm64-v8a"
cp "$ROOT_DIR/rust/target/aarch64-linux-android/release/libkcam_core.so" \
   "$ROOT_DIR/android/app/src/main/jniLibs/arm64-v8a/"

echo "==> 4. Building Android APKs..."
(cd "$ROOT_DIR/android" && gradle assembleRelease assembleDebug)

echo "==> Done! APKs available at:"
ls -lh "$ROOT_DIR/android/app/build/outputs/apk/release/"*.apk \
       "$ROOT_DIR/android/app/build/outputs/apk/debug/"*.apk
