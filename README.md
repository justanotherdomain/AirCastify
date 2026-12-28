<div align="center">

<img src="docs/icon.png" width="160" alt="AirCastify icon: an orange sail above three lines of wind">

# AirCastify

**Play any video on your TV, in the language you want.**

A free app for Mac and Android that sends videos to Samsung, LG, Sony and other DLNA TVs.<br>
Choose the audio and subtitles before you play. The picture arrives in original quality.

[![Release](https://img.shields.io/github/v/release/justanotherdomain/AirCastify?color=1FB8AE)](https://github.com/justanotherdomain/AirCastify/releases/latest)
![macOS 14+](https://img.shields.io/badge/macOS-14%2B-0C5A74)
![Apple silicon](https://img.shields.io/badge/Apple%20silicon-arm64-0A2540)
![Android 11+](https://img.shields.io/badge/Android-11%2B-1FB8AE)
[![MIT licence](https://img.shields.io/badge/licence-MIT-FF9A56)](LICENSE)

### [Download for Mac](https://github.com/justanotherdomain/AirCastify/releases/latest) · [Download for Android](https://github.com/justanotherdomain/AirCastify/releases/tag/android-v0.1.0)

<img src="docs/hero.png" alt="AirCastify playing a video, beside its sound and subtitle settings">

</div>

## What it does

| | |
|---|---|
| 🗣️ **Your language** | Pick the audio track before it reaches the TV, so the TV can't choose the wrong one. |
| 💬 **Subtitles that fit** | Use the ones in the video or your own file, and shift them if they're out of step. |
| 🖼️ **Original picture** | Video is never converted. 4K stays 4K. |
| 🎚️ **Better sound** | Mix down to stereo, turn up quiet films, or fix sound that lags behind. |
| ⏩ **Find the moment** | Point at the timeline to see what's there, then click to jump. |
| 📺 **Up Next** | Line up a few videos and they play one after another. |
| 🧲 **Torrents** | Open a `.torrent` file or paste a magnet link, and watch while it downloads. |

No account, no ads, no tracking, nothing to unlock.

## Install on a Mac

You need an Apple silicon Mac with macOS 14 or later, on the same network as your TV. Everything else is included.

1. Download the `.pkg` from the [latest release](https://github.com/justanotherdomain/AirCastify/releases/latest) and open it.
2. macOS blocks it the first time, because the installer isn't notarized by Apple.
   Go to **System Settings → Privacy & Security** and click **Open Anyway**.
3. Open AirCastify and allow **Local Network** access, which it needs to find your TV.

## Install on Android

You need a phone with Android 11 or later and a 64-bit ARM processor, on the same Wi-Fi as your TV.

1. On the phone, download the `.apk` from the [Android release](https://github.com/justanotherdomain/AirCastify/releases/tag/android-v0.1.0) and open it.
2. Android asks whether your browser may install apps. Allow it, go back and tap **Install**.
   On newer Samsung phones, turn off **Auto Blocker** in Settings first, and turn it back on afterwards.
3. To keep casting with the screen off, open **About** in the app and follow the link to the battery settings.

The phone has the same features as the Mac. You can also pause, skip and change the TV's volume from the lock screen.

## How it works

```mermaid
flowchart LR
    V[Video file] --> F
    T[Torrent] --> H[Torrent helper] --> F
    F[ffmpeg keeps the tracks you chose] --> S[Small web server in AirCastify]
    S -- your home network --> TV[TV]
    A[AirCastify] -- play, pause, seek --> TV
```

## Good to know

- Your Mac or phone has to stay on and on the same network while the TV is playing.
- Some phones stop apps that are swiped away, and the video with them.
- Casting a video file makes a temporary copy about the size of the video. A phone without that much space streams it instead.
- While a torrent is open, other people in it can see your IP address, and parts you've downloaded are uploaded to them.
  The download is deleted when you remove it or quit. Only use torrents you have the right to. Phones only download them on Wi-Fi.
- Chromecast and AirPlay aren't supported.
- This is an early version, tested on one Samsung TV. [Tell us](https://github.com/justanotherdomain/AirCastify/issues) how it does on yours.

## Build it yourself

```bash
xcode-select --install   # once, if you don't have the command line tools
./build.sh               # makes AirCastify.app
./package.sh             # makes the installer
```

The first build also downloads Go and compiles ffmpeg, so it takes a few minutes. To run the checks:

```bash
AirCastify.app/Contents/MacOS/AirCastify --self-check
```

The Android app is in [`android`](android). You need JDK 21 and the Android SDK, with its path in `ANDROID_HOME`.

```bash
cd android
./ffmpeg.sh && ./torrent.sh   # the first time, and when they change
./gradlew assembleDebug       # makes app/build/outputs/apk/debug/app-debug.apk
```

## Licence

AirCastify is [MIT licensed](LICENSE). It includes unmodified copies of [FFmpeg](https://ffmpeg.org) (LGPL 2.1, built by
[`ffmpeg.sh`](ffmpeg.sh) and [`android/ffmpeg.sh`](android/ffmpeg.sh)) and [anacrolix/torrent](https://github.com/anacrolix/torrent) (MPL 2.0). Every licence is inside
the app, and FFmpeg's source is attached to each release.
