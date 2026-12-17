#!/usr/bin/env bash
set -euo pipefail

# Reproducible build script for OpenSSL 3.0.16 + libopus 1.5.2 + libre 4.14.0 + baresip 4.14.0
# linked with our JNI bridge into libsimhub_baresip.so (100% BSD/Apache licensed, zero GPL/libc++_shared).
# Defaults to Android API 28 so baresip's native AAudio driver enables VOICE_COMMUNICATION
# hardware AEC/NS/AGC alongside OpenSL ES fallback.

OPENSSL_VERSION="${OPENSSL_VERSION:-3.0.16}"
OPUS_VERSION="${OPUS_VERSION:-1.5.2}"
RE_VERSION="${RE_VERSION:-4.14.0}"
BARESIP_VERSION="${BARESIP_VERSION:-4.14.0}"
ANDROID_API="${ANDROID_API:-28}"
ABIS="${ABIS:-arm64-v8a}"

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
    -h|--help)
      cat <<'EOF'
Usage: ./scripts/build-baresip-android.sh [--abis "arm64-v8a x86_64"] [--api 28]
Environment variables:
  ANDROID_NDK_ROOT / ANDROID_NDK_HOME  Path to Android NDK (auto-detected under ANDROID_HOME/ndk if unset)
  OPENSSL_VERSION                      Default: 3.0.16
  OPUS_VERSION                         Default: 1.5.2
  RE_VERSION                           Default: 4.14.0
  BARESIP_VERSION                      Default: 4.14.0
  ANDROID_API                          Default: 28 (enables AAudio VOICE_COMMUNICATION presets)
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
WORK_DIR="${WORK_DIR:-$ROOT_DIR/build-baresip}"
SRC_CACHE="$WORK_DIR/downloads"
JNILIBS_DIR="$ROOT_DIR/android/app/src/main/jniLibs"
JNI_SRC="$ROOT_DIR/android/app/src/main/cpp/simhub_baresip_jni.c"
HA1_PATCH="$ROOT_DIR/scripts/patches/re-ha1-digest.patch"
RUST_DSP_DIR="$ROOT_DIR/native/simhub-audio-dsp"
WITH_RUST_DSP="${WITH_RUST_DSP:-1}"
JOBS="$(nproc 2>/dev/null || echo 4)"
export PATH="$HOME/.cargo/bin:$PATH"

