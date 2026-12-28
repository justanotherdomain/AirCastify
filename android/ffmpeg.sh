#!/bin/bash
# Builds LGPL ffmpeg and ffprobe for Android into app/src/main/jniLibs, on Linux or macOS.
# Usage: android/ffmpeg.sh [arm64-v8a | x86_64]...   x86_64 is for the emulator. JOBS=2 limits the load.
set -euo pipefail
cd "$(dirname "$0")"
version=9.1
checksum=1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433
api=26  # every later Android has at least this libc
abis=("$@")
[ $# -gt 0 ] || abis=(arm64-v8a x86_64)
root="$PWD"
. ./ndk.sh
tarball="$root/.build/ffmpeg-$version.tar.xz"
[ -f "$tarball" ] || { curl -fL --retry 2 -o "$tarball.part" "https://ffmpeg.org/releases/ffmpeg-$version.tar.xz"; mv "$tarball.part" "$tarball"; }
echo "$checksum  $tarball" | sha256 -c -
work=$(mktemp -d "$root/.build/ffmpeg-src.XXXXXX")
trap 'rm -rf "$work"' EXIT
tar -xf "$tarball" -C "$work"

export PATH="$tools:$PATH"  # ffmpeg stores its options in the program, so they must not reveal the build folder
# As in ../ffmpeg.sh, minus what the app never uses. Everything that reads videos stays.
# Encoders, muxers and filters: the ones in FFmpeg.kt. The programs share their libraries to save space,
# and find them in their own folder.
rpath='-Wl,-rpath,\\\$\$ORIGIN'  # quoted for configure, make and the shell in turn
options=(--prefix=/usr/local --disable-autodetect --enable-zlib --disable-doc --disable-ffplay --disable-debug
  --disable-protocols --enable-protocol=file,pipe,http,tcp
  --disable-avdevice --disable-encoders --enable-encoder=aac,ac3,srt,subrip,png
  --disable-muxers --enable-muxer=matroska,srt,image2pipe
  --disable-filters --enable-filter=scale,volume,aresample
  --enable-shared --disable-static "--extra-ldexeflags=$rpath")

for abi in "${abis[@]}"; do
  case $abi in
    arm64-v8a) arch=aarch64 extra=() ;;
    x86_64) arch=x86_64 extra=(); command -v nasm >/dev/null || extra=(--disable-x86asm) ;;
    *) echo "Unknown ABI $abi" >&2; exit 1 ;;
  esac
  mkdir "$work/$abi"
  cd "$work/$abi"
  "../ffmpeg-$version/configure" "${options[@]}" ${extra[@]+"${extra[@]}"} \
    --enable-cross-compile --target-os=android --arch=$arch --pkg-config=false \
    --cc=$arch-linux-android$api-clang --cxx=$arch-linux-android$api-clang++ \
    --ar=llvm-ar --nm=llvm-nm --ranlib=llvm-ranlib --strip=llvm-strip > configure.log ||
    { tail -20 configure.log ffbuild/config.log >&2; exit 1; }
  grep -q '^#define FFMPEG_LICENSE "LGPL' config.h
  make -j"$jobs" > make.log 2>&1 || { grep -A5 'error:' make.log | head -40 >&2; exit 1; }
  out="$root/app/src/main/jniLibs/$abi"
  mkdir -p "$out"
  rm -f "$out"/lib{av,sw,ff}*.so
  cp lib*/lib*.so "$out/"
  # Android only unpacks, and only runs, files named lib*.so
  cp ffmpeg "$out/libffmpeg.so"
  cp ffprobe "$out/libffprobe.so"
  "$tools/llvm-strip" "$out"/lib{av,sw,ff}*.so
  check "$out"/lib{av,sw,ff}*.so
  cd "$root"
done

notices="$root/app/src/main/assets/licenses"
mkdir -p "$notices"
{
  echo "AirCastify includes FFmpeg $version (https://ffmpeg.org), unmodified, under the GNU Lesser General Public License 2.1 or later."
  echo "Source code: https://ffmpeg.org/releases/ffmpeg-$version.tar.xz, also attached to each AirCastify release."
  printf 'Built by android/ffmpeg.sh in the AirCastify source code, with these options:\n\n%s\n\n' "${options[*]}"
  echo "This software is based in part on the work of the Independent JPEG Group. FFmpeg adapted three of its files, libavcodec/jfdctfst.c, jfdctint_template.c and jrevdct.c, as the source code shows."
  printf '\n===== LICENSE.md\n\n'
  cat "$work/ffmpeg-$version/LICENSE.md"
  printf '\n===== COPYING.LGPLv2.1\n\n'
  cat "$work/ffmpeg-$version/COPYING.LGPLv2.1"
} > "$notices/ffmpeg.txt"
