#!/usr/bin/env bash
set -euo pipefail

# Reproducible build script for OpenSSL 3.0.16 + libopus 1.5.2 + PJSIP 2.17 (libpjsua2.so) on Android.
# Satisfies GPL corresponding-source obligations without checking large upstream archives into Git.

OPENSSL_VERSION="${OPENSSL_VERSION:-3.0.16}"
OPUS_VERSION="${OPUS_VERSION:-1.5.2}"
PJSIP_VERSION="${PJSIP_VERSION:-2.17}"
ANDROID_API="${ANDROID_API:-24}"
ABIS="${ABIS:-arm64-v8a}"
SYNC_JAVA=0

while [ $# -gt 0 ]; do
  case "$1" in
    --abis)
      ABIS="$2"
      shift 2
      ;;
    --api)
      ANDROID_API="$2"
      shift 2
      ;;
    --sync-java)
      SYNC_JAVA=1
      shift
      ;;
    -h|--help)
      cat <<'EOF'
Usage: ./scripts/build-pjsip-android.sh [--abis "arm64-v8a x86_64"] [--api 24] [--sync-java]
Environment variables:
  ANDROID_NDK_ROOT / ANDROID_NDK_HOME  Path to Android NDK (auto-detected under ANDROID_HOME/ndk if unset)
  OPENSSL_VERSION                      Default: 3.0.16
  OPUS_VERSION                         Default: 1.5.2
  PJSIP_VERSION                        Default: 2.17
EOF
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK_DIR="${WORK_DIR:-$ROOT_DIR/build-pjsip}"
SRC_CACHE="$WORK_DIR/downloads"
JNILIBS_DIR="$ROOT_DIR/android/app/src/main/jniLibs"
JAVA_DIR="$ROOT_DIR/android/app/src/main/java/org/pjsip/pjsua2"
JOBS="$(nproc 2>/dev/null || echo 4)"

if [ -z "${ANDROID_NDK_ROOT:-}" ]; then
  if [ -n "${ANDROID_NDK_HOME:-}" ]; then
    ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"
  elif [ -n "${ANDROID_NDK_LATEST_HOME:-}" ]; then
    ANDROID_NDK_ROOT="$ANDROID_NDK_LATEST_HOME"
  elif [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
    ANDROID_NDK_ROOT="$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
  fi
fi

if [ -z "${ANDROID_NDK_ROOT:-}" ] || [ ! -d "$ANDROID_NDK_ROOT" ]; then
  echo "ANDROID_NDK_ROOT not found. Install Android NDK and export ANDROID_NDK_ROOT." >&2
  exit 1
fi
for tool in swig java cmake make curl; do
  command -v "$tool" >/dev/null 2>&1 || { echo "$tool is required" >&2; exit 1; }
done

export ANDROID_NDK_ROOT
HOST_TAG="linux-x86_64"
[ "$(uname -s)" = "Darwin" ] && HOST_TAG="darwin-x86_64"
TOOLCHAIN_BIN="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/$HOST_TAG/bin"
SYSROOT_LIB="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/$HOST_TAG/sysroot/usr/lib"
NDK_CMAKE_TOOLCHAIN="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake"
export PATH="$TOOLCHAIN_BIN:$PATH"

mkdir -p "$SRC_CACHE" "$JNILIBS_DIR"

fetch() {
  local url="$1" dest="$2"
  if [ ! -f "$dest" ]; then
    echo "Downloading $url ..."
    curl -fsSL --retry 3 -o "$dest.tmp" "$url"
    mv "$dest.tmp" "$dest"
  fi
}

OPENSSL_TAR="$SRC_CACHE/openssl-${OPENSSL_VERSION}.tar.gz"
OPUS_TAR="$SRC_CACHE/opus-${OPUS_VERSION}.tar.gz"
PJSIP_TAR="$SRC_CACHE/pjproject-${PJSIP_VERSION}.tar.gz"
fetch "https://github.com/openssl/openssl/releases/download/openssl-${OPENSSL_VERSION}/openssl-${OPENSSL_VERSION}.tar.gz" "$OPENSSL_TAR"
fetch "https://github.com/xiph/opus/releases/download/v${OPUS_VERSION}/opus-${OPUS_VERSION}.tar.gz" "$OPUS_TAR"
fetch "https://github.com/pjsip/pjproject/archive/refs/tags/${PJSIP_VERSION}.tar.gz" "$PJSIP_TAR"

build_abi() {
  local abi="$1"
  local ssl_target="" ndk_triple=""
  case "$abi" in
    arm64-v8a)
      ssl_target="android-arm64"
      ndk_triple="aarch64-linux-android"
      ;;
    x86_64)
      ssl_target="android-x86_64"
      ndk_triple="x86_64-linux-android"
      ;;
    armeabi-v7a)
      ssl_target="android-arm"
      ndk_triple="arm-linux-androideabi"
      ;;
    *)
      echo "Unsupported ABI: $abi" >&2
      exit 1
      ;;
  esac

  echo "=== Building libopus ${OPUS_VERSION} + OpenSSL ${OPENSSL_VERSION} + PJSIP ${PJSIP_VERSION} for ${abi} (API ${ANDROID_API}) ==="
  local abi_dir="$WORK_DIR/$abi"
  local opus_src="$abi_dir/opus-${OPUS_VERSION}"
  local opus_build="$abi_dir/opus-build"
  local opus_prefix="$abi_dir/opus-out"
  local ssl_src="$abi_dir/openssl-${OPENSSL_VERSION}"
  local ssl_prefix="$abi_dir/openssl-out"
  local pj_src="$abi_dir/pjproject-${PJSIP_VERSION}"

  rm -rf "$abi_dir"
  mkdir -p "$abi_dir"
  tar -xzf "$OPUS_TAR" -C "$abi_dir"
  tar -xzf "$OPENSSL_TAR" -C "$abi_dir"
  tar -xzf "$PJSIP_TAR" -C "$abi_dir"

  cmake -S "$opus_src" -B "$opus_build" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK_CMAKE_TOOLCHAIN" \
    -DANDROID_ABI="$abi" \
    -DANDROID_PLATFORM="android-${ANDROID_API}" \
    -DBUILD_SHARED_LIBS=OFF \
    -DOPUS_BUILD_TESTING=OFF \
    -DOPUS_BUILD_PROGRAMS=OFF \
    -DOPUS_BUILD_SHARED_LIBRARY=OFF \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_INSTALL_PREFIX="$opus_prefix" \
    -DCMAKE_INSTALL_LIBDIR=lib
  cmake --build "$opus_build" -j"$JOBS"
  cmake --install "$opus_build"

  pushd "$ssl_src" >/dev/null
  ./Configure "$ssl_target" \
    "-D__ANDROID_API__=${ANDROID_API}" \
    no-shared no-tests \
    --prefix="$ssl_prefix" --libdir=lib
  make -j"$JOBS"
  make install_sw
  popd >/dev/null

  cat > "$pj_src/pjlib/include/pj/config_site.h" <<'EOF'
