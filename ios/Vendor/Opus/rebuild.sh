#!/usr/bin/env bash
set -euo pipefail

vendor=$(cd -- "$(dirname -- "$0")" && pwd)
source=$(cd -- "${1:?Pass the extracted libopus 1.5.2 source directory}" && pwd)
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT

compile() (
    local arch=$1 sdk=$2 target=$3 host=$4
    local clang sdk_path
    clang=$(xcrun --sdk "$sdk" --find clang)
    sdk_path=$(xcrun --sdk "$sdk" --show-sdk-path)
    mkdir "$scratch/$sdk-$arch"
    cd "$scratch/$sdk-$arch"
    CC="$clang --target=$target -isysroot \"$sdk_path\"" \
      AR="$(xcrun --find ar)" RANLIB="$(xcrun --find ranlib)" CFLAGS="-O2 -g0" \
      ac_cv_func_lrint=yes ac_cv_func_lrintf=yes "$source/configure" --host="$host" \
      --disable-dependency-tracking --disable-shared --enable-static --disable-extra-programs --disable-doc --disable-intrinsics
    make -j"$(sysctl -n hw.ncpu)"
    cp .libs/libopus.a "$scratch/$sdk-$arch.a"
)

compile arm64 iphoneos arm64-apple-ios16.0 aarch64-apple-darwin
compile arm64 iphonesimulator arm64-apple-ios16.0-simulator aarch64-apple-darwin
compile x86_64 iphonesimulator x86_64-apple-ios16.0-simulator x86_64-apple-darwin

cp "$scratch/iphoneos-arm64.a" "$vendor/iphoneos/libopus.a"
xcrun lipo -create "$scratch/iphonesimulator-arm64.a" "$scratch/iphonesimulator-x86_64.a" \
    -output "$vendor/iphonesimulator/libopus.a"
