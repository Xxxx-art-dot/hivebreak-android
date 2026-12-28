# Hivebreak (Android ARM64 Port of Unvanquished)

**Hivebreak** (`com.hivebreak.game`) is a native Android ARM64 (`arm64-v8a`, OpenGL ES 3.2, SDL3) port of **Unvanquished 0.56.2** and the **Daemon Engine**.

- **Application ID:** `com.hivebreak.game`
- **Target ABI:** `arm64-v8a` (16 KB ELF page-size aligned)
- **Min / Target / Compile SDK:** `26` / `34` / `35`
- **Monetization:** Start.io Android In-App SDK `5.2.6` (no Google Play Services required; ready for Samsung Galaxy Store, APKPure, Uptodown)
- **Contact:** Adjouda149@gmail.com
- **Privacy Policy:** `store-assets/privacy-policy.html` (and hosted via GitHub Pages)
- **app-ads.txt:** `store-assets/app-ads.txt`

## Upstream Attribution & Licenses

- **Unvanquished** (GPLv3): https://github.com/Unvanquished/Unvanquished
- **Daemon Engine** (GPLv3): https://github.com/DaemonEngine/Daemon
- **Unvanquished Media / `.dpk` Assets:** CC BY-SA 2.5 (downloaded unaltered on first launch from official Unvanquished CDN mirrors)
- See [`ATTRIBUTIONS.md`](ATTRIBUTIONS.md), [`COPYING.txt`](COPYING.txt), and [`GPL.txt`](GPL.txt).

## Key Features Included

- Full OpenGL ES 3.2 Daemon renderer port + Adreno 618 GPU optimizations (96 GPU skinning bones for 1st-person MD5 weapons, streaming ring-buffer VBO/IBO, FBO depth/stencil invalidation)
- Customizable 11-control touch HUD with PUBG/COD-style shoot-while-aiming, auto-sprint, live sensitivity (`0.5`–`8.0`), and 3 graphics presets (`ULTRA` / `MED` / `HIGH`)
- First-launch automatic `.dpk` asset installer with MD5 verification and CDN mirror fallback
- Thread-safe Start.io `AdBridge` (match-end intermission & return-to-menu interstitials with 3-minute cooldown, optional `Support Developer (Watch Ad)` button, GDPR Privacy Settings, opaque cutout-safe `Theme.Hivebreak.AdOverlay`, and automatic audio/input recovery)

## Building a Signed Release APK

1. Generate your private release keystore (never commit it):
   ```bash
   keytool -genkeypair -v -keystore hivebreak-release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias hivebreak
   ```
2. Provide credentials via environment variables (or untracked `android-gradle/keystore.properties`):
   ```bash
   export HIVEBREAK_KEYSTORE_FILE="/path/to/hivebreak-release.jks"
   export HIVEBREAK_KEYSTORE_PASSWORD="YOUR_STORE_PASSWORD"
   export HIVEBREAK_KEY_ALIAS="hivebreak"
   export HIVEBREAK_KEY_PASSWORD="YOUR_KEY_PASSWORD"
   gradle -p android-gradle assembleRelease --no-daemon
   ```
