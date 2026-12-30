#!/usr/bin/env bash
# Build LYD Cam on Linux without GitHub Actions or Android Studio.
set -euo pipefail

usage() {
    cat <<'HELP'
Usage: bash build-local.sh [--check] [--install] [--release] [--sdk-only]

Default: build an independently installable LYD Cam (Debug) APK.
  --check      Also run unit tests and Android lint.
  --install    Install/update the built APK on an authorized ADB device.
  --release    Build a locally signed release using your existing lyd-dev JKS.
               Prompts for the keystore path/passwords if not set in the environment.
  --sdk-only   Install/check the Android SDK, without building the app.
  --help       Show this message.

Requires JDK 17, curl, unzip, and standard Linux utilities.
CachyOS: sudo pacman -S --needed jdk17-openjdk git curl unzip
SDK path: ANDROID_HOME, ANDROID_SDK_ROOT, or ~/.android/lyd-cam-sdk
          (an existing local.properties sdk.dir is respected).
The first run downloads tools/dependencies and asks you to accept SDK licenses.
HELP
}
die() { printf 'Error: %s\n' "$*" >&2; exit 1; }
variant=debug
checks=false
install=false
sdk_only=false
for option in "$@"; do
    case "$option" in
        --check) checks=true ;;
        --install) install=true ;;
        --release) variant=release ;;
        --sdk-only) sdk_only=true ;;
        -h|--help) usage; exit 0 ;;
        *) usage >&2; die "Unknown option: $option" ;;
    esac
done
if "$sdk_only" && { "$checks" || "$install" || [[ "$variant" == release ]]; }; then
    die "--sdk-only cannot be combined with build options."
fi
[[ "$(uname -s)" == Linux && "$(uname -m)" == x86_64 ]] || die "This setup script supports x86_64 Linux. Other systems can use the Gradle wrapper with an installed Android SDK."
[[ "$(id -u)" != 0 ]] || die "Run this script as your normal user, not root."
cd "$(dirname -- "${BASH_SOURCE[0]}")"
[[ -f gradlew && -f gradle/wrapper/gradle-wrapper.jar ]] || die "Download or clone the complete repository, including the Gradle wrapper."
for tool in curl unzip sha256sum realpath; do
    command -v "$tool" >/dev/null || die "Missing $tool. Install the prerequisites listed in --help."
done

# Select Java 17 on CachyOS without changing the system-wide Java selection.
if [[ -z "${JAVA_HOME:-}" && -x /usr/lib/jvm/java-17-openjdk/bin/javac ]]; then
    export JAVA_HOME=/usr/lib/jvm/java-17-openjdk
fi
if [[ -z "${JAVA_HOME:-}" ]]; then
    javac_path="$(command -v javac || true)"
    [[ -n "$javac_path" ]] || die "JDK 17 not found. Install jdk17-openjdk."
    export JAVA_HOME="$(dirname "$(dirname "$(realpath "$javac_path")")")"
fi
[[ -x "$JAVA_HOME/bin/java" && -x "$JAVA_HOME/bin/javac" ]] || die "JAVA_HOME is not a JDK: $JAVA_HOME"
java_version="$("$JAVA_HOME/bin/java" -version 2>&1)"
[[ "$java_version" =~ version[[:space:]]\"17([.\"]|$) ]] || die "JDK 17 required. Set JAVA_HOME=/usr/lib/jvm/java-17-openjdk and retry."
export PATH="$JAVA_HOME/bin:$PATH"

# Gradle gives local.properties precedence. Do not overwrite a developer's SDK settings.
local_sdk=""
if [[ -f local.properties ]]; then
    local_sdk="$(sed -n 's/^[[:space:]]*sdk\.dir[[:space:]]*=[[:space:]]*//p' local.properties | tail -n 1)"
fi
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-${local_sdk:-$HOME/.android/lyd-cam-sdk}}}"
sdk="$(realpath -m "$sdk")"
if [[ -n "$local_sdk" && "$(realpath -m "$local_sdk")" != "$sdk" ]]; then
    die "local.properties points to $local_sdk but the environment points to $sdk. Make these SDK paths agree, or remove the stale local.properties file."
fi
export ANDROID_HOME="$sdk" ANDROID_SDK_ROOT="$sdk"
export PATH="$sdk/platform-tools:$PATH"
printf 'JDK: %s\nAndroid SDK: %s\n' "$JAVA_HOME" "$sdk"

