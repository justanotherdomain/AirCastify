#!/bin/bash
# Tests the torrent helper and builds it for Android into app/src/main/jniLibs, on Linux or macOS.
# Usage: android/torrent.sh [arm64-v8a | x86_64]...   Go stays inside .build.
set -euo pipefail
cd "$(dirname "$0")"
version=1.27.5
api=26
abis=("$@")
[ $# -gt 0 ] || abis=(arm64-v8a x86_64)
root="$PWD"
. ./ndk.sh
case "$(uname -s) $(uname -m)" in
  "Darwin arm64") host=darwin-arm64 checksum=fc3e42ad253316ca380b8c79650e5949a2070035240bcba14020400eef19d2b0 ;;
  "Linux x86_64") host=linux-amd64 checksum=174b28eaedab04ef98bf14ee72d24122d14f66fcde618c76028b61d9f88fff91 ;;
  *) echo "torrent.sh downloads Go for Apple Silicon and 64-bit Intel Linux only" >&2; exit 1 ;;
esac
go="$root/.build/go-dl/go/bin/go"
if [ ! -x "$go" ]; then
  mkdir -p .build/go-dl
  curl -fL --retry 2 -o .build/go-dl/go.tar.gz "https://go.dev/dl/go$version.$host.tar.gz"
  echo "$checksum  .build/go-dl/go.tar.gz" | sha256 -c -
  tar -xzf .build/go-dl/go.tar.gz -C .build/go-dl
  rm .build/go-dl/go.tar.gz
fi
export GOTOOLCHAIN=local GOPATH="$root/.build/go-path" GOCACHE="$root/.build/go-cache" GOFLAGS="-p=$jobs"
# Without these: a C++ library phones lack, browser peers whose code does not link, and databases for a cache that is deleted anyway
tags=purego_utp,nowebtorrent,nosqlite,noboltdb
cd ../torrent
CGO_ENABLED=0 "$go" test -timeout 90s -tags "mobile,$tags" ./...
# cgo, because Go can only look up host names on Android through its C library
export CGO_ENABLED=1 GOOS=android
for abi in "${abis[@]}"; do
  case $abi in
    arm64-v8a) export GOARCH=arm64 CC="$tools/aarch64-linux-android$api-clang" ;;
    x86_64) export GOARCH=amd64 CC="$tools/x86_64-linux-android$api-clang" ;;
    *) echo "Unknown ABI $abi" >&2; exit 1 ;;
  esac
  out="$root/app/src/main/jniLibs/$abi"
  mkdir -p "$out"
  "$go" build -trimpath -tags $tags -ldflags "-s -w" -o "$out/libaircastify_torrent.so" .
  check "$out/libaircastify_torrent.so"
done
# Licences of everything compiled into the helper
notices="$root/app/src/main/assets/licenses"
mkdir -p "$notices"
{
  echo "Source code for each module below: https://pkg.go.dev/<module>@<version>"
  printf '\n===== Go\n\n'; cat "$root/.build/go-dl/go/LICENSE"
  "$go" list -tags $tags -deps -f '{{with .Module}}{{if .Version}}{{.Path}} {{.Version}} {{.Dir}}{{end}}{{end}}' . | sort -u | while read -r module v dir; do
    printf '\n===== %s@%s\n\n' "$module" "$v"
    find "$dir" -maxdepth 1 -type f \( -iname 'licen[sc]e*' -o -iname 'copying*' -o -iname 'notice*' \) -exec cat {} +
  done
} > "$notices/torrent.txt"
