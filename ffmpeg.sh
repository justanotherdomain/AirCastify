#!/bin/bash
# Builds a self-contained LGPL ffmpeg and ffprobe into .build/ffmpeg-out
set -euo pipefail
cd "$(dirname "$0")"
version=9.1
checksum=1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433
out="$PWD/.build/ffmpeg-out"
mkdir -p .build
work=$(mktemp -d "$PWD/.build/ffmpeg-src.XXXXXX")
trap 'rm -rf "$work"' EXIT
curl -fL --retry 2 -o "$work/ffmpeg.tar.xz" "https://ffmpeg.org/releases/ffmpeg-$version.tar.xz"
echo "$checksum  $work/ffmpeg.tar.xz" | shasum -a 256 -c -
tar -xf "$work/ffmpeg.tar.xz" -C "$work"
cd "$work/ffmpeg-$version"
# http/tcp: reads from the local torrent helper. zlib: many MKV files store compressed subtitle tracks
# ffmpeg stores this prefix in the binary, so it must not reveal the build folder
./configure --prefix=/usr/local --disable-autodetect --enable-zlib --disable-doc \
  --disable-protocols --enable-protocol=file,pipe,http,tcp \
  --disable-ffplay --disable-debug --extra-cflags=-mmacosx-version-min=14.0 --extra-ldflags=-mmacosx-version-min=14.0
make -j6
rm -rf "$out"
mkdir -p "$out"
cp ffmpeg ffprobe COPYING.LGPLv2.1 "$work/ffmpeg.tar.xz" "$out/"
echo "Unmodified FFmpeg $version, built by ffmpeg.sh. Source: https://ffmpeg.org/releases/ffmpeg-$version.tar.xz" > "$out/FFMPEG-SOURCE.txt"
