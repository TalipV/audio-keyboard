#!/usr/bin/env bash
# Builds libtinyasr_jni.so, speech recognition on the phone, from TinyASR's source (GPL-3.0-or-later) at a pinned
# commit and native/tinyasr_jni.c. Needs Rust 1.85 or newer.
#   tools/build_tinyasr.sh android   app/src/main/jniLibs/arm64-v8a, packaged into the APK (needs ANDROID_NDK_HOME)
#   tools/build_tinyasr.sh host      native/build/host, for ./gradlew :engine:test -Ptinyasr on Linux (needs JAVA_HOME)
# Without the library the app builds and runs, only without the rows under Settings → AI service → On this phone.
set -euo pipefail
cd "$(dirname "$0")/.."
COMMIT=39021c5372df3d311c9968583c60331e03ab097b # the same as TinyAsr.COMMIT, where the models come from
SRC=native/build/tinyasr

if [ "$(git -C "$SRC" rev-parse HEAD 2>/dev/null || true)" != "$COMMIT" ]; then
  rm -rf "$SRC"
  git init -q "$SRC"
  git -C "$SRC" remote add origin https://github.com/dkaraush/tinyasr.git
  git -C "$SRC" sparse-checkout set --no-cone /src/ /include/ /Cargo.toml /LICENSE /README.md # not the 1.3 GB of models
  git -C "$SRC" fetch -q --depth 1 --filter=blob:none origin "$COMMIT"
  git -C "$SRC" checkout -q FETCH_HEAD
fi

build() { # <rust target>
  cargo build --release --features c-api --target "$1" --manifest-path "$SRC/Cargo.toml"
  LIB="$SRC/target/$1/release/libtinyasr.a"
}
FLAGS=(-shared -fPIC -O2 -Wall -I "$SRC/include" native/tinyasr_jni.c)
LINK=(-lm -ldl -Wl,--exclude-libs,ALL -Wl,--gc-sections -Wl,--no-undefined -s)

case "${1:-}" in
  android)
    rustup target add aarch64-linux-android
    build aarch64-linux-android
    OUT=app/src/main/jniLibs/arm64-v8a
    mkdir -p "$OUT"
    # Android 15+ phones may use 16 KB memory pages.
    "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android29-clang \
      "${FLAGS[@]}" "$LIB" "${LINK[@]}" -Wl,-z,max-page-size=16384 -o "$OUT/libtinyasr_jni.so"
    ;;
  host)
    build x86_64-unknown-linux-gnu
    OUT=native/build/host
    mkdir -p "$OUT"
    gcc -I "$JAVA_HOME/include" -I "$JAVA_HOME/include/linux" "${FLAGS[@]}" "$LIB" "${LINK[@]}" -lpthread -o "$OUT/libtinyasr_jni.so"
    ;;
  *) echo "usage: $0 android|host" >&2; exit 2 ;;
esac
ls -l "$OUT"
