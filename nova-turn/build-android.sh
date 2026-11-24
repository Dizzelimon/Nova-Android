#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Android NDK}"
case "$(uname -s)" in
  Linux) host=linux-x86_64 ;;
  Darwin) host=darwin-x86_64 ;;
  *) echo "Use Linux or macOS" >&2; exit 1 ;;
esac
build() {
  local abi="$1" arch="$2" triple="$3"
  local target="../app/src/main/jniLibs/$abi/libnovaturn.so"
  mkdir -p "$(dirname "$target")"
  CC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$host/bin/${triple}24-clang" \
    GOOS=android GOARCH="$arch" GOARM=7 CGO_ENABLED=1 go build -trimpath -buildvcs=false \
    -ldflags='-s -w -checklinkname=0 -buildid= -extldflags=-Wl,-z,max-page-size=16384' -o "$target" ./cmd/turn-android
}
build arm64-v8a arm64 aarch64-linux-android
build armeabi-v7a arm armv7a-linux-androideabi
