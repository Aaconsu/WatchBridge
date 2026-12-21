#!/bin/bash
# WatchBridge 安卓端构建脚本（无 gradle：aapt2 + javac + d8 + 签名）
set -e
BT="$LOCALAPPDATA/Android/Sdk/build-tools/35.0.0"
AJAR="$LOCALAPPDATA/Android/Sdk/platforms/android-35/android.jar"
JAVAC="/c/Program Files/Eclipse Adoptium/jdk-17.0.21.10002-hotspot/bin/javac"
SIGNER=/c/Users/tom/Downloads/tools/uber-apk-signer.jar
PROJ="$(cd "$(dirname "$0")" && pwd)"
APP="$PROJ/app"
OUT="$PROJ/out"
DIST="$PROJ/../dist"

rm -rf "$OUT" && mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"
mkdir -p "$DIST"

echo "[1/6] aapt2 compile"
"$BT/aapt2.exe" compile --dir "$APP/res" -o "$OUT/res.zip"

echo "[2/6] aapt2 link"
"$BT/aapt2.exe" link -o "$OUT/base.apk" \
  -I "$AJAR" \
  --manifest "$APP/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --auto-add-overlay \
  "$OUT/res.zip" \
  --min-sdk-version 21 --target-sdk-version 28 \
  --version-code 1 --version-name 1.0

echo "[3/6] javac"
"$JAVAC" -source 8 -target 8 -nowarn -encoding UTF-8 \
  -classpath "$AJAR" \
  -d "$OUT/classes" \
  "$APP"/src/com/tom/watchbridge/*.java 2>&1 | grep -v "bootstrap class path\|deprecat\|source value 8\|target value 8\|已过时\|过时" || true

CLASS_COUNT=$(find "$OUT/classes" -name "*.class" | wc -l)
if [ "$CLASS_COUNT" -eq 0 ]; then echo "javac 没有产出 class 文件，编译失败"; exit 1; fi
echo "    编译产出 $CLASS_COUNT 个 class"

echo "[4/6] d8"
"$BT/d8.bat" --release --lib "$AJAR" --min-api 21 --output "$OUT/dex" $(find "$OUT/classes" -name "*.class")

echo "[5/6] 打包 + zipalign"
cd "$OUT"
cp base.apk unsigned.apk
python - << 'PYEOF'
import zipfile
z = zipfile.ZipFile('unsigned.apk', 'a')
z.write('dex/classes.dex', 'classes.dex')
z.close()
PYEOF
"$BT/zipalign.exe" -f 4 unsigned.apk aligned.apk

echo "[6/6] 签名"
java -jar "$SIGNER" --apks aligned.apk --out signed
cp "$OUT"/signed/*-signed.apk "$DIST/WatchBridge-android.apk" 2>/dev/null || cp "$OUT"/signed/*.apk "$DIST/WatchBridge-android.apk"
ls -la "$DIST/WatchBridge-android.apk"
echo "BUILD DONE"
