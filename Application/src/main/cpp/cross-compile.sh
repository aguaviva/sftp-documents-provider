#!/usr/bin/env bash
# Invoked by the native CMake build to cross-compile libgcrypt dependencies.
set -euo pipefail

LIBGPG_ERROR_VERSION=1.40
LIBGCRYPT_VERSION=1.10.3

usage() {
    echo "Usage: $0 --ndk PATH --abi ABI --api LEVEL --build-dir PATH" >&2
}

NDK=""
ABI=""
API=""
BUILD_DIR=""

while (($#)); do
    case "$1" in
        --ndk)
            NDK="${2:-}"
            shift 2
            ;;
        --abi)
            ABI="${2:-}"
            shift 2
            ;;
        --api)
            API="${2:-}"
            shift 2
            ;;
        --build-dir)
            BUILD_DIR="${2:-}"
            shift 2
            ;;
        *)
            usage
            exit 2
            ;;
    esac
done

if [[ -z "$NDK" || -z "$ABI" || -z "$API" || -z "$BUILD_DIR" ]]; then
    usage
    exit 2
fi

if [[ "$API" =~ ^android-([0-9]+)$ ]]; then
    API="${BASH_REMATCH[1]}"
fi

if [[ ! -d "$NDK/toolchains/llvm/prebuilt" ]]; then
    echo "Android NDK not found at: $NDK" >&2
    exit 1
fi
if ! command -v curl >/dev/null || ! command -v make >/dev/null; then
    echo "Building native dependencies requires curl and make." >&2
    exit 1
fi

case "$(uname -s)-$(uname -m)" in
    Linux-x86_64) HOST_TAG=linux-x86_64 ;;
    Darwin-x86_64) HOST_TAG=darwin-x86_64 ;;
    Darwin-arm64) HOST_TAG=darwin-x86_64 ;;
    *)
        echo "Unsupported build host: $(uname -s)-$(uname -m)" >&2
        exit 1
        ;;
esac

TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG"
if [[ ! -d "$TOOLCHAIN" ]]; then
    echo "Android NDK toolchain not found: $TOOLCHAIN" >&2
    exit 1
fi

case "$ABI" in
    arm64-v8a)
        TARGET=aarch64-linux-android
        HOST=aarch64-linux-android
        ;;
    armeabi-v7a)
        TARGET=armv7a-linux-androideabi
        HOST=arm-linux-androideabi
        ;;
    x86)
        TARGET=i686-linux-android
        HOST=i686-linux-android
        ;;
    x86_64)
        TARGET=x86_64-linux-android
        HOST=x86_64-linux-android
        ;;
    *)
        echo "Unsupported Android ABI: $ABI" >&2
        exit 2
        ;;
esac

if ! [[ "$API" =~ ^[0-9]+$ ]] || ((API < 21)); then
    echo "Android API level must be 21 or higher for the configured native ABI." >&2
    exit 2
fi

export AR="$TOOLCHAIN/bin/llvm-ar"
export CC="$TOOLCHAIN/bin/${TARGET}${API}-clang"
export CXX="$TOOLCHAIN/bin/${TARGET}${API}-clang++"
export RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
export STRIP="$TOOLCHAIN/bin/llvm-strip"
export CFLAGS="${CFLAGS:-} -fPIC"
export CXXFLAGS="${CXXFLAGS:-} -fPIC"

if [[ ! -x "$CC" ]]; then
    echo "Android C compiler not found: $CC" >&2
    exit 1
fi

DOWNLOAD_DIR="$BUILD_DIR/downloads"
SOURCE_DIR="$BUILD_DIR/sources"
PREFIX="$BUILD_DIR/install"
mkdir -p "$DOWNLOAD_DIR" "$SOURCE_DIR" "$PREFIX"

download_and_extract() {
    local name="$1"
    local url="$2"
    local archive="$DOWNLOAD_DIR/${name}.tar.gz"

    if [[ ! -f "$archive" ]]; then
        echo "Downloading $name"
        curl --fail --location --retry 3 "$url" --output "$archive.tmp"
        mv "$archive.tmp" "$archive"
    fi

    if [[ ! -d "$SOURCE_DIR/$name" ]]; then
        tar -xzf "$archive" -C "$SOURCE_DIR"
    fi
}

GPG_ERROR_NAME="libgpg-error-$LIBGPG_ERROR_VERSION"
GCRYPT_NAME="libgcrypt-$LIBGCRYPT_VERSION"
download_and_extract "$GPG_ERROR_NAME" \
    "https://gnupg.org/ftp/gcrypt/libgpg-error/$GPG_ERROR_NAME.tar.gz"
download_and_extract "$GCRYPT_NAME" \
    "https://gnupg.org/ftp/gcrypt/libgcrypt/$GCRYPT_NAME.tar.gz"

JOBS="${JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 2)}"

mkdir -p "$BUILD_DIR/build-libgpg-error"
(
    cd "$BUILD_DIR/build-libgpg-error"
    "$SOURCE_DIR/$GPG_ERROR_NAME/configure" \
        --host="$HOST" \
        --prefix="$PREFIX" \
        --enable-static \
        --disable-shared \
        --with-pic
    make -j"$JOBS"
    make install
)

mkdir -p "$BUILD_DIR/build-libgcrypt"
(
    cd "$BUILD_DIR/build-libgcrypt"
    "$SOURCE_DIR/$GCRYPT_NAME/configure" \
        --host="$HOST" \
        --prefix="$PREFIX" \
        --with-libgpg-error-prefix="$PREFIX" \
        --enable-static \
        --disable-shared \
        --with-pic
    make -j"$JOBS"
    make install
)

for output in "$PREFIX/include/gcrypt.h" \
              "$PREFIX/lib/libgcrypt.a" \
              "$PREFIX/lib/libgpg-error.a"; do
    if [[ ! -f "$output" ]]; then
        echo "Expected cross-compiled dependency output missing: $output" >&2
        exit 1
    fi
done

echo "Cross-compiled libgcrypt dependencies installed to $PREFIX"
