#!/bin/bash
# Tests and builds the torrent helper into .build/torrent-out. Go stays inside .build.
set -euo pipefail
cd "$(dirname "$0")"
root="$PWD"
version=1.27.5
checksum=fc3e42ad253316ca380b8c79650e5949a2070035240bcba14020400eef19d2b0
go="$root/.build/go-dl/go/bin/go"
if [ ! -x "$go" ]; then
  [ "$(uname -m)" = arm64 ] || { echo "torrent.sh downloads Go for Apple Silicon only" >&2; exit 1; }
  mkdir -p .build/go-dl
  curl -fL --retry 2 -o .build/go-dl/go.tar.gz "https://go.dev/dl/go$version.darwin-arm64.tar.gz"
  echo "$checksum  .build/go-dl/go.tar.gz" | shasum -a 256 -c -
  tar -xzf .build/go-dl/go.tar.gz -C .build/go-dl
  rm .build/go-dl/go.tar.gz
fi
export GOTOOLCHAIN=local GOPATH="$root/.build/go-path" GOCACHE="$root/.build/go-cache" CGO_ENABLED=0
out="$root/.build/torrent-out"
mkdir -p "$out"
cd torrent
"$go" test -timeout 60s ./...
"$go" build -trimpath -ldflags "-s -w" -o "$out/aircastify-torrent" .
# Licences of everything compiled into the helper
{
  echo "Source code for each module below: https://pkg.go.dev/<module>@<version>"
  printf '\n===== Go\n\n'; cat "$root/.build/go-dl/go/LICENSE"
  "$go" list -deps -f '{{with .Module}}{{if .Version}}{{.Path}} {{.Version}} {{.Dir}}{{end}}{{end}}' . | sort -u | while read -r module v dir; do
    printf '\n===== %s@%s\n\n' "$module" "$v"
    find "$dir" -maxdepth 1 -type f \( -iname 'licen[sc]e*' -o -iname 'copying*' \) -exec cat {} +
  done
} > "$out/TORRENT-LICENSES.txt"
