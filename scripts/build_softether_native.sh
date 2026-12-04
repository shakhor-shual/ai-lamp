#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 3 ]]; then
    echo "Usage: $0 ANDROID_NDK_DIR OPENSSL_INCLUDE_DIR EXISTING_CHAQUOPY_APK" >&2
    exit 2
fi

ndk=$(realpath "$1")
headers=$(realpath "$2")
apk=$(realpath "$3")
root=$(cd "$(dirname "$0")/.." && pwd)
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT

for library in ssl crypto; do
    unzip -p "$apk" "lib/arm64-v8a/lib${library}_python.so" > "$scratch/lib${library}_python.so"
done

cmake -S "$root/third_party/softether/cpp" -B "$scratch/build" \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    -DCMAKE_BUILD_TYPE=Release -DOPENSSL_INCLUDE_DIR="$headers" \
    -DCHAQUOPY_SSL_DIR="$scratch"
cmake --build "$scratch/build" --target softether --parallel

"$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" --strip-unneeded \
    -o "$root/app/src/main/jniLibs/arm64-v8a/libsoftether.so" "$scratch/build/libsoftether.so"
