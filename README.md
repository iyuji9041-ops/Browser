# Zaswix Browser

A privacy-focused Android web browser built with **Kotlin**, **Jetpack Compose**, and **Mozilla GeckoView**.

## Features

- **GeckoView Engine**: Strict Enhanced Tracking Protection (ETP), optional HTTPS-Only mode, DNS-over-HTTPS (DoH), and per-site permissions (JavaScript, popups, desktop mode, tracking protection).
- **WebExtensions Support**: Install add-ons from Mozilla Add-ons (AMO) or local `.xpi` packages (e.g., uBlock Origin), with built-in Reading Mode and Dark Reader support.
- **Tabs & Incognito**: Multi-tab management, tab crash recovery, private browsing sessions with ephemeral in-memory downloads, and one-tap **Shred Session Data**.
- **Encrypted Password Vault**: Local AES-256-GCM password storage backed by Android Keystore, with corruption/unreadable-vault protection and biometric/device-credential gated autofill.
- **Resumable Download Service**: Foreground download manager supporting HTTP Range pause/resume, `ETag`/`Last-Modified` (`If-Range`) validation, integrity verification, and Android 15 timeout handling.
- **Bookmarks, History & Web Apps**: Searchable bookmarks with JSON import/export, browsing history, Find in Page, View Source, and home-screen web app shortcuts.

## Build Steps

### Prerequisites
- JDK 21
- Android SDK (compileSdk 36, minSdk 26, targetSdk 35)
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
