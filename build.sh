#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
OUT_DIR="$ROOT_DIR/build"
rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR/res_flat" "$OUT_DIR/gen" "$OUT_DIR/classes" "$OUT_DIR/dex" "$OUT_DIR/stage/lib/arm64-v8a"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
BUILD_TOOLS="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -n 1)"
PLATFORM="$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -n 1)"
ANDROID_JAR="$PLATFORM/android.jar"

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -n 1)}}"
CLANG="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"

echo "SDK:         $SDK"
echo "Build-Tools: $BUILD_TOOLS"
echo "Platform:    $PLATFORM"
echo "NDK Clang:   $CLANG"

# 1. Build ultra-lean Rust server binary (arm64-v8a)
echo "==> Building Rust core (aarch64-linux-android)..."
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CLANG"
(
  cd "$ROOT_DIR/rust"
  cargo build --release --target aarch64-linux-android
)
cp "$ROOT_DIR/rust/target/aarch64-linux-android/release/dropcore_bin" \
   "$OUT_DIR/stage/lib/arm64-v8a/libdropcore_bin.so"
chmod 755 "$OUT_DIR/stage/lib/arm64-v8a/libdropcore_bin.so"
ls -lh "$OUT_DIR/stage/lib/arm64-v8a/libdropcore_bin.so"

# 2. Compile & link Android resources with aapt2
echo "==> Compiling Android resources..."
"$BUILD_TOOLS/aapt2" compile --dir "$ROOT_DIR/android/res" -o "$OUT_DIR/res.zip"
"$BUILD_TOOLS/aapt2" link \
  -o "$OUT_DIR/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT_DIR/android/AndroidManifest.xml" \
  --java "$OUT_DIR/gen" \
  "$OUT_DIR/res.zip"

# 3. Compile Java sources
echo "==> Compiling Java sources..."
find "$ROOT_DIR/android/src" "$OUT_DIR/gen" -name "*.java" > "$OUT_DIR/sources.txt"
javac --release 11 -cp "$ANDROID_JAR" -d "$OUT_DIR/classes" @"$OUT_DIR/sources.txt"

# 4. Dex with d8
echo "==> Running d8..."
CLASS_FILES=()
while IFS= read -r -d '' f; do
  CLASS_FILES+=("$f")
done < <(find "$OUT_DIR/classes" -name "*.class" -print0)

"$BUILD_TOOLS/d8" --min-api 26 --lib "$ANDROID_JAR" --output "$OUT_DIR/dex" "${CLASS_FILES[@]}"

# 5. Pack classes.dex & native Rust binary into APK
echo "==> Packing APK..."
cp "$OUT_DIR/dex/classes.dex" "$OUT_DIR/stage/classes.dex"
(
  cd "$OUT_DIR/stage"
  zip -q -u "$OUT_DIR/unsigned.apk" classes.dex
  zip -q -u -0 "$OUT_DIR/unsigned.apk" lib/arm64-v8a/libdropcore_bin.so
)

# 6. Align & Sign APK
echo "==> Aligning and signing APK..."
"$BUILD_TOOLS/zipalign" -f -p 4 "$OUT_DIR/unsigned.apk" "$OUT_DIR/aligned.apk"

KEYSTORE="$OUT_DIR/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storepass android -keypass android \
    -alias dropcore \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=DropCore,O=DropCore,C=JP" >/dev/null 2>&1
fi

FINAL_APK="$OUT_DIR/DropCore-v1.0.apk"
"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --out "$FINAL_APK" \
  "$OUT_DIR/aligned.apk"

"$BUILD_TOOLS/apksigner" verify "$FINAL_APK"
echo "==> Build complete:"
ls -lh "$FINAL_APK"
