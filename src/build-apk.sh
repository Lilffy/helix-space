#!/bin/bash
# 手工打包 APK（绕开 Gradle 守护进程：本沙箱会劫持 Java 进程的回环连接，
# 守护进程协议收到 "muse:" 横幅后握手失败；aapt2/javac/d8 均为单进程工具，不受影响）
set -e
ROOT=$HOME/workspace/note-app-android
export JAVA_HOME=$HOME/tools/jdk-17
export PATH=$JAVA_HOME/bin:$PATH
BT=$HOME/tools/android-sdk/build-tools/35.0.0
AJAR=$HOME/tools/android-sdk/platforms/android-35/android.jar
SRC=$ROOT/android/app/src/main
OUT=$ROOT/build-manual
rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen"

# 同步 Web 应用（含 pdf.js vendor 目录）
cp "$ROOT"/app-web/index.html "$ROOT"/app-web/browser-home.html "$ROOT"/app-web/app.css "$ROOT"/app-web/store.js "$ROOT"/app-web/clipper.js "$ROOT"/app-web/ink-core.js "$ROOT"/app-web/ink.js "$ROOT"/app-web/app.js "$ROOT"/app-web/dict.js "$ROOT"/app-web/LICENSE-ecdict.txt "$SRC/assets/www/"
rm -rf "$SRC/assets/www/vendor"; cp -r "$ROOT"/app-web/vendor "$SRC/assets/www/vendor"
rm -rf "$SRC/assets/www/img"; cp -r "$ROOT"/app-web/img "$SRC/assets/www/img"

# debug 签名密钥（不存在才生成）
KS=$ROOT/debug.keystore
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias androiddebugkey -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass android -keypass android -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

# 1) aapt2 链接：清单 + 资源（图标）+ assets 进包
"$BT/aapt2" compile --dir "$SRC/res" -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$AJAR" \
  --manifest "$SRC/AndroidManifest.xml" -A "$SRC/assets" -R "$OUT/res.zip" --java "$OUT/gen" \
  --min-sdk-version 26 --target-sdk-version 35 --version-code 453 --version-name 1.8.236

# 2) 编译 Java
javac -encoding UTF-8 -cp "$AJAR" -d "$OUT/classes" $(find "$SRC/java" -name '*.java') $(find "$OUT/gen" -name '*.java')

# 3) 转 dex
"$BT/d8" --lib "$AJAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

# 4) dex 入包、对齐、签名
(cd "$OUT/dex" && zip -q -X "../unsigned.apk" classes.dex)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out "$ROOT/notes-app.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify "$ROOT/notes-app.apk"
echo "APK OK: $ROOT/notes-app.apk ($(du -h "$ROOT/notes-app.apk" | cut -f1))"
"$BT/aapt2" dump badging "$ROOT/notes-app.apk" | head -1
