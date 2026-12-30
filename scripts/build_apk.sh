#!/usr/bin/env bash
# Сборка APK без Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# Использует только Android SDK (platforms + build-tools) и JDK, которые уже есть
# на машинах Codemagic (и в Android Studio).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP="$ROOT/app"
BUILD="$ROOT/build"
mkdir -p "$BUILD"

echo "==> project: $ROOT"

# --- 1. Android SDK ---------------------------------------------------------
SDK=""
for d in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Library/Android/sdk" \
         /usr/local/share/android-sdk /opt/android-sdk /opt/android /usr/lib/android-sdk; do
  if [ -n "$d" ] && [ -d "$d" ]; then SDK="$d"; break; fi
done
if [ -z "$SDK" ]; then
  echo "Android SDK не найден (ANDROID_HOME/ANDROID_SDK_ROOT)"; exit 1
fi
echo "==> SDK: $SDK"

PLATFORM_DIR="$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1 || true)"
BT_DIR="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1 || true)"
if [ -z "$PLATFORM_DIR" ] || [ -z "$BT_DIR" ]; then
  echo "В SDK нет platforms или build-tools: platform=$PLATFORM_DIR bt=$BT_DIR"; exit 1
fi
ANDROID_JAR="$PLATFORM_DIR/android.jar"
AAPT2="$BT_DIR/aapt2"
D8="$BT_DIR/d8"
ZIPALIGN="$BT_DIR/zipalign"
APKSIGNER="$BT_DIR/apksigner"
echo "==> platform: $PLATFORM_DIR"
echo "==> build-tools: $BT_DIR"

# --- 2. JDK -----------------------------------------------------------------
JAVAC="$(command -v javac || true)"
KEYTOOL="$(command -v keytool || true)"
if [ -z "$JAVAC" ] && [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then JAVAC="$JAVA_HOME/bin/javac"; fi
if [ -z "$KEYTOOL" ] && [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/keytool" ]; then KEYTOOL="$JAVA_HOME/bin/keytool"; fi
if [ -z "$JAVAC" ]; then echo "javac не найден"; exit 1; fi
"$JAVAC" -version

# --- 3. Ресурсы (aapt2) -----------------------------------------------------
rm -f "$BUILD/res.zip" "$BUILD/base.apk" "$BUILD/unsigned.apk" "$BUILD/aligned.apk"
"$AAPT2" compile --dir "$APP/res" -o "$BUILD/res.zip"
"$AAPT2" link -o "$BUILD/base.apk" -I "$ANDROID_JAR" --manifest "$APP/AndroidManifest.xml" "$BUILD/res.zip"
echo "==> resources ok"

# --- 4. Java -> class ---------------------------------------------------------
rm -rf "$BUILD/classes" && mkdir -p "$BUILD/classes"
find "$APP/java" -name "*.java" > "$BUILD/sources.txt"
"$JAVAC" -encoding UTF-8 -source 11 -target 11 -classpath "$ANDROID_JAR" -d "$BUILD/classes" @"$BUILD/sources.txt" 2>&1 | grep -v "bootstrap class path" || true
if [ ! -f "$BUILD/classes/com/towerbot/MainActivity.class" ]; then echo "javac failed"; exit 1; fi
echo "==> java ok"

# --- 5. class -> classes.dex (d8) ---------------------------------------------
rm -rf "$BUILD/dex" && mkdir -p "$BUILD/dex"
CLASSES="$(find "$BUILD/classes" -name "*.class")"
"$D8" --release --lib "$ANDROID_JAR" --min-api 26 --output "$BUILD/dex" $CLASSES
ls -la "$BUILD/dex/classes.dex"
echo "==> dex ok"

# --- 6. Упаковка и выравнивание -----------------------------------------------
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
( cd "$BUILD/dex" && zip -q -j "$BUILD/unsigned.apk" classes.dex )
"$ZIPALIGN" -f 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

# --- 7. Подпись (debug-ключ) ---------------------------------------------------
KS="$BUILD/debug.keystore"
if [ ! -f "$KS" ]; then
  "$KEYTOOL" -genkeypair -keystore "$KS" -storepass android -keypass android \
      -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
OUT="$ROOT/TowerAutoPlayer.apk"
"$APKSIGNER" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android --out "$OUT" "$BUILD/aligned.apk"
"$APKSIGNER" verify --print-certs "$OUT" | head -5
ls -la "$OUT"
echo "==> APK готов: $OUT"