#define PJ_CONFIG_ANDROID 1
#define PJ_HAS_SSL_SOCK 1
#define PJMEDIA_HAS_SRTP 1
#define PJMEDIA_HAS_VIDEO 0
#define PJMEDIA_HAS_OPUS_CODEC 1
#define PJSIP_MAX_PKT_LEN 8192
#include <pj/config_site_sample.h>
#undef PJSUA_MAX_ACC
#define PJSUA_MAX_ACC 128
#undef PJ_IOQUEUE_MAX_HANDLES
#define PJ_IOQUEUE_MAX_HANDLES 256
EOF

  pushd "$pj_src" >/dev/null
  LDFLAGS="-Wl,-z,max-page-size=16384" \
    TARGET_ABI="$abi" \
    APP_PLATFORM="android-${ANDROID_API}" \
    ./configure-android --use-ndk-cflags --with-ssl="$ssl_prefix" --with-opus="$opus_prefix"
  make dep -j"$JOBS"
  make -j"$JOBS"
  make -C pjsip-apps/src/swig/java

  local built_so
  built_so="$(find pjsip-apps/src/swig/java -name 'libpjsua2.so' | head -n 1)"
  if [ -z "$built_so" ]; then
    echo "Failed to locate built libpjsua2.so for $abi" >&2
    exit 1
  fi
  if ! grep -aFq "useinbandfec" "$built_so" || ! grep -aFq "Initialize Opus encoder" "$built_so"; then
    echo "Built libpjsua2.so for $abi is missing libopus support!" >&2
    exit 1
  fi
  mkdir -p "$JNILIBS_DIR/$abi"
  cp "$built_so" "$JNILIBS_DIR/$abi/libpjsua2.so"
  cp "$SYSROOT_LIB/$ndk_triple/libc++_shared.so" "$JNILIBS_DIR/$abi/libc++_shared.so"

  if [ "$SYNC_JAVA" = "1" ]; then
    local endpoint_java generated_java
    endpoint_java="$(find pjsip-apps/src/swig/java -type f -path '*/org/pjsip/pjsua2/Endpoint.java' | head -n 1)"
    if [ -z "$endpoint_java" ]; then
      echo "Failed to locate generated SWIG Java sources (Endpoint.java) under pjsip-apps/src/swig/java" >&2
      exit 1
    fi
    generated_java="$(dirname "$endpoint_java")"
    rm -rf "$JAVA_DIR"
    mkdir -p "$JAVA_DIR"
    cp "$generated_java"/*.java "$JAVA_DIR/"
  fi
  popd >/dev/null
}

for abi in $ABIS; do
  build_abi "$abi"
done

echo "Done! Installed native libraries:"
find "$JNILIBS_DIR" -name '*.so' -exec ls -lh {} +
