#!/usr/bin/env bash
# Builds SmukNet.apk on CachyOS/Arch. First run downloads the Android SDK (~600 MB)
# and Gradle; later runs take ~20-40 s.
#   ./build.sh           build SmukNet.apk
#   ./build.sh install   build and install on the phone over USB (USB debugging on)
set -euo pipefail
cd "$(dirname "$0")"

GRADLE_VER=8.11.1
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
CACHE="$HOME/.cache/smuknet"
CMDLINE_ZIP=commandlinetools-linux-11076708_latest.zip

# --- packages: JDK 17, unzip, curl
need=()
JAVA_HOME=""
for j in /usr/lib/jvm/java-17-openjdk /usr/lib/jvm/java-21-openjdk; do
    [ -x "$j/bin/java" ] && JAVA_HOME="$j" && break
done
[ -z "$JAVA_HOME" ] && need+=(jdk17-openjdk)
command -v unzip >/dev/null || need+=(unzip)
command -v curl >/dev/null || need+=(curl)
if [ ${#need[@]} -gt 0 ]; then
    echo "==> Installing: ${need[*]}"
    sudo pacman -S --needed --noconfirm "${need[@]}"
    JAVA_HOME=/usr/lib/jvm/java-17-openjdk
fi
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"

# --- Android SDK
SDKM="$SDK/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$SDKM" ]; then
    echo "==> Downloading Android command-line tools"
    mkdir -p "$CACHE" "$SDK/cmdline-tools"
    curl -fL -o "$CACHE/$CMDLINE_ZIP" "https://dl.google.com/android/repository/$CMDLINE_ZIP"
    rm -rf "$SDK/cmdline-tools/latest" "$CACHE/cmdline-tools"
    unzip -q "$CACHE/$CMDLINE_ZIP" -d "$CACHE"
    mv "$CACHE/cmdline-tools" "$SDK/cmdline-tools/latest"
fi
if [ ! -d "$SDK/platforms/android-35" ] || [ ! -d "$SDK/build-tools/35.0.0" ]; then
    echo "==> Installing Android SDK parts (one time)"
    yes | "$SDKM" --sdk_root="$SDK" --licenses >/dev/null || true
    "$SDKM" --sdk_root="$SDK" "platforms;android-35" "build-tools;35.0.0" "platform-tools"
fi
echo "sdk.dir=$SDK" > local.properties

# --- Gradle
GRADLE="$CACHE/gradle-$GRADLE_VER/bin/gradle"
if [ ! -x "$GRADLE" ]; then
    echo "==> Downloading Gradle $GRADLE_VER"
    mkdir -p "$CACHE"
    curl -fL -o "$CACHE/gradle.zip" "https://services.gradle.org/distributions/gradle-$GRADLE_VER-bin.zip"
    unzip -q -o "$CACHE/gradle.zip" -d "$CACHE"
    rm -f "$CACHE/gradle.zip"
fi

echo "==> Building"
"$GRADLE" assembleRelease --console=plain -q
cp app/build/outputs/apk/release/app-release.apk SmukNet.apk
echo "==> Done: $(pwd)/SmukNet.apk"

if [ "${1:-}" = "install" ]; then
    ADB="$SDK/platform-tools/adb"
    echo "==> Installing on phone"
    "$ADB" install -r SmukNet.apk
fi
