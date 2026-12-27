#!/bin/bash
# One-time: downloads the small set of build tools into ./sdk (about 100 MB). Needs: curl, unzip, java (JRE/JDK 8+).
# Sources: Google's Android repository (platform 22 android.jar, build-tools 33.0.2) and Maven Central (the ecj Java compiler).
set -euo pipefail; cd "$(dirname "$0")"; mkdir -p sdk/dl
case "$(uname -s)" in Darwin) OS=macosx;; Linux) OS=linux;; *) echo "Use macOS or Linux (or WSL on Windows)."; exit 1;; esac
command -v java >/dev/null || { echo "java not found: install any JRE/JDK 8 or newer first."; exit 1; }
[ -f sdk/dl/platform.zip ]    || curl -fL -o sdk/dl/platform.zip    https://dl.google.com/android/repository/android-22_r02.zip
[ -f sdk/dl/buildtools.zip ]  || curl -fL -o sdk/dl/buildtools.zip  "https://dl.google.com/android/repository/build-tools_r33.0.2-$OS.zip"
[ -f sdk/ecj.jar ]            || curl -fL -o sdk/ecj.jar            https://repo1.maven.org/maven2/org/eclipse/jdt/ecj/3.26.0/ecj-3.26.0.jar
rm -rf sdk/platform sdk/build-tools; mkdir -p sdk/platform sdk/build-tools
unzip -q -o sdk/dl/platform.zip   -d sdk/platform
unzip -q -o sdk/dl/buildtools.zip -d sdk/build-tools
# the zips contain one folder each (android-5.1.1 / android-13); find them instead of hard-coding
AJ=$(find sdk/platform -name android.jar | head -1); BT=$(dirname "$(find sdk/build-tools -name aapt2 | head -1)")
echo "android.jar: $AJ"; echo "build-tools: $BT"
echo "SDK ready. Next: ./build.sh"