if [ -z "${ANDROID_NDK_ROOT:-}" ]; then
  if [ -n "${ANDROID_NDK_HOME:-}" ]; then
    ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"
  elif [ -n "${ANDROID_NDK_LATEST_HOME:-}" ]; then
    ANDROID_NDK_ROOT="$ANDROID_NDK_LATEST_HOME"
  elif [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
    ANDROID_NDK_ROOT="$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
  elif [ -d "$HOME/Android/Sdk/ndk" ]; then
    ANDROID_NDK_ROOT="$(find "$HOME/Android/Sdk/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
  fi
fi

if [ -z "${ANDROID_NDK_ROOT:-}" ] || [ ! -d "$ANDROID_NDK_ROOT" ]; then
  echo "ANDROID_NDK_ROOT not found. Install Android NDK and export ANDROID_NDK_ROOT." >&2
  exit 1
fi
for tool in cmake make curl patch; do
  command -v "$tool" >/dev/null 2>&1 || { echo "$tool is required" >&2; exit 1; }
done

export ANDROID_NDK_ROOT
HOST_TAG="linux-x86_64"
[ "$(uname -s)" = "Darwin" ] && HOST_TAG="darwin-x86_64"
TOOLCHAIN_BIN="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/$HOST_TAG/bin"
SYSROOT_DIR="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/$HOST_TAG/sysroot"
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
RE_TAR="$SRC_CACHE/re-${RE_VERSION}.tar.gz"
BARESIP_TAR="$SRC_CACHE/baresip-${BARESIP_VERSION}.tar.gz"

fetch "https://github.com/openssl/openssl/releases/download/openssl-${OPENSSL_VERSION}/openssl-${OPENSSL_VERSION}.tar.gz" "$OPENSSL_TAR"
fetch "https://github.com/xiph/opus/releases/download/v${OPUS_VERSION}/opus-${OPUS_VERSION}.tar.gz" "$OPUS_TAR"
fetch "https://github.com/baresip/re/archive/refs/tags/v${RE_VERSION}.tar.gz" "$RE_TAR"
fetch "https://github.com/baresip/baresip/archive/refs/tags/v${BARESIP_VERSION}.tar.gz" "$BARESIP_TAR"

build_abi() {
  local abi="$1"
  local ssl_target="" clang_target="" ndk_triple="" rust_target="" rust_env_triple=""
  case "$abi" in
    arm64-v8a)
      ssl_target="android-arm64"
      ndk_triple="aarch64-linux-android"
      clang_target="aarch64-linux-android${ANDROID_API}-clang"
      rust_target="aarch64-linux-android"
      rust_env_triple="AARCH64_LINUX_ANDROID"
      ;;
    x86_64)
      ssl_target="android-x86_64"
      ndk_triple="x86_64-linux-android"
      clang_target="x86_64-linux-android${ANDROID_API}-clang"
      rust_target="x86_64-linux-android"
      rust_env_triple="X86_64_LINUX_ANDROID"
      ;;
    armeabi-v7a)
      ssl_target="android-arm"
      ndk_triple="arm-linux-androideabi"
      clang_target="armv7a-linux-androideabi${ANDROID_API}-clang"
      rust_target="armv7-linux-androideabi"
      rust_env_triple="ARMV7_LINUX_ANDROIDEABI"
      ;;
    *)
      echo "Unsupported ABI: $abi" >&2
      exit 1
      ;;
  esac

  local use_aaudio=0
  local aaudio_lib="$SYSROOT_DIR/usr/lib/$ndk_triple/$ANDROID_API/libaaudio.so"
  if [ "$ANDROID_API" -ge 28 ] && [ -f "$aaudio_lib" ]; then
    use_aaudio=1
  fi

  echo "=== Building OpenSSL ${OPENSSL_VERSION} + libopus ${OPUS_VERSION} + libre ${RE_VERSION} + baresip ${BARESIP_VERSION} for ${abi} (API ${ANDROID_API}, aaudio=${use_aaudio}) ==="
  local abi_dir="$WORK_DIR/$abi"
  local prefix="$abi_dir/out"
  local opus_src="$abi_dir/opus-${OPUS_VERSION}"
  local ssl_src="$abi_dir/openssl-${OPENSSL_VERSION}"
  local re_src="$abi_dir/re-${RE_VERSION}"
  local bs_src="$abi_dir/baresip-${BARESIP_VERSION}"

  mkdir -p "$abi_dir" "$prefix"

  if [ ! -f "$prefix/lib/libopus.a" ]; then
    rm -rf "$opus_src" "$abi_dir/opus-build"
    tar -xzf "$OPUS_TAR" -C "$abi_dir"
    # 1. libopus (static)
    cmake -S "$opus_src" -B "$abi_dir/opus-build" \
      -DCMAKE_TOOLCHAIN_FILE="$NDK_CMAKE_TOOLCHAIN" \
      -DANDROID_ABI="$abi" \
      -DANDROID_PLATFORM="android-${ANDROID_API}" \
      -DBUILD_SHARED_LIBS=OFF \
      -DOPUS_BUILD_TESTING=OFF \
      -DOPUS_BUILD_PROGRAMS=OFF \
      -DOPUS_BUILD_SHARED_LIBRARY=OFF \
      -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
      -DCMAKE_BUILD_TYPE=Release \
      -DCMAKE_INSTALL_PREFIX="$prefix" \
      -DCMAKE_INSTALL_LIBDIR=lib
    cmake --build "$abi_dir/opus-build" -j"$JOBS"
    cmake --install "$abi_dir/opus-build"
  fi

  if [ ! -f "$prefix/lib/libssl.a" ] || [ ! -f "$prefix/lib/libcrypto.a" ]; then
    rm -rf "$ssl_src"
    tar -xzf "$OPENSSL_TAR" -C "$abi_dir"
    # 2. OpenSSL (static)
    pushd "$ssl_src" >/dev/null
    ./Configure "$ssl_target" \
      "-D__ANDROID_API__=${ANDROID_API}" \
      no-shared no-tests \
      --prefix="$prefix" --libdir=lib
    make -j"$JOBS"
    make install_sw
    popd >/dev/null
  fi

  if [ ! -f "$prefix/lib/libre.a" ]; then
    rm -rf "$re_src" "$abi_dir/re-build"
    tar -xzf "$RE_TAR" -C "$abi_dir"
    # Apply BSD-3-Clause precomputed HA1 Digest patch to libre.
    patch -d "$re_src" -p1 < "$HA1_PATCH"
    # 3. libre (static, with librem audio/resampling/codec helpers)
    cmake -S "$re_src" -B "$abi_dir/re-build" \
      -DCMAKE_TOOLCHAIN_FILE="$NDK_CMAKE_TOOLCHAIN" \
      -DANDROID_ABI="$abi" \
      -DANDROID_PLATFORM="android-${ANDROID_API}" \
      -DCMAKE_BUILD_TYPE=Release \
      -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
      -DCMAKE_PREFIX_PATH="$prefix" \
      -DOPENSSL_ROOT_DIR="$prefix" \
      -DOPENSSL_INCLUDE_DIR="$prefix/include" \
      -DOPENSSL_SSL_LIBRARY="$prefix/lib/libssl.a" \
      -DOPENSSL_CRYPTO_LIBRARY="$prefix/lib/libcrypto.a" \
      -DUSE_OPENSSL=ON \
      -DUSE_ZLIB=OFF \
      -DUSE_REM=ON \
      -DUSE_BFCP=OFF \
      -DUSE_PCP=OFF \
      -DUSE_RTMP=OFF \
      -DLIBRE_BUILD_SHARED=OFF \
      -DLIBRE_BUILD_STATIC=ON \
      -DCMAKE_INSTALL_PREFIX="$prefix" \
      -DCMAKE_INSTALL_LIBDIR=lib
    cmake --build "$abi_dir/re-build" -j"$JOBS"
    cmake --install "$abi_dir/re-build"
  fi

  local baresip_modules="account;auconv;auresamp;g711;ice;opensles;opus;srtp;stun;turn;uuid"
  local aaudio_cmake_args=()
  local aaudio_link_args=()
  if [ "$use_aaudio" -eq 1 ]; then
    baresip_modules="account;aaudio;auconv;auresamp;g711;ice;opensles;opus;srtp;stun;turn;uuid"
    aaudio_cmake_args=(
      -DAAUDIO_INCLUDE_DIR="$SYSROOT_DIR/usr/include"
      -DAAUDIO_LIBRARY="$aaudio_lib"
    )
    aaudio_link_args=(-laaudio)
  fi

  if [ ! -f "$abi_dir/baresip-build/libbaresip.a" ]; then
    rm -rf "$bs_src" "$abi_dir/baresip-build"
    tar -xzf "$BARESIP_TAR" -C "$abi_dir"
  fi

  # Apply on an existing source tree as well as on first extraction. Never
  # link a cached libbaresip.a built before the route-change fix.
  if [ "$use_aaudio" -eq 1 ]; then
    local session_patch="$ROOT_DIR/scripts/patches/baresip-aaudio-session.patch"
    if ! patch -f --dry-run -R -d "$bs_src" -p1 < "$session_patch" >/dev/null 2>&1; then
      patch --batch --forward -d "$bs_src" -p1 < "$session_patch"
    fi
  fi
  if [ ! -f "$abi_dir/baresip-build/libbaresip.a" ]; then
    # 4. baresip (static, with required Android voice/security modules)
    cmake -S "$bs_src" -B "$abi_dir/baresip-build" \
      -DCMAKE_TOOLCHAIN_FILE="$NDK_CMAKE_TOOLCHAIN" \
      -DANDROID_ABI="$abi" \
      -DANDROID_PLATFORM="android-${ANDROID_API}" \
      -DCMAKE_BUILD_TYPE=Release \
      -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
      -DCMAKE_FIND_ROOT_PATH="$prefix" \
      -DCMAKE_PREFIX_PATH="$prefix" \
      -DSTATIC=ON \
      -DRE_INCLUDE_DIR="$prefix/include/re" \
      -DRE_LIBRARY="$prefix/lib/libre.a" \
      -Dre_DIR="$prefix/lib/cmake/re" \
      -DOPENSSL_ROOT_DIR="$prefix" \
      -DOPENSSL_INCLUDE_DIR="$prefix/include" \
      -DOPENSSL_SSL_LIBRARY="$prefix/lib/libssl.a" \
      -DOPENSSL_CRYPTO_LIBRARY="$prefix/lib/libcrypto.a" \
      -DOPUS_HINTS="$prefix" \
      -DOPUS_INCLUDE_DIR="$prefix/include" \
      -DOPUS_LIBRARY="$prefix/lib/libopus.a" \
      -DOPENSLES_INCLUDE_DIR="$SYSROOT_DIR/usr/include" \
      -DOPENSLES_LIBRARY="$SYSROOT_DIR/usr/lib/$ndk_triple/$ANDROID_API/libOpenSLES.so" \
      "${aaudio_cmake_args[@]}" \
      -DMODULES="$baresip_modules" \
      -DCMAKE_INSTALL_PREFIX="$prefix" \
      -DCMAKE_INSTALL_LIBDIR=lib
  fi
  cmake --build "$abi_dir/baresip-build" --target baresip -j"$JOBS"

  if [ "$use_aaudio" -eq 1 ]; then
    # Verify the compiled driver, including cached builds. Each recorder start
    # must publish its Android session so route changes can rebind AEC/NS.
    local recorder="$abi_dir/baresip-build/modules/aaudio/CMakeFiles/aaudio.dir/recorder.c.o"
    if ! "$TOOLCHAIN_BIN/llvm-objdump" -r "$recorder" | awk '
      /AAudioStream_requestStart/ { starts++ }
      /module_event/ { notifications++ }
      END { exit !(starts > 0 && notifications == starts) }
    '; then
      echo "AAudio recorder session notification missing on start or restart" >&2
      exit 1
    fi
  fi

  cp "$abi_dir/baresip-build/libbaresip.a" "$prefix/lib/libbaresip.a"
  cp "$bs_src/include/baresip.h" "$prefix/include/baresip.h"

  # 4b. Optional pure-Rust TX audio DSP staticlib (80 Hz HPF + RNNoise neural denoiser)
  local rust_dsp_cflags=()
  local rust_dsp_libs=()
  if [ "$WITH_RUST_DSP" = "1" ] && [ -f "$RUST_DSP_DIR/Cargo.toml" ]; then
    command -v cargo >/dev/null 2>&1 || { echo "cargo is required when WITH_RUST_DSP=1 (set WITH_RUST_DSP=0 to skip)" >&2; exit 1; }
    echo "=== Building Rust audio DSP (nnnoiseless RNNoise + HPF) for ${rust_target} ==="
    local cargo_target_dir="$WORK_DIR/cargo-target"
    (
      cd "$RUST_DSP_DIR"
      env \
        "CARGO_TARGET_${rust_env_triple}_LINKER=$TOOLCHAIN_BIN/$clang_target" \
        "CARGO_TARGET_${rust_env_triple}_AR=$TOOLCHAIN_BIN/llvm-ar" \
        CARGO_TARGET_DIR="$cargo_target_dir" \
        cargo build --release --target "$rust_target"
    )
    local rust_lib="$cargo_target_dir/$rust_target/release/libsimhub_audio_dsp.a"
    if [ ! -f "$rust_lib" ]; then
      echo "Expected Rust DSP static library not found at $rust_lib" >&2
      exit 1
    fi
    cp "$rust_lib" "$prefix/lib/libsimhub_audio_dsp.a"
    rust_dsp_cflags=(-DSIMHUB_HAS_RUST_DSP)
    rust_dsp_libs=("$prefix/lib/libsimhub_audio_dsp.a")
  fi

  # 5. Compile JNI bridge + link single self-contained libsimhub_baresip.so
  mkdir -p "$JNILIBS_DIR/$abi"
  local out_so="$JNILIBS_DIR/$abi/libsimhub_baresip.so"
  "$TOOLCHAIN_BIN/$clang_target" \
    -shared -fPIC -O2 -Wall -Wextra \
    -DSTATIC \
    "${rust_dsp_cflags[@]}" \
    -I"$prefix/include" \
    -I"$prefix/include/re" \
    "$JNI_SRC" \
    -Wl,--whole-archive "$prefix/lib/libbaresip.a" -Wl,--no-whole-archive \
    "${rust_dsp_libs[@]}" \
    "$prefix/lib/libre.a" \
    "$prefix/lib/libopus.a" \
    "$prefix/lib/libssl.a" \
    "$prefix/lib/libcrypto.a" \
    "${aaudio_link_args[@]}" \
    -lOpenSLES -lz -llog -lm -ldl \
    -Wl,--no-undefined \
    -Wl,-z,max-page-size=16384 \
    -Wl,--gc-sections \
    -o "$out_so"
  "$TOOLCHAIN_BIN/llvm-strip" --strip-unneeded "$out_so"

  if ! grep -aFq "srtp-mand" "$out_so" || ! grep -aFq "opensles" "$out_so" || ! grep -aFq "opus" "$out_so"; then
    echo "Built libsimhub_baresip.so for $abi is missing expected modules!" >&2
    exit 1
  fi
  if [ "$use_aaudio" -eq 1 ] && ! grep -aFq "aaudio" "$out_so"; then
    echo "Built libsimhub_baresip.so for $abi is missing aaudio module!" >&2
    exit 1
  fi
  if [ "${#rust_dsp_libs[@]}" -gt 0 ] && ! grep -aFq "simhub_dsp" "$out_so"; then
    echo "Built libsimhub_baresip.so for $abi is missing simhub_dsp Rust aufilt!" >&2
    exit 1
  fi
  ls -lh "$out_so"
}

for abi in $ABIS; do
  build_abi "$abi"
done

echo "Done! Built baresip native libraries:"
find "$JNILIBS_DIR" -name 'libsimhub_baresip.so' -exec ls -lh {} +