# Only fetch missing packages. An existing complete (even read-only) SDK can be reused.
packages=()
[[ -f "$sdk/platforms/android-35/android.jar" ]] || packages+=("platforms;android-35")
[[ -x "$sdk/build-tools/35.0.0/apksigner" && -x "$sdk/build-tools/35.0.0/aapt2" ]] || packages+=("build-tools;35.0.0")
[[ -x "$sdk/platform-tools/adb" ]] || packages+=("platform-tools")
if (( ${#packages[@]} > 0 )); then
    mkdir -p "$sdk" || die "Cannot create $sdk. Use a user-writable ANDROID_HOME."
    [[ -w "$sdk" ]] || die "SDK is not writable: $sdk. Set ANDROID_HOME to a writable directory."
    sdkmanager=""
    for candidate in "$sdk/cmdline-tools/latest/bin/sdkmanager" "$sdk"/cmdline-tools/*/bin/sdkmanager; do
        if [[ -x "$candidate" ]]; then sdkmanager="$candidate"; break; fi
    done
    if [[ -z "$sdkmanager" ]]; then
        # Pinned Google Android command-line tools rev 19.0, verified before extraction.
        tools_zip=commandlinetools-linux-13114758_latest.zip
        tools_sha256=7ec965280a073311c339e571cd5de778b9975026cfcbe79f2b1cdcb1e15317ee
        [[ "$tools_sha256" =~ ^[0-9a-f]{64}$ ]] || die "Invalid pinned SDK checksum."
        printf '\nAndroid SDK tools are missing. Review the Android SDK terms at:\n'
        printf 'https://developer.android.com/studio#command-tools\n'
        read -r -p 'Download the official Android SDK tools? [y/N] ' answer
        [[ "$answer" =~ ^[Yy]([Ee][Ss])?$ ]] || die "SDK download cancelled."
        tmp="$(mktemp -d "$sdk/.lyd-bootstrap.XXXXXXXX")"
        trap 'rm -rf -- "$tmp"' EXIT
        curl --fail --location --retry 3 --proto '=https' --tlsv1.2 \
            "https://dl.google.com/android/repository/$tools_zip" -o "$tmp/$tools_zip"
        (cd "$tmp"; printf '%s  %s\n' "$tools_sha256" "$tools_zip" | sha256sum --check)
        unzip -q "$tmp/$tools_zip" -d "$tmp/extracted"
        dest="$sdk/cmdline-tools/19.0"
        mkdir -p "$sdk/cmdline-tools"
        [[ ! -e "$dest" ]] || die "Incomplete tools directory $dest exists. Move it aside and retry."
        mv "$tmp/extracted/cmdline-tools" "$dest"
        sdkmanager="$dest/bin/sdkmanager"
        rm -rf -- "$tmp"
        trap - EXIT
    fi
    printf '\nReview and accept the Android SDK licenses when prompted.\n'
    "$sdkmanager" --sdk_root="$sdk" --licenses
    "$sdkmanager" --sdk_root="$sdk" --install "${packages[@]}"
fi
[[ -f "$sdk/platforms/android-35/android.jar" && -x "$sdk/build-tools/35.0.0/apksigner" && -x "$sdk/build-tools/35.0.0/aapt2" && -x "$sdk/platform-tools/adb" ]] || die "Required Android SDK packages were not installed."
if "$sdk_only"; then printf 'Android SDK is ready at %s\n' "$sdk"; exit 0; fi

gradle_args=(--no-daemon)
if [[ "$variant" == release ]]; then
    # Use the same version mapping and alias as GitHub Releases.
    tag="$(tr -d '\r\n' < release-version.txt)"
    [[ "$tag" =~ ^v(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})$ ]] || die "Invalid version in release-version.txt."
    version_code=$(( BASH_REMATCH[1]*1000000 + BASH_REMATCH[2]*1000 + BASH_REMATCH[3] ))
    (( version_code >= 1 && version_code <= 2100000000 )) || die "Version code outside Android range."
    if [[ -z "${ANDROID_KEYSTORE_PATH:-}" ]]; then
        read -r -p 'Path to your original lyd-dev keystore (.jks): ' ANDROID_KEYSTORE_PATH
    fi
    if [[ "$ANDROID_KEYSTORE_PATH" == '~/'* ]]; then
        ANDROID_KEYSTORE_PATH="$HOME/${ANDROID_KEYSTORE_PATH:2}"
    fi
    [[ -f "$ANDROID_KEYSTORE_PATH" ]] || die "Keystore not found. Use the original lyd-dev signing key."
    ANDROID_KEYSTORE_PATH="$(realpath "$ANDROID_KEYSTORE_PATH")"
    if [[ -z "${ANDROID_KEYSTORE_PASSWORD:-}" ]]; then
        read -r -s -p 'Keystore password: ' ANDROID_KEYSTORE_PASSWORD; printf '\n'
    fi
    if [[ -z "${ANDROID_KEY_PASSWORD:-}" ]]; then
        read -r -s -p 'lyd-dev key password: ' ANDROID_KEY_PASSWORD; printf '\n'
    fi
    [[ -n "$ANDROID_KEYSTORE_PASSWORD" && -n "$ANDROID_KEY_PASSWORD" ]] || die "Signing passwords are required."
    export ANDROID_KEYSTORE_PATH ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_PASSWORD
    export ANDROID_KEY_ALIAS=lyd-dev
    gradle_args+=("-PreleaseVersionCode=$version_code" "-PreleaseVersionName=${tag#v}")
    if "$checks"; then gradle_args+=(:app:testDebugUnitTest :app:lintRelease); fi
    gradle_args+=(:app:assembleRelease)
else
    # Debug builds deliberately use only the generated local debug signing key.
    unset ANDROID_KEYSTORE_PATH ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_PASSWORD ANDROID_KEY_ALIAS
    if "$checks"; then gradle_args+=(:app:testDebugUnitTest :app:lintDebug); fi
    gradle_args+=(:app:assembleDebug)
fi
bash ./gradlew "${gradle_args[@]}"
unset ANDROID_KEYSTORE_PATH ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_PASSWORD ANDROID_KEY_ALIAS
apk="$PWD/app/build/outputs/apk/$variant/app-$variant.apk"
[[ -f "$apk" ]] || die "Expected APK not found: $apk"
"$sdk/build-tools/35.0.0/apksigner" verify --verbose "$apk"
printf '\nAPK ready:\n%s\n\n' "$apk"
if "$install"; then
    # Respect ANDROID_SERIAL if multiple devices are connected. Never uninstall an app.
    "$sdk/platform-tools/adb" install -r "$apk"
fi
