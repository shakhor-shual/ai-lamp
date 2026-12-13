#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
ndk=${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/27.0.12077973}
toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
curl -fsSL https://sqlite.org/2025/sqlite-amalgamation-3510000.zip -o "$work/sqlite.zip"
curl -fsSL https://raw.githubusercontent.com/sqlite/sqlite/version-3.51.0/tool/sqlite3_rsync.c -o "$work/rsync.c"
(
    cd "$work"
    sha256sum -c <<'HASHES'
1caf7116f2910600d04473ad69d37ec538fa62fa36adccd37b5e0e43647c98be  sqlite.zip
8e97d8a96cd6f3a023d569d6cded0fc7cf910a1d8ea4f6f67dfd5bb7f4985af8  rsync.c
HASHES
    unzip -q sqlite.zip
)
# The upstream stdio modes report errors on the wire but return zero.
# Propagate the error counter for the Android supervisor.
sed -i -e '/^    originSide(&ctx);$/{n;s/return 0;/return ctx.nErr != 0;/;}' \
       -e '/^    replicaSide(&ctx);$/{n;s/return 0;/return ctx.nErr != 0;/;}' "$work/rsync.c"
amalgamation="$work/sqlite-amalgamation-3510000"
"$toolchain/aarch64-linux-android24-clang" -O2 -DSQLITE_ENABLE_DBPAGE_VTAB \
    -I"$amalgamation" "$work/rsync.c" "$amalgamation/sqlite3.c" \
    -Wl,-z,max-page-size=16384 -lm -ldl -o app/src/main/jniLibs/arm64-v8a/libsqlite_rsync.so
"$toolchain/llvm-strip" app/src/main/jniLibs/arm64-v8a/libsqlite_rsync.so
