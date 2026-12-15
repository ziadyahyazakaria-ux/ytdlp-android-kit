#!/usr/bin/env bash
#
# Builds an LGPL-only FFmpeg for Android and writes it into the launcher module:
#
#   launcher/src/main/jniLibs/<abi>/libffmpeg.so    the ffmpeg CLI
#   launcher/src/main/jniLibs/<abi>/libffprobe.so   the ffprobe CLI
#
# Why this shape:
#  * GPL components (x264, x265, and anything else that flips --enable-gpl) are switched off,
#    so the build is LGPL-2.1-or-later and the app can stay closed source.
#  * The binaries are static. Android 10+ refuses to exec files from the app's data
#    directory and refuses to load libraries from it, so a single self-contained executable
#    in the native library directory is the only packaging that works. That is also why the
#    files are named lib*.so: it is how the Android packager puts them in nativeLibraryDir.
#  * LGPL-2.1 section 6 asks for the means to relink against a modified FFmpeg. This script
#    archives the object files it built (build/ffmpeg-<abi>-objects.tar.gz) so you can ship
#    that archive alongside the app, together with the FFmpeg sources this script pins.
#
# What the app needs from this build:
#  * stream copy and remux (mpegts/mp4/webm/matroska)      - always available
#  * aac encoding (native encoder)                          - always available
#  * mp3 encoding via libmp3lame (LGPL-2.1)                 - --enable-libmp3lame
#  * opus encoding via libopus (BSD)                        - --enable-libopus
#
#   ANDROID_NDK_HOME=$HOME/Android/Sdk/ndk/27.0.12077973 scripts/build-ffmpeg-lgpl.sh
#
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to your NDK path}"

FFMPEG_VERSION="${FFMPEG_VERSION:-7.1}"
LAME_VERSION="${LAME_VERSION:-3.100}"
OPUS_VERSION="${OPUS_VERSION:-1.5.2}"
API="${API:-24}"
ABIS="${ABIS:-arm64-v8a x86_64}"
JOBS="${JOBS:-$(nproc)}"
BUILD_DIR="${BUILD_DIR:-$ROOT/build/ffmpeg}"
HOST_TAG="linux-x86_64"
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG"
JNI_DIR="$ROOT/launcher/src/main/jniLibs"

mkdir -p "$BUILD_DIR" "$JNI_DIR"

fetch() { # url dest-dir expected-name
  local url="$1" dir="$2" name="$3"
  [ -d "$dir" ] && return 0
  curl -fL "$url" | tar -xz -C "$BUILD_DIR"
  [ -d "$dir" ] || { echo "expected $name at $dir" >&2; exit 1; }
}

fetch "https://ffmpeg.org/releases/ffmpeg-$FFMPEG_VERSION.tar.xz" "$BUILD_DIR/ffmpeg-$FFMPEG_VERSION" ffmpeg
fetch "https://downloads.sourceforge.net/project/lame/lame/$LAME_VERSION/lame-$LAME_VERSION.tar.gz" "$BUILD_DIR/lame-$LAME_VERSION" lame
fetch "https://downloads.xiph.org/releases/opus/opus-$OPUS_VERSION.tar.gz" "$BUILD_DIR/opus-$OPUS_VERSION" opus

