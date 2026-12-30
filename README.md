# LYD Cam

A simple full-screen Android camera and RAW-oriented photo library, built with Kotlin and Jetpack Compose. Minimum Android 11 (API 30); target Android 15 (API 35).

## Camera
- Source selector enumerates Android Camera2 IDs, their exposed physical lens IDs, and connected USB Video Class devices. Physical streams are routed using each physical ID rather than choosing a zoom factor. A manufacturer may hide a sensor or reject a physical stream combination.
- Photo: full supported JPEG sizes, processed by the device camera pipeline.
- Night: uses the device's Camera2 Night extension when it exposes compatible JPEG outputs. Otherwise captures four frames and averages them to reduce noise (keep the camera still). USB Night uses the same basic approach. Fallback sizes are capped at about 12 MP to bound memory. This is not Google's proprietary Night Sight and does not perform motion alignment or AI fusion.
- Video: H.264/MP4 with supported MediaRecorder output sizes, sensor stream-rate limits, AE FPS ranges and AVC encoder capabilities; optionally records mic audio. Regular sessions only; dedicated constrained high-speed recording is not yet supported. A device may reject a particular advertised stream combination.
- UVC via [UVCAndroid](https://github.com/shiyinghan/UVCAndroid): source-format, width, height and frame-rate choices from the webcam's supported stream list, including MJPEG and uncompressed YUYV. UVC input codec is separate from the H.264 recording format. The selected device must be UVC-compatible; other USB protocols and proprietary DSLR live-view protocols are not implemented.
- Fullscreen live viewfinder, transparent source/options/settings/gallery/SD buttons, three modes and optional composition grid.
- Flash selector (supported Camera2 hardware): Off by default; Automatic photo uses the camera's auto-flash AE mode and precapture metering; Automatic video estimates low light using AE exposure time / ISO at recording start and holds the torch state for that clip; Always on uses continuous torch in preview and captures/recording. Flash is disabled in Night mode and not offered for unsupported devices/UVC.
- Photo/video focus: transparent AF/MF controls for adjustable lenses. Manual focus applies Camera2 lens focus distance (diopters) to preview and capture/recording requests; USB absolute focus is shown as the hardware range percentage. In AF mode, tap the subject to set the camera's supported focus region (with rotation, crop and front-camera mirroring accounted for); tap again to refocus or press AF to return to continuous focus. Focus remains adjustable during regular video recording. Fixed-focus sources, physical cameras without exposed request keys, and the vendor night extension may not expose focus controls. UVC supports global autofocus and absolute manual focus where advertised, but the current library does not provide arbitrary USB spatial AF regions.

## Gallery and SD card import
Gallery cards show three recent thumbnails and the file count. Create standard or RAW galleries, rename them, open individual originals, select files by long press, move or delete selected files, filter photos/RAW/video and filter gallery type. Protected galleries hide previews and restrict entry and management. The built-in Camera gallery is the capture destination.

Use the SD-card button, pick the card or DCIM folder with the Android storage picker, then preview the files in a thumbnail grid, select all/none, toggle file types, toggle individual files, or long-press for a larger preview. All recognized files are selected by default. Canon Rebel T5i CR2, common RAW formats, images and videos are recognized. Files are copied without modification, preserving original bytes. Each date has one logical RAW import gallery, containing files in nested folders:
```
Library/Import/2026-12-30/2025/03/09/IMG_1234.CR2
```
The first date is the local import date; the nested date is the EXIF capture date (or video metadata date), falling back to the file modification date or import date. Filename collisions between different file contents get an incrementing suffix. Before import, SHA-256 checks identify exact duplicates anywhere in the imported library, including previously moved files. Skip keeps existing originals; overwrite replaces identical originals in place using verified atomic replacement and preserves the original asset ID, gallery and edit recipe. Repeated selections or locked duplicates without authorization are skipped. Skipped and failed files are never eligible for SD-card deletion. Failed copies remain on the SD card. Deletion is opt-in after import and uses SHA-256 verification of both the stored copy and the source just before deletion. The storage provider must allow deletion.

Originals and the SQLite catalog are app-private. The settings folder picker optionally saves an additional copy of new captures to the selected storage folder. Exported copies are outside gallery lock protection. Uninstalling the app deletes the internal library; backup/export is important before uninstalling. Gallery names are logical and can be renamed without rewriting import-date paths.

Gallery locks use Android's biometric / device credential prompt or a salted PBKDF2 password/PIN verifier. Choose 0 minutes (relock on close) or a timed unlock; all galleries start locked after process restart. Locks are **app-level access controls, not encrypted vaults**. No raw-image previews are guaranteed for every RAW format; embedded previews use ExifInterface where supported.

## Future RAW development / editing
The database stores stable asset IDs, gallery membership, source filename, original file type, original capture/import timestamps, and a nullable non-destructive edit recipe. Original bytes are the source of truth. Future work should read RAW originals by asset ID, persist versioned edit parameters separately, cache rendered previews and write exported derivatives as new assets. Never overwrite the imported original. Native RAW decoding (e.g. LibRaw), demosaicing, tone curves and exported derivatives are deliberately not implemented yet.

## Build
Install JDK 17, Gradle 8.9, Android SDK 35 and build tools 35.0.0, then run:
```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```
The Android CI workflow builds a debug APK artifact for main branches and PRs. Device-dependent functionality needs real hardware testing; see [hardware checklist](docs/hardware-test.md).

## Signed releases / Obtainium
In **Settings → Secrets and variables → Actions → New repository secret**, reuse the same LYD development keystore used on other LYD apps:
- `ANDROID_KEYSTORE_BASE64` — base64-encoded JKS
- `ANDROID_KEYSTORE_PASSWORD` — keystore password
- `ANDROID_KEY_ALIAS` — `lyd-dev` (optional, defaults to that value)
- `ANDROID_KEY_PASSWORD` — key password

The alternate `ANDROID_SIGNING_KEYSTORE_BASE64`, `ANDROID_SIGNING_STORE_PASSWORD`, `ANDROID_SIGNING_KEY_ALIAS` and `ANDROID_SIGNING_KEY_PASSWORD` conventions are also accepted. Never commit secrets or keystores.

Run **Actions → Signed Android release (Obtainium) → Run workflow** on main with tag `v0.1.1`, push a new semver tag, or bump `release-version.txt` on main for an automatic signed release. The workflow tests/lints, signs, verifies the APK, publishes a universal APK and SHA256SUMS.txt to GitHub Releases. Semantic versions map to monotonic Android version codes. Increment versions for subsequent releases. Add this URL to Obtainium:

https://github.com/lydiaperspective/lyd-cam-mobile

Application ID: `com.lyd.cam`. Do not install the debug APK first if you want to later update directly using the signed release (different signatures).
