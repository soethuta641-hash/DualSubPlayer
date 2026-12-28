# DualSub Player

LibVLC-powered minimalist dark Android video player designed for English–Burmese language learning.

## Download APK (`v2.1.1`)

- **Modern 64-bit phones (Recommended):** [DualSubPlayer-arm64-v8a.apk (~23 MB)](https://github.com/soethuta641-hash/DualSubPlayer/raw/main/DualSubPlayer-arm64-v8a.apk)
- **Older 32-bit phones:** [DualSubPlayer-armeabi-v7a.apk (~20 MB)](https://github.com/soethuta641-hash/DualSubPlayer/raw/main/DualSubPlayer-armeabi-v7a.apk)

> **Note:** Shrunk with R8 minification, resource shrinking, and per-ABI splits (~51%–57% smaller than the universal 47.2 MB APK) while keeping all `LibVLC 3.6.5` codecs, formats, and features intact.

## Features

- **VLC-style Video Library:** Row list of device videos with thumbnails, duration badges, folder chips, search, and Vocabulary tab.
- **Multi-Select:** Long-press any video row (or tap the checklist icon / `⋮ → Select multiple`) to batch **Play** (auto-next queue), **Share**, **Info**, and **Delete** (Android Scoped Storage compliant).
- **Universal Playback (`LibVLC 3.6.5`):** Plays MKV, MP4, AVI, MOV, WMV, FLV, TS, WebM with AC3/EAC3/DTS/TrueHD/AAC/Opus/FLAC audio and PGS/VobSub/ASS/SSA/SRT/VTT subtitles.
- **Original Audio & Subtitle Tracks:** View and switch all embedded audio and subtitle tracks directly inside the player.
- **Dual English & Burmese Subtitles:** Load external `.srt`/`.vtt` files (or auto-match from a linked folder), extract embedded text tracks, customize fonts/sizes (including Burmese font size), colors, outlines, positions, sync offsets, and Blur-MY peek mode.
- **Study Tools:** Tap English words to look up/save, Line Loop, A–B Loop, playback speed (`0.5×`–`2×`), Volume Boost (`0–200%`), Transcript drawer, and Burmese-safe vector PDF export (`Padauk` + `Poppins` via Chromium/PrintManager).
- **Video Management:** `⋮` menu on every video row for Play, Select multiple, Rename, Information, and Delete.
- **Screen Lock:** Lock button hides controls and blocks accidental touches, swipes, double-taps, seeks, and Back presses until tapping **Tap to Unlock**.
- **System Brightness Respect:** Always uses your phone's own lighting setting on launch and when opening videos; in-player brightness overrides apply only while watching and reset immediately on exit.
- **Edge-to-Edge Full Screen:** True immersive video playback with gesture brightness/volume/double-tap seek.

## Build Requirements

- Android Studio / Gradle 8.8+, JDK 17+
- Android SDK `compileSdk 35`, `targetSdk 35`, `minSdk 24`

```bash
gradle assembleDebug
```
