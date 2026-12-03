# Zaswix Browser

> **Download Signed Release APK (Alpha):** [**GitHub Releases (`v1.0.0-alpha.7`)**](https://github.com/iyuji9041-ops/Browser/releases) *(Alpha builds are marked as GitHub Pre-releases, so they appear on the Releases page rather than the repository sidebar).*

> **Current Release Stage: Alpha (`v1.0.0-alpha.7`)**
> Zaswix Browser is currently published as an **Alpha pre-release** for real-device testing and personal dogfooding. Core browsing, downloads, encryption, and unit tests pass CI, while newly added features (YouTube/`yt-dlp` extraction with one-tap & automatic OTA updates, Firefox-style extension ON/OFF toggle, pull-to-refresh, DoH provider selection, media detection/HLS remuxing, deferred startup, crash recovery, and encrypted backups) are undergoing manual on-device verification before moving to Beta.

A privacy-focused Android web browser built with **Kotlin**, **Jetpack Compose**, and **Mozilla GeckoView**.

## Releases (Alpha)

Key-signed release APKs are built via GitHub Actions and published on the [GitHub Releases](https://github.com/iyuji9041-ops/Browser/releases) page:

- **Latest Channel**: Alpha ([`v1.0.0-alpha.7`](https://github.com/iyuji9041-ops/Browser/releases/tag/v1.0.0-alpha.7)) — marked as a pre-release (`--prerelease`).
- **Signing Note**: Signed release APKs (`assembleRelease`) are built in CI using the encrypted Zaswix release keystore stored in GitHub Repository Secrets and verified with `zipalign` + `apksigner`. If upgrading from an older debug-signed Alpha build, uninstall the debug build first before installing the release APK.
- **Triggering a New Alpha Release**: Push a tag matching `v*` (for example `v1.0.0-alpha.8`) to run `.github/workflows/release.yml`, execute unit tests, assemble & verify the signed release APK, and publish it to GitHub Releases.

## Features

- **GeckoView Engine**: Strict Enhanced Tracking Protection (ETP), optional HTTPS-Only mode, DNS-over-HTTPS (DoH), global and per-site text size scaling (`75%–200%`), Save as PDF, and per-site permissions (JavaScript, popups, desktop mode, tracking protection).
- **WebExtensions & Reader Tools**: Install add-ons from Mozilla Add-ons (AMO) or local `.xpi` packages (e.g., uBlock Origin), built-in Dark Reader, View Source, Find in Page, and contextual Reader Mode button on readable articles.
- **Media Detection & Downloader**: Built-in `zaswix-media` detector + `youtubedl-android` (`yt-dlp` + FFmpeg) engine with a draggable edge-snapping download button supporting YouTube and 1000+ streaming sites, direct MP4/audio files, and parallel HLS streams (`AES-128` decrypt, `MediaMuxer` `.mp4` remux with `.ts` fallback). Includes resolution/audio (M4A/MP3) selector, EME/DRM protection guard, per-site hide, `Downloads/Zaswix` output, `Settings > Media` autoplay/background playback controls, and one-tap in-app `yt-dlp` updates.
- **Tabs, Groups & Incognito**: Multi-tab management with collapsible tab groups, LRU background memory trimming, deferred first-frame startup, content process crash recovery, native Incognito sessions with ephemeral in-memory downloads (`filesDir/private_downloads`), and one-tap **Shred Session Data**.
- **Password Vault & Encrypted Backup**: Local Android Keystore AES-256-GCM password vault with corruption backup/lockout protection and biometric autofill, plus `Settings > Backup` passphrase-encrypted `.zsbk` export/import (`PBKDF2WithHmacSHA256` + `AES/GCM/NoPadding`) for bookmarks, settings, site settings, and optional logins.
- **Resumable Download Service & Crash Reports**: Foreground downloader supporting HTTP Range pause/resume, `If-Range`, integrity checks, and Android 15 timeout handling, plus sanitized local crash logs (last 5 kept, no URLs/queries/credentials) with a startup share/dismiss prompt.

## Build Steps

### Prerequisites
- JDK 21
- Android SDK (`compileSdk 37`, `minSdk 26`, `targetSdk 35`)
- Gradle 9.3.1 (or build via GitHub Actions CI in `.github/workflows/ci.yml`)

### Local / CI Commands
1. Ensure a debug keystore exists at the repository root (`debug.keystore` matching `debugConfig` in `app/build.gradle.kts`):
   ```bash
   keytool -genkeypair -noprompt \
     -keystore debug.keystore \
     -storepass android \
     -alias androiddebugkey \
     -keypass android \
     -keyalg RSA -keysize 2048 -validity 10000 \
     -dname "CN=Android Debug,O=Android,C=US"
   ```
2. Run unit tests:
   ```bash
   gradle testDebugUnitTest
   ```
3. Assemble the debug APK:
   ```bash
   gradle assembleDebug
   ```
   Output APK: `app/build/outputs/apk/debug/app-debug.apk`.
