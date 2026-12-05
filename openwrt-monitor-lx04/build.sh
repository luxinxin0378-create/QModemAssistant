#!/bin/bash
# OpenWrt 监控 App 命令行构建脚本（无需 Gradle / Android Studio）
# 用法：bash build.sh   产物：OpenWrtMonitor.apk
set -e

PROJ="$(cd "$(dirname "$0")" && pwd)"
SRC="$PROJ/app/src/main"
OUT="$PROJ/build"

# ---------- 1) 定位 Android SDK（自动探测，可用 ANDROID_HOME 指定） ----------
if [ -n "$ANDROID_HOME" ] && [ -d "$ANDROID_HOME/platforms" ]; then
  SDK="$ANDROID_HOME"
elif [ -n "$ANDROID_SDK_ROOT" ] && [ -d "$ANDROID_SDK_ROOT/platforms" ]; then
  SDK="$ANDROID_SDK_ROOT"
else
  for c in \
    "$PROJ/android-sdk" \
    "$HOME/Android/Sdk" \
    "/opt/android-sdk" \
    "/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8b-381165094000/android-sdk"; do
    if [ -d "$c/platforms" ]; then SDK="$c"; break; fi
  done
fi
if [ -z "$SDK" ]; then
  echo "!! 找不到 Android SDK。请设置 ANDROID_HOME 指向含 platforms/ 与 build-tools/ 的 SDK 目录" >&2
  exit 1
fi

# 自动挑选可用的 build-tools 与 platform（>=34 优先）
BT="$(find "$SDK/build-tools" -maxdepth 1 -mindepth 1 -type d -printf '%f\n' 2>/dev/null | sort -V | tail -1)"
BT="$SDK/build-tools/$BT"
PLAT="$(find "$SDK/platforms" -maxdepth 1 -mindepth 1 -type d -printf '%f\n' 2>/dev/null | grep -o 'android-[0-9]*' | sort -t- -k2 -V | tail -1)"
AJAR="$SDK/platforms/$PLAT/android.jar"
echo "SDK=$SDK"
echo "build-tools=$BT"
echo "platform=$AJAR"
for f in "$BT/aapt2" "$BT/d8" "$BT/apksigner" "$BT/zipalign" "$AJAR"; do
  if [ ! -f "$f" ]; then echo "!! 缺少构建工具: $f" >&2; exit 1; fi
done

# ---------- 2) 准备 JDK ----------
if [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  export PATH="$JAVA_HOME/bin:$PATH"
elif [ -d "/root/.sdkman/candidates/java/current/bin" ]; then
  export PATH="/root/.sdkman/candidates/java/current/bin:$PATH"
fi

echo "==> 清理"
rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/gen" "$OUT/classes" "$OUT/dex"
mkdir -p "$SRC/res/drawable" "$PROJ/app/libs"

# ---------- 3) 还原桌面图标（从 base64；仓库里不存二进制） ----------
ICON="$SRC/res/drawable/ic_launcher.png"
if [ ! -f "$ICON" ] && [ -f "$PROJ/repo_assets/ic_launcher.png.b64" ]; then
  echo "==> 从 base64 还原桌面图标"
  base64 -d "$PROJ/repo_assets/ic_launcher.png.b64" > "$ICON"
fi

# ---------- 4) 准备 JSch SSH 库（优先用自带，否则从阿里云镜像下载） ----------
JSCH="$PROJ/app/libs/jsch.jar"
if [ ! -f "$JSCH" ]; then
  echo "==> 下载 JSch SSH 库"
  MIRRORS=(
    "https://maven.aliyun.com/repository/public/com/jcraft/jsch/0.1.55/jsch-0.1.55.jar"
    "https://repo1.maven.org/maven2/com/jcraft/jsch/0.1.55/jsch-0.1.55.jar"
  )
  for url in "${MIRRORS[@]}"; do
    if curl -fsSL --max-time 30 "$url" -o "$JSCH"; then
      echo "下载成功: $url"; break
    fi
  done
fi
if [ ! -f "$JSCH" ] || [ ! -s "$JSCH" ]; then
  echo "!! JSch 下载失败，请手动放一份 jsch.jar 到 app/libs/" >&2; exit 1
fi

echo "==> 1/6 aapt2 编译资源"
"$BT/aapt2" compile --dir "$SRC/res" -o "$OUT/compiled/res.zip"

echo "==> 2/6 aapt2 link 生成 R.java 与资源包"
"$BT/aapt2" link \
  -I "$AJAR" \
  --manifest "$SRC/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --min-sdk-version 21 \
  --target-sdk-version 34 \
  -o "$OUT/base.apk" \
  "$OUT/compiled/res.zip"

echo "==> 3/6 javac 编译 Java 源码"
find "$SRC/java" "$OUT/gen" -name "*.java" > "$OUT/sources.txt"
JAVAC_LOG="$OUT/javac.log"
if ! javac -source 8 -target 8 -encoding UTF-8 \
  -cp "$AJAR:$JSCH" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt" >"$JAVAC_LOG" 2>&1; then
  echo "!! javac 编译失败:"
  cat "$JAVAC_LOG"
  exit 1
fi
grep -v "bootstrap class path\|deprecat\|obsolete" "$JAVAC_LOG" || true

echo "==> 4/6 d8 生成 classes.dex (含 JSch SSH 库)"
find "$OUT/classes" -name "*.class" > "$OUT/classlist.txt"
"$BT/d8" --lib "$AJAR" --min-api 21 \
  --output "$OUT/dex" \
  @"$OUT/classlist.txt" "$JSCH"

echo "==> 5/6 打包 dex 进 APK"
cd "$OUT/dex"
zip -q "$OUT/base.apk" classes.dex
cd "$PROJ"
"$BT/zipalign" -f -p 4 "$OUT/base.apk" "$OUT/aligned.apk"

echo "==> 6/6 签名 (固定keystore, 保证可覆盖安装)"
KS="$PROJ/app/debug.jks"
if [ ! -f "$KS" ]; then
  echo "首次生成签名密钥(仅此一次，之后复用): $KS"
  keytool -genkeypair -v -keystore "$KS" \
    -alias owm -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass 123456 -keypass 123456 \
    -dname "CN=OpenWrtMonitor, OU=Dev, O=XiaoAi, L=CN, ST=CN, C=CN" >/dev/null 2>&1
else
  echo "复用已有签名密钥: $KS"
fi

"$BT/apksigner" sign \
  --ks "$KS" \
  --ks-key-alias owm \
  --ks-pass pass:123456 \
  --key-pass pass:123456 \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --out "$PROJ/OpenWrtMonitor.apk" \
  "$OUT/aligned.apk"

echo "==> 校验"
"$BT/apksigner" verify --print-certs "$PROJ/OpenWrtMonitor.apk" | head -5
ls -lh "$PROJ/OpenWrtMonitor.apk"
echo "==> 完成: $PROJ/OpenWrtMonitor.apk"
