# LYD Cam

A simple full-screen Android camera and RAW-oriented photo library, built with Kotlin and Jetpack Compose. Minimum Android 11 (API 30); target Android 15 (API 35).

## Camera
- Source selector lists the exact camera IDs published by Android Camera2's CameraManager.cameraIdList, plus connected USB Video Class devices. Internal physical sensors behind a logical camera are no longer listed separately; lens selection within that camera is handled by Android and the manufacturer. A saved physical-lens selection from an older version falls back to its parent camera when available.
- Photo: full supported JPEG sizes, processed by the device camera pipeline.
- Night: uses the device's Camera2 Night extension when it exposes compatible JPEG outputs. Otherwise captures four frames and averages them to reduce noise (keep the camera still). USB Night uses the same basic approach. Fallback sizes are capped at about 12 MP to bound memory. This is not Google's proprietary Night Sight and does not perform motion alignment or AI fusion.
- Video: H.264/MP4 with supported MediaRecorder output sizes, sensor stream-rate limits, AE FPS ranges and AVC encoder capabilities; optionally records mic audio. Regular sessions only; dedicated constrained high-speed recording is not yet supported. A device may reject a particular advertised stream combination.
- UVC via [UVCAndroid](https://github.com/shiyinghan/UVCAndroid): source-format, width, height and frame-rate choices from the webcam's supported stream list, including MJPEG and uncompressed YUYV. UVC input codec is separate from the H.264 recording format. The selected device must be UVC-compatible; other USB protocols and proprietary DSLR live-view protocols are not implemented.
- Fullscreen live viewfinder, transparent source/options/settings/gallery/SD buttons, three modes and optional composition grid. The full stream fits the screen without stretching or center-cropping by default; enable Fill viewfinder in capture options to fill the display with an aspect-preserving crop. Camera2 supplies native sensor rotation/front mirroring; the viewfinder corrects only display rotation, and maps tap-to-focus through the native and view transforms. UVC preserves the webcam’s aspect ratio.
- Pinch the viewfinder to zoom within the selected camera's advertised range. The zoom badge resets to normal (1× where available). Camera2 uses the actual capture zoom ratio, including zoom-out/lens switching on supported logical cameras, or centered sensor cropping on devices with only digital crop control. Zoom applies to photos and videos, including active recording, and Night mode when supported by its extension (or the four-frame fallback). UVC zoom uses advertised absolute focal-length controls with a valid positive range; unsupported webcams and modes do not show a misleading preview-only zoom. Pinch and drag never trigger tap-to-focus. Switching cameras or reopening a session restores its initial zoom.
- Flash selector (supported Camera2 hardware): Off by default; Automatic photo uses the camera's auto-flash AE mode and precapture metering; Automatic video estimates low light using AE exposure time / ISO at recording start and holds the torch state for that clip; Always on uses continuous torch in preview and captures/recording. Flash is disabled in Night mode and not offered for unsupported devices/UVC.
- Photo/video focus: transparent AF/MF controls for adjustable lenses. Manual focus applies Camera2 lens focus distance (diopters) to preview and capture/recording requests; USB absolute focus is shown as the hardware range percentage. In AF mode, tap the subject to set the camera's supported focus region (with rotation, crop and front-camera mirroring accounted for); tap again to refocus or press AF to return to continuous focus. Focus remains adjustable during regular video recording. Fixed-focus sources, cameras without exposed request keys, and the vendor night extension may not expose focus controls. UVC supports global autofocus and absolute manual focus where advertised, but the current library does not provide arbitrary USB spatial AF regions.

## Gallery and SD card import
Gallery cards show three recent thumbnails and the file count. Open a photo or RAW preview to pinch up to 8× and drag to pan; at fit scale swipe left/right through the current gallery in grid order, respecting the file-type filter and skipping videos. Use Fit to reset zoom, or the previous/next arrows and photo counter to browse while zoomed. Move/Delete always act on the current page. Local viewer previews are decoded up to 4096 pixels on the longest edge and 12 megapixels to bound memory; RAW and Immich-only preview quality remains dependent on the available preview. Zoom never changes the original file. Create standard or RAW galleries, rename them, open individual originals, select files by long press, move or delete selected files, filter photos/RAW/video and filter gallery type. Protected galleries hide previews and restrict entry and management. The built-in Camera gallery is the capture destination.

Use the SD-card button, pick the card or DCIM folder with the Android storage picker, then preview the files in a thumbnail grid, select all/none, toggle file types, toggle individual files, or long-press for a larger preview. All recognized files are selected by default. Canon Rebel T5i CR2, common RAW formats, images and videos are recognized. Files are copied without modification, preserving original bytes. Each date has one logical RAW import gallery, containing files in nested folders:
```
Library/Import/2026-12-30/2025/03/09/IMG_1234.CR2
```
The first date is the local import date; the nested date is the EXIF capture date (or video metadata date), falling back to the file modification date or import date. Filename collisions between different file contents get an incrementing suffix. Before import, SHA-256 checks identify exact duplicates anywhere in the imported library, including previously moved files. Skip keeps existing originals; overwrite replaces identical originals in place using verified atomic replacement and preserves the original asset ID, gallery and edit recipe. Repeated selections or locked duplicates without authorization are skipped. Skipped and failed files are never eligible for SD-card deletion. Failed copies remain on the SD card. Deletion is opt-in after import and uses SHA-256 verification of both the stored copy and the source just before deletion. The storage provider must allow deletion.

Originals and the SQLite catalog are app-private. The settings folder picker optionally saves an additional copy of new captures to the selected storage folder. Exported copies are outside gallery lock protection. Uninstalling the app deletes the internal library; backup/export is important before uninstalling. Gallery names are logical and can be renamed without rewriting import-date paths.

Gallery locks use Android's biometric / device credential prompt or a salted PBKDF2 password/PIN verifier. Choose 0 minutes (relock on close) or a timed unlock; all galleries start locked after process restart. Locks are **app-level access controls, not encrypted vaults**. No raw-image previews are guaranteed for every RAW format; embedded previews use ExifInterface where supported.

## Future RAW development / editing
The database stores stable asset IDs, gallery membership, source filename, original file type, original capture/import timestamps, and a nullable non-destructive edit recipe. Original bytes are the source of truth. Future work should read RAW originals by asset ID, persist versioned edit parameters separately, cache rendered previews and write exported derivatives as new assets. Never overwrite the imported original. Native RAW decoding (e.g. LibRaw), demosaicing, tone curves and exported derivatives are deliberately not implemented yet.

## Build locally without GitHub Actions

On CachyOS or other x86_64 Arch-based Linux systems, install the prerequisites
and download the repository:

```sh
sudo pacman -S --needed git jdk17-openjdk curl unzip
git clone https://github.com/lydiaperspective/lyd-cam-mobile.git
cd lyd-cam-mobile
bash build-local.sh
```

You can also download [the main branch ZIP](https://github.com/lydiaperspective/lyd-cam-mobile/archive/refs/heads/main.zip),
extract it, open a terminal in the extracted folder, and run the same script.
No GitHub runner or Android Studio installation is required. The script uses
the included, checksum-pinned Gradle 8.9 wrapper and installs missing Android SDK
packages (API 35, build-tools 35.0.0, platform-tools). It checks the downloaded
Google command-line tools archive against its pinned SHA-256 and prompts for
SDK license acceptance. It reuses an existing Android SDK or defaults to
`$HOME/.android/lyd-cam-sdk`. The first build requires internet access and can
take a while; subsequent builds reuse the SDK and Gradle cache. The script
never changes the system Java selection, writes to system directories, or
publishes a release.

The completed APK is located at:

```text
app/build/outputs/apk/debug/app-debug.apk
```

Copy it to your phone and open it to install **LYD Cam (Debug)**, or connect
your phone (USB debugging enabled and authorized) and run:

```sh
bash build-local.sh --install
```

If ADB cannot see the phone on CachyOS, install `android-udev` and reconnect it.
For multiple devices, set `ANDROID_SERIAL` to the desired ADB serial.
The debug app uses `com.lyd.cam.debug` and has separate private storage from
the signed Obtainium app (`com.lyd.cam`). Its galleries and settings do not
automatically transfer to the release app. This keeps an existing production
installation and its originals safe; never uninstall an app containing your
only copies of photos just to change signatures.

Other commands:

```sh
bash build-local.sh --check           # Also run unit tests and lint
bash build-local.sh --sdk-only        # Setup the SDK without building
bash build-local.sh --check --install # Validate, build and install
git pull                              # Retrieve newer source, if cloned with git
```

### Locally signed release (optional)

If you want the same app ID and signing identity used by Obtainium, use the
original **lyd-dev** keystore from your other LYD apps:

```sh
bash build-local.sh --release --check
# Or build and install on an authorized phone:
bash build-local.sh --release --install
```

The script privately prompts for the keystore path, store password and key
password if not provided through the existing signing environment variables.
The passwords are not written to a file or passed as command-line arguments.
The version comes from `release-version.txt` and uses the same Android version
code mapping as the release workflow. The signed APK is in
`app/build/outputs/apk/release/app-release.apk`. It is only built locally, not
uploaded to GitHub. GitHub repository Actions secrets cannot be read by the
local script; you need the actual original JKS and its passwords. With the
same original certificate and a compatible version, future signed Obtainium
APKs can update it in place. An independently generated or debug signing
certificate cannot.

### Manual Gradle build

With JDK 17 and the Android SDK already configured (`ANDROID_HOME` or
`local.properties`), the wrapper can be used directly from Linux/macOS or
Windows (`gradlew.bat` on Windows):

```sh
bash ./gradlew --no-daemon :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

The Android CI workflow builds a debug APK artifact for main branches and PRs.
Device-dependent functionality needs real hardware testing; see
[hardware checklist](docs/hardware-test.md).

### Optional laptop runner (CachyOS)

Automatic pushes, tags, and PR builds always use GitHub-hosted Ubuntu runners.
Both Actions workflows also accept a manual **Build runner** choice:

- `github-hosted` (default): GitHub-hosted Ubuntu.
- `cachyos`: a repository self-hosted runner with labels
  `self-hosted`, `Linux`, `X64`, and `lyd-cachyos`. Run from **main**.
  For a signed release, both build/sign and publish jobs use that runner
  selection.

Register an x64 Linux runner under **Settings → Actions → Runners →
New self-hosted runner**. Follow the registration instructions generated by
GitHub, appending `--labels lyd-cachyos` to the supplied `config.sh` command
(or add the label to an existing runner in Settings). Keep the default labels.
Install any missing host utilities before starting the runner. On CachyOS:

```sh
sudo pacman -S --needed git curl unzip zip tar gzip github-cli jq
```

The workflows install Java 17, Gradle 8.9, and the Android SDK tools. For the
self-hosted runner they use a writable SDK directory under that runner user's
home. The publisher requires `gh` and `jq`; it uses the job's GitHub token, so
there is no need to log into the CLI or copy signing secrets manually.

GitHub does not list CachyOS/Arch among its officially supported runner OSes.
An isolated Ubuntu VM on the laptop is a supported alternative; the same runner
labels work. Prefer a temporary isolated VM with no personal data, credentials,
or mounted host directories, especially if the repository is public.
GitHub warns against persistent self-hosted runners for public repositories:
untrusted PR workflows can target registered runners even if the normal workflow
only opts into them manually. See
[GitHub runner security guidance](https://docs.github.com/en/actions/reference/security/secure-use#hardening-for-self-hosted-runners).
Use only trusted code, restrict external workflow approvals, and stop the
runner when not needed. Do not run the runner as root.

Once it is online, go to **Actions → Android CI** or **Signed Android release
(Obtainium) → Run workflow**, select `main` and `cachyos`. For releases,
enter the desired version, e.g. `v0.1.6` if it has not been published.
Existing queued runs retain their original runner; cancel obsolete queued
releases before starting the same tag manually. The existing signing secrets
and Obtainium release format are unchanged.

## Forgejo Actions (local runner)

See [Forgejo Actions setup](docs/forgejo-actions.md) to build debug and signed APKs
on a self-hosted Forgejo runner without changing the existing GitHub workflows.

## Signed releases / Obtainium
In **Settings → Secrets and variables → Actions → New repository secret**, reuse the same LYD development keystore used on other LYD apps:
- `ANDROID_KEYSTORE_BASE64` — base64-encoded JKS
- `ANDROID_KEYSTORE_PASSWORD` — keystore password
- `ANDROID_KEY_ALIAS` — `lyd-dev` (optional, defaults to that value)
- `ANDROID_KEY_PASSWORD` — key password

The alternate `ANDROID_SIGNING_KEYSTORE_BASE64`, `ANDROID_SIGNING_STORE_PASSWORD`, `ANDROID_SIGNING_KEY_ALIAS` and `ANDROID_SIGNING_KEY_PASSWORD` conventions are also accepted. Never commit secrets or keystores.

Run **Actions → Signed Android release (Obtainium) → Run workflow** on main with tag `v0.1.6`, push a new semver tag, or bump `release-version.txt` on main for an automatic signed release. The workflow tests/lints, signs, verifies the APK, publishes a universal APK and SHA256SUMS.txt to GitHub Releases. Semantic versions map to monotonic Android version codes. Increment versions for subsequent releases. Add this URL to Obtainium:

https://github.com/lydiaperspective/lyd-cam-mobile

Application ID: `com.lyd.cam`. The separate debug app (`com.lyd.cam.debug`) does not replace the signed release; use the original lyd-dev keystore for an update-compatible local release.

### Obtainium via a self-hosted Forgejo instance

You can use your Forgejo server as an alternative to GitHub Releases. Build on
your own runner and publish a signed release to a writable Forgejo repository.

1. In Forgejo, enable Actions under **Settings → Units → Overview**. Run
   **Runner Test (Forgejo)**, then **Android CI (Forgejo)** to verify the runner.
   Add the original Android signing secrets listed above under **Settings →
   Actions → Secrets** (not Variables).
2. Run **Actions → Signed Android release (Forgejo) → Run workflow** on
   `main`. Choose a new semantic version (e.g. `v0.1.6` if it has not already
   been used) or leave the tag blank to use `release-version.txt`. Set
   `publish=yes` to publish a release to Forgejo. Publishing requires a
   writable Forgejo repository, Releases enabled and a job token allowed to
   create releases. For a first test, use `publish=no` to get a signed artifact.
3. Verify the release appears in the Forgejo repository's **Releases** tab
   with a standalone APK (`lyd-cam-v<VERSION>-universal.apk`) and
   `SHA256SUMS.txt`. Obtainium cannot track workflow artifacts alone.
4. On the Android device, open Obtainium → **Add App**, enter the repository
   URL:

   **[https://forgejo.taild6fd2b.ts.net/lydia/lyd-cam-mobile](https://forgejo.taild6fd2b.ts.net/lydia/lyd-cam-mobile)**

   In **Override Source**, select **ForgeJo (Codeberg)**. This Forgejo instance
   is accessible through Tailscale; connect your device to the authorized tailnet.
   Leave prereleases disabled for stable updates, then add the app.
5. If the repo is private or the server requires login, use Obtainium 1.6.16
   or newer. In Forgejo, go to **User Settings → Applications** and create
   an access token limited to the intended repositories with `read:repository`
   permission; no write scopes or signing secrets are needed. Enter it in
   Obtainium's Forgejo token field/settings. Keep the token private.
6. For a private Tailscale deployment, keep Tailscale connected on the
   Android device when checking for updates or downloading APKs.

The signed app's package ID remains `com.lyd.cam`. The original `lyd-dev`
certificate and an increasing Android version code allow an installed GitHub-
distributed version to update in place from Forgejo. Edit or replace the
Obtainium tracking source rather than uninstalling the app; uninstalling
would remove app-private photos and catalog data.

#### GitHub pull mirrors and release availability

A pull mirror fetches commits, branches and tags periodically, not immediately
after each GitHub push. In Forgejo, use **Settings → Repository → Mirror
Settings → Synchronize Now** to queue an immediate sync, or set a shorter
interval such as `10m` if permitted by the administrator. Forgejo 17's default
mirror interval is 8 hours, with a default minimum of 10 minutes and a mirror
queue check every 10 minutes. See [Forgejo mirror documentation](https://forgejo.org/docs/v17.0/user/repo-mirror/)
and [mirror server settings](https://forgejo.org/docs/v17.0/admin/config-cheat-sheet/#mirror-mirror).

Pull mirroring does not continuously copy GitHub Release APK assets or Actions
secrets. If a read-only mirror cannot publish, create a separate writable
Forgejo repository for local releases; converting the mirror would stop
automatic pull synchronization. Do not enable push mirroring over an actively
developed GitHub repository without understanding its force-push behavior.

See [Obtainium app-tracking documentation](https://wiki.obtainium.imranr.dev/app_tracking/)
and [Forgejo access token scopes](https://forgejo.org/docs/v17.0/user/authentication/token-scope/)
for details.

## Immich storage provider (v0.1.2)

Settings → Storage providers → Immich accepts your server URL (including a
Tailscale HTTPS service or local LAN address) and an API key from your Immich
account. Use a dedicated key with account/server read, asset upload/read/view/
download, and album read/create/add-asset permissions. No server delete
permission is needed. The key is encrypted using Android Keystore; HTTPS is
required by default. HTTP requires explicitly enabling the insecure connection
option. System-trusted TLS certificates are required.

Open a gallery and tap the cloud icon to access its storage controls:

- **Back up now:** upload original photos, RAW files and videos, and add them to
  a private Immich album linked to that local gallery. Existing matching assets
  are reused through Immich's duplicate detection. Originals stay on the device.
- **Automatic backup:** per-gallery opt-in, only for unlocked galleries. Settings
  control unmetered networks, charging, pausing, and enabling new SD import
  galleries automatically. Android WorkManager schedules work when constraints
  are met and periodically (approximately 15 minutes or later); batches continue
  on later runs. Manual operations are not constrained by those preferences.
- **Move to Immich / free space:** after confirmation, each original is uploaded
  if needed, read back in full, and its SHA-256 and size verified against the
  local original. Only then is its local copy removed. Failures leave originals
  on-device. The app keeps its catalog and remote IDs.
- **Make available offline:** downloads originals and verifies them before
  restoring the local files. Remote-only photos and RAW previews use Immich
  previews with a bounded private cache; remote-only videos download a verified
  temporary original for playback. RAW originals are not converted.
- **Disconnect:** requires restoring any remote-only files first. Deleting
  galleries/files in LYD Cam does not delete the corresponding Immich albums
  or assets. Gallery locks prevent automatic uploads but cannot protect copies
  already on the server.

The provider contract and database mappings are separate from the gallery UI
and editing metadata, so future providers and RAW processing can use verified
original files. The first implementation is one-way backup plus remote access
and restore, not two-way reconciliation, importing pre-existing server albums,
cross-device catalog sync or server-side deletion. Local renames/moves do not
remove old server album memberships or rename existing server albums. A gallery
may contain a mixture of local and remote-only files. Keep an independent
backup of your Immich library and database.

### Device/server validation checklist

Before moving irreplaceable originals, test with a disposable gallery:
1. Connect with a dedicated key, then back up a JPEG, Canon CR2 and video.
2. Repeat backup; confirm no duplicate originals are created and the private
   album contains all assets.
3. Try moving the gallery when the server is unreachable; confirm files remain
   local. Reconnect, complete offload, open remote previews/video and restore
   offline; compare SHA-256 hashes with the original SD files.
4. Verify disconnect/change of server is blocked while remote-only files exist.
5. Verify a locked gallery does not auto-upload; confirm manual upload requires
   authentication and an explicit warning. Check auto-backup constraints and
   the import-date gallery setting.
6. Delete a disposable remote-only gallery in LYD Cam; confirm its Immich
   originals remain on the server.
