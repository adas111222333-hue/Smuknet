#!/usr/bin/env bash
# Builds SmukNet.apk on CachyOS/Arch. Reuses the Java / Android SDK / Gradle you
# already have (e.g. from GeoStamp); only downloads what's missing.
#   ./build.sh           build SmukNet.apk
#   ./build.sh install   build and install on the phone over USB (USB debugging on)
set -euo pipefail
cd "$(dirname "$0")"

GRADLE_VER=8.11.1
CACHE="$HOME/.cache/smuknet"
CMDLINE_ZIP=commandlinetools-linux-11076708_latest.zip

# --- Java: reuse whatever JDK 17/21 is there (e.g. from building GeoStamp)
JAVA_HOME="${JAVA_HOME:-}"
if [ -z "$JAVA_HOME" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
    JAVA_HOME=""
    for j in /usr/lib/jvm/java-17-openjdk /usr/lib/jvm/java-21-openjdk /opt/android-studio/jbr \
             "$HOME/android-studio/jbr" /usr/lib/jvm/default; do
        [ -x "$j/bin/java" ] && JAVA_HOME="$j" && break
    done
fi
need=()
[ -z "$JAVA_HOME" ] && need+=(jdk17-openjdk)
command -v unzip >/dev/null || need+=(unzip)
command -v curl >/dev/null || need+=(curl)
if [ ${#need[@]} -gt 0 ]; then
    echo "==> Installing: ${need[*]}"
    sudo pacman -S --needed --noconfirm "${need[@]}"
    [ -z "$JAVA_HOME" ] && JAVA_HOME=/usr/lib/jvm/java-17-openjdk
fi
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"
echo "==> Java: $JAVA_HOME"

# --- Android SDK: reuse an existing one if there is one
SDK=""
for d in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Android/Sdk" /opt/android-sdk "$HOME/android-sdk"; do
    [ -n "$d" ] && [ -d "$d/platforms" -o -d "$d/cmdline-tools" -o -d "$d/build-tools" ] && SDK="$d" && break
done
SDK="${SDK:-$HOME/Android/Sdk}"
echo "==> Android SDK: $SDK"

SDKM=""
for c in "$SDK"/cmdline-tools/latest/bin/sdkmanager "$SDK"/cmdline-tools/*/bin/sdkmanager "$SDK"/tools/bin/sdkmanager; do
    [ -x "$c" ] && SDKM="$c" && break
done
if [ ! -d "$SDK/platforms/android-35" ] || [ -z "$(ls -d "$SDK"/build-tools/3[4-9]* 2>/dev/null)" ]; then
    if [ -z "$SDKM" ]; then
        if [ -w "$(dirname "$SDK")" ] || [ -w "$SDK" ]; then :; else
            echo "!! $SDK isn't writable — run: sudo chown -R \$USER $SDK"; exit 1
        fi
        echo "==> Downloading Android command-line tools"
        mkdir -p "$CACHE" "$SDK/cmdline-tools"
        curl -fL -o "$CACHE/$CMDLINE_ZIP" "https://dl.google.com/android/repository/$CMDLINE_ZIP"
        rm -rf "$SDK/cmdline-tools/latest" "$CACHE/cmdline-tools"
        unzip -q "$CACHE/$CMDLINE_ZIP" -d "$CACHE"
        mv "$CACHE/cmdline-tools" "$SDK/cmdline-tools/latest"
        SDKM="$SDK/cmdline-tools/latest/bin/sdkmanager"
    fi
    echo "==> Adding Android 15 SDK parts (one time)"
    yes | "$SDKM" --sdk_root="$SDK" --licenses >/dev/null || true
    "$SDKM" --sdk_root="$SDK" "platforms;android-35" "build-tools;35.0.0" "platform-tools"
fi
echo "sdk.dir=$SDK" > local.properties

# --- Gradle: reuse one already downloaded (wrapper cache / system), else get it
GRADLE=""
for g in "$CACHE/gradle-$GRADLE_VER/bin/gradle" \
         $(ls -d "$HOME"/.gradle/wrapper/dists/gradle-8.{9,10,11,12,13,14}*/*/gradle-*/bin/gradle 2>/dev/null | sort -rV) \
         $(command -v gradle 2>/dev/null); do
    if [ -x "$g" ]; then
        v="$("$g" --version 2>/dev/null | sed -n 's/^Gradle \([0-9.]*\).*/\1/p')"
        maj="${v%%.*}"; min="${v#*.}"; min="${min%%.*}"
        if [ -n "$v" ] && { [ "$maj" -gt 8 ] || { [ "$maj" -eq 8 ] && [ "$min" -ge 9 ]; }; }; then GRADLE="$g"; break; fi
    fi
done
if [ -z "$GRADLE" ]; then
    echo "==> Downloading Gradle $GRADLE_VER"
    mkdir -p "$CACHE"
    curl -fL -o "$CACHE/gradle.zip" "https://services.gradle.org/distributions/gradle-$GRADLE_VER-bin.zip"
    unzip -q -o "$CACHE/gradle.zip" -d "$CACHE"
    rm -f "$CACHE/gradle.zip"
    GRADLE="$CACHE/gradle-$GRADLE_VER/bin/gradle"
fi
echo "==> Gradle: $GRADLE"

echo "==> Building"
"$GRADLE" assembleRelease --console=plain -q
cp app/build/outputs/apk/release/app-release.apk SmukNet.apk
echo "==> Done: $(pwd)/SmukNet.apk"

if [ "${1:-}" = "install" ]; then
    ADB="$SDK/platform-tools/adb"; [ -x "$ADB" ] || ADB="$(command -v adb)"
    echo "==> Installing on phone"
    "$ADB" install -r SmukNet.apk
fi
