#!/bin/bash
# Builds the installer: .build/AirCastify-<version>.pkg
set -euo pipefail
cd "$(dirname "$0")"
stage="$PWD/.build/stage"
rm -rf "$stage"
mkdir -p "$stage/root"
./build.sh "$stage/root/AirCastify.app"
version=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$stage/root/AirCastify.app/Contents/Info.plist")
# Always install to /Applications, even if another copy exists elsewhere
pkgbuild --analyze --root "$stage/root" "$stage/components.plist"
plutil -replace 0.BundleIsRelocatable -bool NO "$stage/components.plist"
pkgbuild --root "$stage/root" --component-plist "$stage/components.plist" --identifier org.aircastify.app \
  --version "$version" --install-location /Applications "$stage/AirCastify.pkg"
cat > "$stage/requirements.plist" <<'P'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict><key>arch</key><array><string>arm64</string></array><key>os</key><array><string>14.0</string></array></dict></plist>
P
productbuild --product "$stage/requirements.plist" --package "$stage/AirCastify.pkg" ".build/AirCastify-$version.pkg"
echo "Built .build/AirCastify-$version.pkg"
