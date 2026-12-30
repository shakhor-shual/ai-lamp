#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 3 || $# -gt 4 ]]; then
    echo "Usage: $0 ANDROID_NDK_DIR OPENSSL_INCLUDE_DIR EXISTING_CHAQUOPY_APK [arm64-v8a|armeabi-v7a]" >&2
    exit 2
fi

abi=${4:-arm64-v8a}
case "$abi" in
    arm64-v8a|armeabi-v7a) ;;
    *) echo "Unsupported ABI: $abi" >&2; exit 2 ;;
esac

ndk=$(realpath "$1")
headers=$(realpath "$2")
apk=$(realpath "$3")
root=$(cd "$(dirname "$0")/.." && pwd)
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT

for library in ssl crypto; do
    unzip -p "$apk" "lib/$abi/lib${library}_python.so" > "$scratch/lib${library}_python.so"
done

cmake -S "$root/third_party/softether/cpp" -B "$scratch/build" \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-24 -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    -DCMAKE_BUILD_TYPE=Release -DOPENSSL_INCLUDE_DIR="$headers" \
    -DCHAQUOPY_SSL_DIR="$scratch"
cmake --build "$scratch/build" --target softether --parallel

mkdir -p "$root/app/src/main/jniLibs/$abi"
"$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" --strip-unneeded \
    -o "$root/app/src/main/jniLibs/$abi/libsoftether.so" "$scratch/build/libsoftether.so"
