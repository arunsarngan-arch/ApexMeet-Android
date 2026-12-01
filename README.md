# ApexMeet Android

**ApexMeet** is a privacy-first, peer-to-peer real-time video conferencing and direct 10 GB file transfer app for Android — designed with executive navy-and-white precision and zero cloud storage.

---

## Key Features

- **Encrypted P2P Video Meetings**: Launch one-time or recurring password-protected conference rooms directly from Android with native WebRTC camera & microphone access.
- **Direct 10 GB File & Folder Transfer**: Share large files or complete folder hierarchies peer-to-peer using unique transfer codes (`APEX-XXXX`) with synchronized sender/receiver progress tracking.
- **Custom Receiving Destination Folder**: Tap the top-right folder button in the Data Transfer section to save incoming files directly into any folder on your device (via Android Storage Access Framework), with automatic `Downloads/ApexMeet` fallback.
- **In-Call & Transfer Protections**: Keeps your screen awake during active calls and large file transfers, enters Picture-in-Picture (PiP) mode on minimize (Android 8.0+), prevents accidental pull-to-refresh drops, and prompts before leaving a meeting.
- **Locked-Down Production HTTPS**: Strictly connects over HTTPS to `https://apexmeet.online` with origin-verified WebRTC permissions.
- **Automatic Over-The-Air (OTA) App Updates**: Checks GitHub Releases automatically on launch when connected to the internet and prompts users with an optional **Update Available** popup to download and install new releases seamlessly without Google Play.

---

## Automatic GitHub Release & OTA Update Setup

### 1. Create the Public Repository & Add Signing Secrets
1. Create a **public** repository named `ApexMeet-Android` under your GitHub account (`arunsarngan-arch`).
2. Generate your release signing keystore once:
   - Run `..\scripts\setup-android-release-signing.ps1` from PowerShell (stores the `.jks` safely outside the git folder).
3. In your GitHub repo (**Settings -> Secrets and variables -> Actions**), add:
   - `ANDROID_KEYSTORE_BASE64`
   - `ANDROID_KEYSTORE_PASSWORD`
   - `ANDROID_KEY_ALIAS` (`apexmeet`)
   - `ANDROID_KEY_PASSWORD`

### 2. Push Code & Install Initial Release
1. Push `ApexMeet-Android` to GitHub:
   ```bash
   git init
   git branch -M main
   git add .
   git commit -m "Initial ApexMeet Android release v1.0.0"
   git remote add origin https://github.com/arunsarngan-arch/ApexMeet-Android.git
   git push -u origin main
   ```
2. Wait ~1–2 minutes for the **Build & Release ApexMeet Android APK** Action to finish.
3. Download **`ApexMeet-v1.0.0.apk`** from the **Releases** tab directly on your phone and install it once.

### 3. Shipping Future Updates (Zero Cables Needed)
Whenever you make changes to the Android app:
1. Bump `versionCode` and `versionName` in `app/build.gradle` (for example: `versionCode 2`, `versionName "1.0.1"`).
2. Commit and push to `main`:
   ```bash
   git add .
   git commit -m "Release v1.0.1"
   git push
   ```
3. GitHub Actions automatically builds and signs `ApexMeet-v1.0.1.apk` and publishes release `v1.0.1`.
4. When you open **ApexMeet** on your phone, the **"Update Available (v1.0.1)"** popup will appear automatically—tap **Update Now** to install right on the phone.
