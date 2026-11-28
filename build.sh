#!/usr/bin/env bash
# Builds GlassTap.apk with the Android SDK command-line tools alone (no Gradle):
# aapt2 -> javac -> d8 -> zipalign -> apksigner.
#
# Needs: a JDK 17+ (JAVA_HOME, or java/javac on PATH), an Android SDK (ANDROID_HOME or ANDROID_SDK_ROOT) with
# "platforms;android-36" and any recent "build-tools", and Python 3 (to write the two tiny sound files once).
#
# Signing: with RELEASE_KEYSTORE, RELEASE_KEY_ALIAS and RELEASE_KEYSTORE_PASS set, the APK is signed with that key.
# Otherwise it is signed with the Android debug key (~/.android/debug.keystore, created if missing).
# Works on Linux, macOS and Windows (Git Bash).
set -euo pipefail
cd "$(dirname "$0")"

VERSION_CODE=4
VERSION_NAME=1.0
OUT_APK=GlassTap.apk

# ---- tools ----
EXE=""; case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) EXE=".exe"; unset MSYS_NO_PATHCONV ;; esac
if [ -n "${JAVA_HOME:-}" ]; then JAVA="$JAVA_HOME/bin/java"; JAVAC="$JAVA_HOME/bin/javac"; KEYTOOL="$JAVA_HOME/bin/keytool"
else JAVA=java; JAVAC=javac; KEYTOOL=keytool; fi
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[ -n "$SDK" ] && [ -d "$SDK" ] || { echo "Set ANDROID_HOME to your Android SDK" >&2; exit 1; }
BT="${BUILD_TOOLS:-$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)}"   # BUILD_TOOLS overrides
[ -n "$BT" ] || { echo "No build-tools in $SDK (sdkmanager \"build-tools;36.0.0\")" >&2; exit 1; }
AJ="${ANDROID_JAR:-$SDK/platforms/android-36/android.jar}"
[ -f "$AJ" ] || { echo "Missing $AJ (sdkmanager \"platforms;android-36\")" >&2; exit 1; }
PY=$(command -v python3 || command -v python)

OUT="build/run-$(date +%s)"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

[ -f res/raw/silence.wav ] && [ -f res/raw/tone.wav ] || "$PY" -I tools/make_sounds.py

echo "1/5 resources"
"$BT/aapt2$EXE" compile --dir res -o "$OUT/res.zip"
"$BT/aapt2$EXE" link -I "$AJ" --manifest AndroidManifest.xml --java "$OUT/gen" \
    --min-sdk-version 33 --target-sdk-version 35 --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
    -0 wav -o "$OUT/unsigned.apk" "$OUT/res.zip"

echo "2/5 compile"
SOURCES=(); while IFS= read -r -d '' f; do SOURCES+=("$f"); done < <(find src "$OUT/gen" -name '*.java' -print0)
"$JAVAC" -Xlint:all,-options -encoding UTF-8 -source 17 -target 17 -classpath "$AJ" -d "$OUT/classes" "${SOURCES[@]}"

echo "3/5 dex"
CLASSES=(); while IFS= read -r -d '' f; do CLASSES+=("$f"); done < <(find "$OUT/classes" -name '*.class' -print0)
"$JAVA" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 33 --lib "$AJ" \
    --output "$OUT/dex" "${CLASSES[@]}"

echo "4/5 package"
"$PY" -I -c "import sys, zipfile; z = zipfile.ZipFile(sys.argv[1], 'a', zipfile.ZIP_DEFLATED); z.write(sys.argv[2], 'classes.dex'); z.close()" \
    "$OUT/unsigned.apk" "$OUT/dex/classes.dex"
"$BT/zipalign$EXE" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

if [ -n "${RELEASE_KEYSTORE:-}" ]; then
    echo "5/5 sign (release key)"
    "$JAVA" -jar "$BT/lib/apksigner.jar" sign --ks "$RELEASE_KEYSTORE" --ks-key-alias "${RELEASE_KEY_ALIAS:?}" \
        --ks-pass env:RELEASE_KEYSTORE_PASS --key-pass env:RELEASE_KEYSTORE_PASS --out "$OUT_APK" "$OUT/aligned.apk"
else
    echo "5/5 sign (debug key)"
    KS="$HOME/.android/debug.keystore"
    if [ ! -f "$KS" ]; then
        mkdir -p "$HOME/.android"
        "$KEYTOOL" -genkeypair -keystore "$KS" -storepass android -keypass android -alias androiddebugkey \
            -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US" >/dev/null
    fi
    "$JAVA" -jar "$BT/lib/apksigner.jar" sign --ks "$KS" --ks-key-alias androiddebugkey \
        --ks-pass pass:android --key-pass pass:android --out "$OUT_APK" "$OUT/aligned.apk"
fi
"$JAVA" -jar "$BT/lib/apksigner.jar" verify "$OUT_APK"
rm -f "$OUT_APK.idsig"
echo "Built $(pwd)/$OUT_APK ($(wc -c < "$OUT_APK") bytes)"
