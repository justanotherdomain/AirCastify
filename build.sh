#!/bin/bash
# Builds AirCastify.app next to this script, or at the path given
set -euo pipefail
cd "$(dirname "$0")"
[ -x .build/ffmpeg-out/ffprobe ] || ./ffmpeg.sh
./torrent.sh
swift build -c release
app="${1:-AirCastify.app}"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Helpers" "$app/Contents/Resources"
cp "$(swift build -c release --show-bin-path)/AirCastify" "$app/Contents/MacOS/"
strip -S -x "$app/Contents/MacOS/AirCastify"  # drops debug records that hold build folder paths
cp .build/torrent-out/aircastify-torrent .build/ffmpeg-out/ffmpeg .build/ffmpeg-out/ffprobe "$app/Contents/Helpers/"
cp .build/ffmpeg-out/COPYING.LGPLv2.1 .build/ffmpeg-out/FFMPEG-SOURCE.txt .build/torrent-out/TORRENT-LICENSES.txt LICENSE "$app/Contents/Resources/"
if [ ! -f .build/AppIcon.icns ] || [ icon.swift -nt .build/AppIcon.icns ]; then
  swift icon.swift .build/AppIcon.iconset
  iconutil -c icns -o .build/AppIcon.icns .build/AppIcon.iconset
fi
cp .build/AppIcon.icns "$app/Contents/Resources/"
cat > "$app/Contents/Info.plist" <<'P'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleExecutable</key><string>AirCastify</string>
<key>CFBundleIconFile</key><string>AppIcon</string>
<key>CFBundleIdentifier</key><string>org.aircastify.app</string>
<key>CFBundleName</key><string>AirCastify</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleDocumentTypes</key><array><dict>
<key>CFBundleTypeName</key><string>Video or torrent</string>
<key>CFBundleTypeRole</key><string>Viewer</string>
<key>LSHandlerRank</key><string>Alternate</string>
<key>CFBundleTypeExtensions</key><array><string>mkv</string><string>mp4</string><string>m4v</string><string>mov</string><string>avi</string><string>webm</string><string>ts</string><string>torrent</string></array>
</dict></array>
<key>CFBundleShortVersionString</key><string>0.1.0</string>
<key>LSMinimumSystemVersion</key><string>14.0</string>
<key>NSHighResolutionCapable</key><true/>
<key>NSLocalNetworkUsageDescription</key><string>AirCastify finds your TV and sends video to it over your local network.</string>
<!-- DLNA TVs only speak plain HTTP -->
<key>NSAppTransportSecurity</key><dict><key>NSAllowsArbitraryLoads</key><true/></dict>
</dict></plist>
P
codesign --force --sign - "$app"/Contents/Helpers/*
codesign --force --sign - "$app"
echo "Built $app"
