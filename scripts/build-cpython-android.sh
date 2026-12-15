#!/usr/bin/env bash
#
# Builds the CPython runtime this library runs yt-dlp with, for every ABI the consuming app
# ships, and writes the results into the launcher module:
#
#   launcher/src/main/jniLibs/<abi>/libpython3.12.so     interpreter library
#   launcher/src/main/jniLibs/<abi>/libpython3_exec.so   the `python` entry point (PIE executable)
#   launcher/src/main/assets/python/lib/python312.zip    standard library
#   launcher/src/main/assets/ytdlp/yt-dlp                official yt-dlp release (zipapp)
#
# Requirements: Android NDK r26 or newer, curl, zip, make, a host python3 (used as the build
# interpreter for the cross build), and roughly 2 GB of disk per ABI.
#
#   ANDROID_NDK_HOME=$HOME/Android/Sdk/ndk/27.0.12077973 scripts/build-cpython-android.sh
#
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to your NDK path}"

PY_VERSION="${PY_VERSION:-3.12.8}"
PY_SERIES="${PY_VERSION%.*}"           # 3.12
PY_ZIP="python${PY_SERIES//./}.zip"    # python312.zip
OPENSSL_VERSION="${OPENSSL_VERSION:-3.0.15}"
YTDLP_VERSION="${YTDLP_VERSION:-latest}"
API="${API:-24}"
ABIS="${ABIS:-arm64-v8a x86_64}"
JOBS="${JOBS:-$(nproc)}"
BUILD_DIR="${BUILD_DIR:-$ROOT/build/cpython}"
HOST_TAG="linux-x86_64"
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG"
JNI_DIR="$ROOT/launcher/src/main/jniLibs"
ASSET_DIR="$ROOT/launcher/src/main/assets"

mkdir -p "$BUILD_DIR" "$JNI_DIR" "$ASSET_DIR/python/lib" "$ASSET_DIR/ytdlp"

# --- sources ---------------------------------------------------------------------------
if [ ! -d "$BUILD_DIR/cpython-$PY_VERSION" ]; then
  curl -fL "https://www.python.org/ftp/python/$PY_VERSION/Python-$PY_VERSION.tgz" \
    | tar -xz -C "$BUILD_DIR"
fi
if [ ! -d "$BUILD_DIR/openssl-$OPENSSL_VERSION" ]; then
  curl -fL "https://www.openssl.org/source/openssl-$OPENSSL_VERSION.tar.gz" \
    | tar -xz -C "$BUILD_DIR"
fi

# --- yt-dlp release --------------------------------------------------------------------
if [ ! -f "$ASSET_DIR/ytdlp/yt-dlp" ] || [ "$YTDLP_VERSION" != "latest" ]; then
  curl -fL -o "$ASSET_DIR/ytdlp/yt-dlp" \
    "https://github.com/yt-dlp/yt-dlp/releases/$YTDLP_VERSION/download/yt-dlp"
  chmod 0644 "$ASSET_DIR/ytdlp/yt-dlp"
fi

