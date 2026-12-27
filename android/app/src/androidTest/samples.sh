#!/bin/bash
# Makes the videos and the torrent the device tests use. Needs a full ffmpeg and python3.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p assets
cd assets
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# Colour bars with a clock, German and English sound, English and German subtitles
video() {
  local file=$1 seconds=$2 i
  for ((i = 0; i < seconds; i += 2)); do
    printf '%d\n00:%02d:%02d,000 --> 00:%02d:%02d,500\nLine %d\n\n' $((i / 2 + 1)) $((i / 60)) $((i % 60)) $(((i + 1) / 60)) $(((i + 1) % 60)) $((i / 2 + 1))
  done > "$work/en.srt"
  sed 's/Line/Zeile/' "$work/en.srt" > "$work/de.srt"
  ffmpeg -v error -nostdin -y \
    -f lavfi -i "testsrc2=d=$seconds:s=640x360:r=24,noise=alls=12:allf=t" \
    -f lavfi -i "sine=f=330:d=$seconds" -f lavfi -i "sine=f=880:d=$seconds" -i "$work/de.srt" -i "$work/en.srt" \
    -map 0 -map 1 -map 2 -map 4 -map 3 \
    -c:v libx264 -preset veryfast -b:v 900k -maxrate 1200k -bufsize 2M -g 48 -pix_fmt yuv420p \
    -c:a:0 aac -c:a:1 ac3 -c:s srt \
    -metadata:s:a:0 language=ger -metadata:s:a:1 language=eng -metadata:s:s:0 language=eng -metadata:s:s:1 language=ger \
    "$file"
}
video Sample.mkv 150
video Second.mkv 40
video Shared.mkv 60

# A torrent of the last one. Its only source is the test itself, at this address.
python3 -I - Shared.mkv http://127.0.0.1:18080/ <<'P'
import hashlib, sys
name, source = sys.argv[1:]
data, piece = open(name, "rb").read(), 256 << 10
def encode(value):
    if isinstance(value, int): return b"i%de" % value
    if isinstance(value, bytes): return b"%d:%s" % (len(value), value)
    if isinstance(value, str): return encode(value.encode())
    return b"d" + b"".join(encode(key) + encode(value[key]) for key in sorted(value)) + b"e"
hashes = b"".join(hashlib.sha1(data[i:i + piece]).digest() for i in range(0, len(data), piece))
info = {"length": len(data), "name": name, "piece length": piece, "pieces": hashes, "private": 1}
open("Shared.torrent", "wb").write(encode({"info": info, "url-list": source}))
P
ls -l
