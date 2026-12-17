#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BUILD_TOOLS="$SDK/build-tools/35.0.1"
PLATFORM_JAR="$SDK/platforms/android-33/android.jar"
NDK="$SDK/ndk/27.3.13750724"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"

BUILD="$ROOT/build"
rm -rf "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$BUILD/res_flat" "$BUILD/out" "$BUILD/apk_stage"
mkdir -p "$BUILD"/{gen,classes,dex,res_flat,out,jniLibs/arm64-v8a,jniLibs/armeabi-v7a}

echo "[1/6] Compiling native C++17 libkaraokelab.so (arm64-v8a)..."
"$TOOLCHAIN/aarch64-linux-android33-clang++" \
  -std=c++17 -O3 -fPIC -shared -static-libstdc++ -Wall -Wextra -Wno-unused-parameter -Wno-deprecated-declarations \
  "$ROOT/cpp/engine_aaudio.cpp" \
  "$ROOT/cpp/engine_opensl.cpp" \
  "$ROOT/cpp/engine_usb_uac.cpp" \
  "$ROOT/cpp/jni_bridge.cpp" \
  -laaudio -lOpenSLES -landroid -llog -lm \
  -o "$BUILD/jniLibs/arm64-v8a/libkaraokelab.so"

echo "[2/6] Compiling native C++17 libkaraokelab.so (armeabi-v7a)..."
"$TOOLCHAIN/armv7a-linux-androideabi33-clang++" \
  -std=c++17 -O3 -fPIC -shared -static-libstdc++ -Wall -Wextra -Wno-unused-parameter -Wno-deprecated-declarations \
  "$ROOT/cpp/engine_aaudio.cpp" \
  "$ROOT/cpp/engine_opensl.cpp" \
  "$ROOT/cpp/engine_usb_uac.cpp" \
  "$ROOT/cpp/jni_bridge.cpp" \
  -laaudio -lOpenSLES -landroid -llog -lm \
  -o "$BUILD/jniLibs/armeabi-v7a/libkaraokelab.so"

echo "[3/6] Compiling & linking Android resources (aapt2)..."
"$BUILD_TOOLS/aapt2" compile --dir "$ROOT/res" -o "$BUILD/res_flat/res.zip"
"$BUILD_TOOLS/aapt2" link \
  -I "$PLATFORM_JAR" \
  --manifest "$ROOT/AndroidManifest.xml" \
  --java "$BUILD/gen" \
  -o "$BUILD/out/unsigned.apk" \
  "$BUILD/res_flat/res.zip"

echo "[4/6] Compiling Java sources (javac -source 1.8 -target 1.8)..."
JAVA_FILES=$(find "$ROOT/src" "$BUILD/gen" -name "*.java")
javac -source 1.8 -target 1.8 -Xlint:-options -classpath "$PLATFORM_JAR" -d "$BUILD/classes" $JAVA_FILES

echo "[5/6] Converting bytecode to DEX (d8)..."
CLASS_FILES=$(find "$BUILD/classes" -name "*.class")
"$BUILD_TOOLS/d8" --min-api 29 --lib "$PLATFORM_JAR" --output "$BUILD/dex" $CLASS_FILES

echo "[6/6] Packaging, aligning, and signing APK..."
cp "$BUILD/out/unsigned.apk" "$BUILD/out/packaged.apk"
(
  cd "$BUILD/dex"
  zip -q -u "$BUILD/out/packaged.apk" classes.dex
)
mkdir -p "$BUILD/apk_stage/lib/arm64-v8a" "$BUILD/apk_stage/lib/armeabi-v7a"
cp "$BUILD/jniLibs/arm64-v8a/libkaraokelab.so" "$BUILD/apk_stage/lib/arm64-v8a/"
cp "$BUILD/jniLibs/armeabi-v7a/libkaraokelab.so" "$BUILD/apk_stage/lib/armeabi-v7a/"
(
  cd "$BUILD/apk_stage"
  zip -q -0 -r "$BUILD/out/packaged.apk" lib
)

"$BUILD_TOOLS/zipalign" -f -p 4 "$BUILD/out/packaged.apk" "$BUILD/out/aligned.apk"

KEYSTORE="$BUILD/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v -keystore "$KEYSTORE" -storepass android -alias debugkey \
    -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=DuduKaraokeLab,O=Dudu,C=US" >/dev/null 2>&1
fi

"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --out "$BUILD/out/dudu-karaoke-lab.apk" "$BUILD/out/aligned.apk"

"$BUILD_TOOLS/apksigner" verify "$BUILD/out/dudu-karaoke-lab.apk"
ls -lh "$BUILD/out/dudu-karaoke-lab.apk"
echo "BUILD SUCCEEDED: $BUILD/out/dudu-karaoke-lab.apk"