for ABI in $ABIS; do
  case "$ABI" in
    arm64-v8a) TRIPLE="aarch64-linux-android"; OPENSSL_TARGET="android-arm64" ;;
    x86_64)    TRIPLE="x86_64-linux-android";  OPENSSL_TARGET="android-x86_64" ;;
    *) echo "unsupported ABI: $ABI" >&2; exit 1 ;;
  esac

  export CC="$TOOLCHAIN/bin/${TRIPLE}${API}-clang"
  export CXX="$TOOLCHAIN/bin/${TRIPLE}${API}-clang++"
  export AR="$TOOLCHAIN/bin/llvm-ar"
  export RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
  export STRIP="$TOOLCHAIN/bin/llvm-strip"
  export NM="$TOOLCHAIN/bin/llvm-nm"
  # 16 KB page alignment is required by Android 15+ devices with 16 KB pages.
  export CFLAGS="-O2 -fPIC -Wl,-z,max-page-size=16384"
  export LDFLAGS="-Wl,-z,max-page-size=16384"

  OPENSSL_PREFIX="$BUILD_DIR/openssl-$ABI"
  PY_PREFIX="$BUILD_DIR/python-$ABI"

  # --- OpenSSL (static): CPython's ssl module is mandatory, yt-dlp speaks HTTPS ---------
  if [ ! -f "$OPENSSL_PREFIX/lib/libssl.a" ]; then
    (
      cd "$BUILD_DIR/openssl-$OPENSSL_VERSION"
      make clean >/dev/null 2>&1 || true
      ./Configure "$OPENSSL_TARGET" no-shared no-tests no-ui-console \
        -D__ANDROID_API__="$API" \
        --prefix="$OPENSSL_PREFIX" \
        --openssldir="$OPENSSL_PREFIX/ssl"
      make -j"$JOBS"
      make install_sw
    )
  fi

  # --- CPython -------------------------------------------------------------------------
  cat > "$BUILD_DIR/android.cfg" <<'CFG'
ac_cv_file__dev_ptmx=yes
ac_cv_file__dev_ptc=no
ac_cv_working_alloca_h=yes
CFG

  (
    cd "$BUILD_DIR/cpython-$PY_VERSION"
    make distclean >/dev/null 2>&1 || true
    CONFIG_SITE="$BUILD_DIR/android.cfg" ./configure \
      --host="$TRIPLE" \
      --build="$(uname -m)-pc-linux-gnu" \
      --prefix="$PY_PREFIX" \
      --enable-shared \
      --disable-ipv6 \
      --without-ensurepip \
      --disable-test-modules \
      --with-openssl="$OPENSSL_PREFIX" \
      --with-build-python="$(command -v python3)"
    make -j"$JOBS"
    make install
  )

  # --- native library directory --------------------------------------------------------
  mkdir -p "$JNI_DIR/$ABI"
  cp -L "$PY_PREFIX/lib/libpython$PY_SERIES.so" "$JNI_DIR/$ABI/libpython3.12.so"
  "$STRIP" --strip-unneeded "$JNI_DIR/$ABI/libpython3.12.so"

  # The `python` executable, shipped as a shared object because Android 10+ refuses to exec
  # anything from the app's data directory. See native/python-launcher/python_main.c.
  "$CC" -O2 -fPIE -pie \
    -o "$JNI_DIR/$ABI/libpython3_exec.so" \
    "$ROOT/native/python-launcher/python_main.c" \
    -I"$PY_PREFIX/include/python$PY_SERIES" \
    -L"$PY_PREFIX/lib" -lpython$PY_SERIES \
    -Wl,-z,max-page-size=16384
  "$STRIP" --strip-unneeded "$JNI_DIR/$ABI/libpython3_exec.so"

  # --- standard library ----------------------------------------------------------------
  # Rebuilt for every ABI because a few modules are architecture specific; the zip is
  # identical across ABIs in practice, so the last one wins.
  rm -f "$ASSET_DIR/python/lib/$PY_ZIP"
  (
    cd "$PY_PREFIX/lib/python$PY_SERIES"
    zip -qr "$ASSET_DIR/python/lib/$PY_ZIP" . \
      -x 'test/*' -x 'idlelib/*' -x 'tkinter/*' -x 'ensurepip/*' \
      -x 'lib2to3/*' -x 'site-packages/*' -x 'config-*/*' -x '__pycache__/*'
  )

  echo "built $ABI"
done

echo
echo "Done. Next:"
echo "  1. bump YtDlpRuntime.ASSET_VERSION if the packaged runtime changed"
echo "  2. scripts/build-quickjs-android.sh"
echo "  3. scripts/build-ffmpeg-lgpl.sh"
echo "  4. assemble the app that consumes this library with its own gradlew"
