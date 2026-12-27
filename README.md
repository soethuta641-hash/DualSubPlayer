# DualSub Player

LibVLC-powered minimalist dark Android video player designed for English–Burmese language learning.

## Download APK

- **Direct download:** [DualSubPlayer.apk (`v2.0.0`, 47.2 MB)](https://github.com/soethuta641-hash/DualSubPlayer/raw/main/DualSubPlayer.apk)
- Or open [`DualSubPlayer.apk`](./DualSubPlayer.apk) in the repo and tap **Download raw file**.

> **Note:** Built with `org.videolan.android:libvlc-all:3.6.5` (`arm64-v8a` and `armeabi-v7a`), supporting virtually all video, audio, and subtitle formats natively.

## Features

- **VLC-style Video Library:** Row list of device videos with thumbnails, duration badges, folder chips, search, and Vocabulary tab.
- **Universal Playback (`LibVLC 3.6.5`):** Plays MKV, MP4, AVI, MOV, WMV, FLV, TS, WebM with AC3/EAC3/DTS/TrueHD/AAC/Opus/FLAC audio and PGS/VobSub/ASS/SSA/SRT/VTT subtitles.
- **Original Audio & Subtitle Tracks:** View and switch all embedded audio and subtitle tracks directly inside the player.
- **Dual English & Burmese Subtitles:** Load external `.srt`/`.vtt` files (or auto-match from a linked folder), extract embedded text tracks, customize fonts/sizes (including Burmese font size), colors, outlines, positions, sync offsets, and Blur-MY peek mode.
- **Study Tools:** Tap English words to look up/save, Line Loop, A–B Loop, playback speed (`0.5×`–`2×`), Volume Boost (`0–200%`), Transcript drawer, and Burmese-safe vector PDF export (`Padauk` + `Poppins` via Chromium/PrintManager).
- **Video Management:** `⋮` menu on every video row for Play, Rename, Information, and Delete (Android Scoped Storage compliant).
- **Screen Lock:** Lock button hides controls and blocks accidental touches, swipes, double-taps, seeks, and Back presses until tapping **Tap to Unlock**.
- **Edge-to-Edge Full Screen:** True immersive video playback with gesture brightness/volume/double-tap seek.

## Build Requirements

- Android Studio / Gradle 8.8+, JDK 17+
- Android SDK `compileSdk 35`, `targetSdk 35`, `minSdk 24`

```bash
gradle assembleDebug
```
