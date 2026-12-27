# Shared by ffmpeg.sh and torrent.sh: finds the Android NDK and checks what was built.
ndk_version=30.0.16248370  # aligns to the 16 KB pages of newer phones by default
ndk="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/$([ "$(uname)" = Darwin ] && echo Library/Android/sdk || echo Android/Sdk)}/ndk/$ndk_version}"
tools=$(echo "$ndk"/toolchains/llvm/prebuilt/*/bin)
[ -x "$tools/clang" ] || { echo "Install NDK $ndk_version (sdkmanager \"ndk;$ndk_version\") and set ANDROID_HOME" >&2; exit 1; }
jobs="${JOBS:-$(getconf _NPROCESSORS_ONLN)}"
mkdir -p .build

sha256() { if command -v sha256sum >/dev/null; then sha256sum "$@"; else shasum -a 256 "$@"; fi; }

# Fails if a file needs a library that neither Android nor the app has, or has the wrong page size
check() {
  local file needed name
  for file in "$@"; do
    needed=$("$tools/llvm-readelf" -d "$file" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p')
    for name in $needed; do
      case $name in libc.so | libm.so | libdl.so | liblog.so | libz.so) continue ;; esac
      [ -f "$(dirname "$file")/$name" ] || { echo "$file needs $name, which phones do not have" >&2; exit 1; }
    done
    "$tools/llvm-readelf" -lW "$file" | awk '$1 == "LOAD" && $NF != "0x4000" { exit 1 }' || { echo "$file is not aligned to 16 KB pages" >&2; exit 1; }
  done
}
