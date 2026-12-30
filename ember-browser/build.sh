#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
NDK_DIR="${NDK_DIR:-$(ls -d "$ANDROID_HOME"/ndk/* | head -1)}"
BUILD_TOOLS="$ANDROID_HOME/build-tools/35.0.0"
PLATFORM_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
SUPPORTED_ABIS=(arm64-v8a armeabi-v7a x86_64)
TARGETS=(aarch64-linux-android armv7-linux-androideabi x86_64-linux-android)
LINKERS=(aarch64-linux-android24-clang armv7a-linux-androideabi24-clang x86_64-linux-android24-clang)

OUT="$ROOT/build"
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/stage/lib"

echo "[1/6] Rust core"
TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
for i in "${!SUPPORTED_ABIS[@]}"; do
  abi="${SUPPORTED_ABIS[$i]}"
  target="${TARGETS[$i]}"
  env_name="CARGO_TARGET_$(echo "$target" | tr '[:lower:]-' '[:upper:]_')_LINKER"
  export "$env_name=$TOOLCHAIN/${LINKERS[$i]}"
  (cd "$ROOT/core" && cargo build --release --target "$target")
  mkdir -p "$OUT/stage/lib/$abi"
  cp "$ROOT/core/target/$target/release/libember_core.so" "$OUT/stage/lib/$abi/"
  if [ -f "$ROOT/android/jniLibs/$abi/libaria2c.so" ]; then
    cp "$ROOT/android/jniLibs/$abi/libaria2c.so" "$OUT/stage/lib/$abi/"
    echo "  + bundled libaria2c.so ($abi)"
  else
    echo "  - libaria2c.so ($abi) tidak ditemukan (akan memakai RPC eksternal / DownloadManager)"
  fi
done

echo "[2/6] aapt2"
"$BUILD_TOOLS/aapt2" compile --dir "$ROOT/android/res" -o "$OUT/res.zip"
"$BUILD_TOOLS/aapt2" link \
  -o "$OUT/unsigned.apk" \
  -I "$PLATFORM_JAR" \
  --manifest "$ROOT/android/AndroidManifest.xml" \
  --java "$OUT/gen" \
  "$OUT/res.zip"

echo "[3/6] javac"
find "$ROOT/android/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac --release 11 -cp "$PLATFORM_JAR" -d "$OUT/classes" @"$OUT/sources.txt"

echo "[4/6] d8"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$BUILD_TOOLS/d8" \
  --lib "$PLATFORM_JAR" \
  --min-api 24 \
  --output "$OUT/dex" \
  @"$OUT/classes.txt"
cp "$OUT/dex/classes.dex" "$OUT/stage/classes.dex"

echo "[5/6] package + zipalign"
(cd "$OUT/stage" && zip -q -r -0 "$OUT/unsigned.apk" lib && zip -q "$OUT/unsigned.apk" classes.dex)
"$BUILD_TOOLS/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[6/6] sign"
KEYSTORE="$ROOT/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair \
    -keystore "$KEYSTORE" \
    -alias ember \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -storepass android \
    -keypass android \
    -dname "CN=Ember Debug, OU=Dev, O=Ember, L=NA, ST=NA, C=ID"
fi
"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias ember \
  --ks-pass pass:android \
  --key-pass pass:android \
  --out "$ROOT/ember-debug.apk" \
  "$OUT/aligned.apk"

"$BUILD_TOOLS/apksigner" verify --verbose "$ROOT/ember-debug.apk" | tail -3
echo
ls -lh "$ROOT/ember-debug.apk"