for ABI in $ABIS; do
  case "$ABI" in
    arm64-v8a) TRIPLE="aarch64-linux-android"; FF_ARCH="aarch64"; FF_CPU="armv8-a" ;;
    x86_64)    TRIPLE="x86_64-linux-android";  FF_ARCH="x86_64";  FF_CPU="x86-64" ;;
    *) echo "unsupported ABI: $ABI" >&2; exit 1 ;;
  esac

  export CC="$TOOLCHAIN/bin/${TRIPLE}${API}-clang"
  export CXX="$TOOLCHAIN/bin/${TRIPLE}${API}-clang++"
  export AR="$TOOLCHAIN/bin/llvm-ar"
  export RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
  export STRIP="$TOOLCHAIN/bin/llvm-strip"
  export NM="$TOOLCHAIN/bin/llvm-nm"
  SYSROOT="$TOOLCHAIN/sysroot"
  COMMON_FLAGS="-O2 -fPIC -D__ANDROID_API__=$API -Wl,-z,max-page-size=16384"

  LAME_PREFIX="$BUILD_DIR/lame-$ABI"
  OPUS_PREFIX="$BUILD_DIR/opus-$ABI"

  # --- LAME (LGPL-2.1): mp3 encoding ---------------------------------------------------
  if [ ! -f "$LAME_PREFIX/lib/libmp3lame.a" ]; then
    (
      cd "$BUILD_DIR/lame-$LAME_VERSION"
      make distclean >/dev/null 2>&1 || true
      ./configure --host="$TRIPLE" --prefix="$LAME_PREFIX" \
        --disable-shared --enable-static --disable-frontend --disable-decoder \
        CFLAGS="$COMMON_FLAGS" LDFLAGS="-Wl,-z,max-page-size=16384"
      make -j"$JOBS"
      make install
    )
  fi

  # --- libopus (BSD): opus encoding ----------------------------------------------------
  if [ ! -f "$OPUS_PREFIX/lib/libopus.a" ]; then
    (
      cd "$BUILD_DIR/opus-$OPUS_VERSION"
      make distclean >/dev/null 2>&1 || true
      ./configure --host="$TRIPLE" --prefix="$OPUS_PREFIX" \
        --disable-shared --enable-static --disable-doc --disable-extra-programs \
        CFLAGS="$COMMON_FLAGS" LDFLAGS="-Wl,-z,max-page-size=16384"
      make -j"$JOBS"
      make install
    )
  fi

  # --- FFmpeg, LGPL only, static -------------------------------------------------------
  (
    cd "$BUILD_DIR/ffmpeg-$FFMPEG_VERSION"
    make distclean >/dev/null 2>&1 || true
    ./configure \
      --target-os=android \
      --arch="$FF_ARCH" \
      --cpu="$FF_CPU" \
      --enable-cross-compile \
      --sysroot="$SYSROOT" \
      --cc="$CC" --cxx="$CXX" --ar="$AR" --ranlib="$RANLIB" --strip="$STRIP" --nm="$NM" \
      --prefix="$BUILD_DIR/ffmpeg-$ABI" \
      --enable-static --disable-shared \
      --disable-gpl --disable-nonfree --disable-version3 \
      --disable-doc --disable-debug --disable-symver \
      --enable-small \
      --enable-libmp3lame --enable-libopus \
      --extra-cflags="$COMMON_FLAGS -I$LAME_PREFIX/include -I$OPUS_PREFIX/include" \
      --extra-ldflags="-static -pie -Wl,-z,max-page-size=16384 -L$LAME_PREFIX/lib -L$OPUS_PREFIX/lib" \
      --extra-libs="-lmp3lame -lopus -lm"
    make -j"$JOBS"
    make install

    # Keep the object files: LGPL-2.1 section 6 relink material.
    tar -czf "$BUILD_DIR/ffmpeg-$ABI-objects.tar.gz" \
      $(find . -name '*.o' -newer configure 2>/dev/null) 2>/dev/null || true
  )

  mkdir -p "$JNI_DIR/$ABI"
  cp "$BUILD_DIR/ffmpeg-$ABI/bin/ffmpeg" "$JNI_DIR/$ABI/libffmpeg.so"
  cp "$BUILD_DIR/ffmpeg-$ABI/bin/ffprobe" "$JNI_DIR/$ABI/libffprobe.so"
  "$STRIP" --strip-unneeded "$JNI_DIR/$ABI/libffmpeg.so" "$JNI_DIR/$ABI/libffprobe.so"
  chmod 0755 "$JNI_DIR/$ABI/libffmpeg.so" "$JNI_DIR/$ABI/libffprobe.so"

  echo "built $ABI"
done

echo
echo "Verify no GPL component slipped in:"
echo "  for abi in $ABIS; do launcher/src/main/jniLibs/\$abi/libffmpeg.so -hide_banner -buildconf | grep -E 'enable-(gpl|nonfree)'; done"
echo "(both must print nothing; '--disable-gpl' shows up as no 'enable-gpl' flag)"
