#!/usr/bin/env bash
#
# Builds the QuickJS command line interpreter yt-dlp uses to solve YouTube's JavaScript
# challenges, and writes it into the launcher module:
#
#   launcher/src/main/jniLibs/<abi>/libqjs.so
#
# It is a normal executable renamed to lib*.so so the Android packager places it in the
# native library directory, which is the only directory Android 10+ lets an app exec from.
# YtDlpRuntime passes it to yt-dlp as `--js-runtimes quickjs:<path>`.
#
# QuickJS (quickjs-ng) is MIT licensed.
#
#   ANDROID_NDK_HOME=$HOME/Android/Sdk/ndk/27.0.12077973 scripts/build-quickjs-android.sh
#
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to your NDK path}"

QUICKJS_VERSION="${QUICKJS_VERSION:-v0.10.1}"
API="${API:-24}"
ABIS="${ABIS:-arm64-v8a x86_64}"
BUILD_DIR="${BUILD_DIR:-$ROOT/build/quickjs}"
HOST_TAG="linux-x86_64"
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG"
JNI_DIR="$ROOT/launcher/src/main/jniLibs"

mkdir -p "$BUILD_DIR" "$JNI_DIR"
SRC="$BUILD_DIR/quickjs-ng-$QUICKJS_VERSION"
if [ ! -d "$SRC" ]; then
  curl -fL "https://github.com/quickjs-ng/quickjs/archive/refs/tags/$QUICKJS_VERSION.tar.gz" \
    | tar -xz -C "$BUILD_DIR"
  SRC="$BUILD_DIR/quickjs-$QUICKJS_VERSION"
fi

for ABI in $ABIS; do
  case "$ABI" in
    arm64-v8a) TRIPLE="aarch64-linux-android" ;;
    x86_64)    TRIPLE="x86_64-linux-android" ;;
    *) echo "unsupported ABI: $ABI" >&2; exit 1 ;;
  esac

  CC="$TOOLCHAIN/bin/${TRIPLE}${API}-clang"
  STRIP="$TOOLCHAIN/bin/llvm-strip"
  mkdir -p "$JNI_DIR/$ABI"

  # quickjs-ng ships a plain Makefile. Building qjs directly keeps this script independent
  # of the Makefile's cross-compile variables; the source list is stable across releases.
  "$CC" -O2 -fPIE -pie \
    -D_GNU_SOURCE -DCONFIG_VERSION="\"$QUICKJS_VERSION\"" \
    -Wl,-z,max-page-size=16384 \
    -o "$JNI_DIR/$ABI/libqjs.so" \
    "$SRC"/qjs.c "$SRC"/quickjs.c "$SRC"/libregexp.c "$SRC"/libunicode.c \
    "$SRC"/cutils.c "$SRC"/quickjs-libc.c "$SRC"/libbf.c \
    -I"$SRC" -lm -ldl
  "$STRIP" --strip-unneeded "$JNI_DIR/$ABI/libqjs.so"
  echo "built $ABI"
done

echo
echo "Smoke test on a device or emulator, in an app that ships this file:"
echo "  adb shell \"\$(adb shell pm path <applicationId> | sed 's/package://;s/base.apk//')lib/arm64/libqjs.so -e 'console.log(1+1)'\""
