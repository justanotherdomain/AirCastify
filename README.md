<div align="center">

<img src="docs/icon.png" width="160" alt="AirCastify icon: an orange sail above three lines of wind">

# AirCastify

**Play any video on your TV, in the language you want.**

A free Mac app that sends videos to Samsung, LG, Sony and other DLNA TVs.<br>
Choose the audio and subtitles on your Mac. The picture arrives in original quality.

[![Release](https://img.shields.io/github/v/release/justanotherdomain/AirCastify?color=1FB8AE)](https://github.com/justanotherdomain/AirCastify/releases/latest)
![macOS 14+](https://img.shields.io/badge/macOS-14%2B-0C5A74)
![Apple silicon](https://img.shields.io/badge/Apple%20silicon-arm64-0A2540)
[![MIT licence](https://img.shields.io/badge/licence-MIT-FF9A56)](LICENSE)

### [Download for Mac](https://github.com/justanotherdomain/AirCastify/releases/latest)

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

## Install

You need an Apple silicon Mac with macOS 14 or later, on the same network as your TV. Everything else is included.

1. Download the `.pkg` from the [latest release](https://github.com/justanotherdomain/AirCastify/releases/latest) and open it.
2. macOS blocks it the first time, because the installer isn't notarized by Apple.
   Go to **System Settings → Privacy & Security** and click **Open Anyway**.
3. Open AirCastify and allow **Local Network** access, which it needs to find your TV.

## How it works

```mermaid
flowchart LR
    V[Video file] --> F
    T[Torrent] --> H[Torrent helper] --> F
    F[ffmpeg keeps the tracks you chose] --> S[Small web server on your Mac]
    S -- your home network --> TV[TV]
    A[AirCastify] -- play, pause, seek --> TV
```

## Good to know

- Your Mac has to stay on while the TV is playing.
- Casting a video file makes a temporary copy about the size of the video.
- While a torrent is open, other people in it can see your IP address, and parts you've downloaded are uploaded to them.
  The download is deleted when you remove it or quit. Only use torrents you have the right to.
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

## Licence

AirCastify is [MIT licensed](LICENSE). It includes unmodified copies of [FFmpeg](https://ffmpeg.org) (LGPL 2.1, built by
[`ffmpeg.sh`](ffmpeg.sh)) and [anacrolix/torrent](https://github.com/anacrolix/torrent) (MPL 2.0). Every licence is inside
the app, and FFmpeg's source is attached to each release.
