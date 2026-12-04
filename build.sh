#!/bin/bash
# 无障碍保活 —— 手工构建脚本（不依赖 Gradle）
# 用法：./build.sh [install]
#
# 构建流程：先在 build.tmp 里完成全部步骤，成功后才原子替换 build/。
# 任何一步失败都不会破坏已有产物（旧版先 rm -rf build 再编译，JDK 一失效就等于删包）。
set -euo pipefail

PROJ="$(cd "$(dirname "$0")" && pwd)"
# Android SDK：优先 ANDROID_SDK_ROOT / ANDROID_HOME，其次常见默认路径
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [ -z "$SDK" ]; then
  for d in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk" "$HOME/android-sdk"; do
    if [ -d "$d" ]; then
      SDK="$d"
      break
    fi
  done
fi
BT="$SDK/build-tools/36.0.0"
PLATFORM="$SDK/platforms/android-35"
ANDROID_JAR="$PLATFORM/android.jar"
# JDK：优先环境变量 JAVA_HOME，其次 /usr/libexec/java_home，最后从 PATH 里的 javac 推导
if [ -z "${JAVA_HOME:-}" ]; then
  if [ -x "/usr/libexec/java_home" ]; then
    JAVA_HOME="$(/usr/libexec/java_home -v 17 2>/dev/null || /usr/libexec/java_home 2>/dev/null || true)"
  fi
  if [ -z "${JAVA_HOME:-}" ] && command -v javac >/dev/null 2>&1; then
    JAVA_HOME="$(cd "$(dirname "$(command -v javac)")/.." && pwd)"
  fi
fi
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
JAVAC="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
KEYTOOL="${JAVA_HOME:+$JAVA_HOME/bin/}keytool"

LIBS="$PROJ/libs/shizuku-api.jar:$PROJ/libs/shizuku-provider.jar:$PROJ/libs/shizuku-aidl.jar"

MIN_SDK=26
TARGET_SDK=35
VERSION_CODE=111
VERSION_NAME="1.1.1"
OUT="$PROJ/build"
TMP="$PROJ/build.tmp"
KS="$PROJ/keystore.jks"
# 签名口令：环境变量 > 本地 keystore.pass（不入库） > 内置测试口令
if [ -z "${KS_PASS:-}" ] && [ -f "$PROJ/keystore.pass" ]; then
  KS_PASS="$(tr -d '\r\n' < "$PROJ/keystore.pass")"
fi
KS_PASS="${KS_PASS:-android}"
KS_ALIAS="${KS_ALIAS:-keepalive}"

# ---------------------------------------------------------------- 前置校验
fail() {
  echo "错误：$*" >&2
  exit 1
}

[ -x "$JAVAC" ] || fail "找不到 javac：JAVA_HOME=${JAVA_HOME:-<未设置>}（可显式传 JAVA_HOME=...）"
[ -n "$SDK" ] || fail "找不到 Android SDK（请设置 ANDROID_SDK_ROOT 或 ANDROID_HOME）"
[ -f "$ANDROID_JAR" ] || fail "找不到 android.jar：$ANDROID_JAR（检查 ANDROID_SDK_ROOT / platforms/android-35）"
[ -x "$BT/aapt2" ] || fail "找不到 aapt2：$BT/aapt2"
[ -x "$BT/d8" ] || fail "找不到 d8：$BT/d8"
[ -x "$BT/zipalign" ] || fail "找不到 zipalign：$BT/zipalign"
[ -x "$BT/apksigner" ] || fail "找不到 apksigner：$BT/apksigner"
command -v zip >/dev/null 2>&1 || fail "缺少 zip 命令"

# build-tools 里的 d8 / apksigner 是脚本，需要通过 PATH 找到 java
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

cd "$PROJ"
rm -rf "$TMP"
mkdir -p "$TMP/res" "$TMP/gen" "$TMP/classes" "$TMP/dex"

echo "==> 0/7 环境：JDK $("$JAVA" -version 2>&1 | head -1)"

echo "==> 1/7 编译资源"
"$BT/aapt2" compile --dir res -o "$TMP/res.zip"

echo "==> 2/7 链接资源与清单"
# --replace-version：否则 manifest 里的 versionCode/versionName 会覆盖这里的参数
"$BT/aapt2" link \
  -o "$TMP/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  -R "$TMP/res.zip" \
  --java "$TMP/gen" \
  --min-sdk-version "$MIN_SDK" \
  --target-sdk-version "$TARGET_SDK" \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  --auto-add-overlay \
  --replace-version

echo "==> 3/7 编译 Java"
find src "$TMP/gen" -name '*.java' > "$TMP/sources.txt"
if ! "$JAVAC" -encoding UTF-8 -source 8 -target 8 -Xlint:-options \
  -bootclasspath "$ANDROID_JAR" -classpath "$ANDROID_JAR:$LIBS" \
  -d "$TMP/classes" @"$TMP/sources.txt" > "$TMP/javac.log" 2>&1; then
  cat "$TMP/javac.log"
  fail "javac 失败（日志：$TMP/javac.log）"
fi

echo "==> 4/7 dex"
find "$TMP/classes" -name '*.class' > "$TMP/classes.txt"
"$BT/d8" --release --min-api "$MIN_SDK" --lib "$ANDROID_JAR" \
  --output "$TMP/dex" @"$TMP/classes.txt" \
  "$PROJ/libs/shizuku-api.jar" "$PROJ/libs/shizuku-provider.jar" "$PROJ/libs/shizuku-aidl.jar"

echo "==> 5/7 打包"
cp "$TMP/unsigned.apk" "$TMP/unaligned.apk"
(cd "$TMP/dex" && zip -q -j "$TMP/unaligned.apk" classes.dex)
"$BT/zipalign" -f -p 4 "$TMP/unaligned.apk" "$TMP/aligned.apk"

echo "==> 6/7 签名"
if [ ! -f "$KS" ]; then
  "$KEYTOOL" -genkeypair -keystore "$KS" -alias "$KS_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=AccessibilityKeepAlive, O=Local, C=CN" >/dev/null 2>&1
  echo "    已生成签名库 keystore.jks（注意：换机重建会导致 adb install -r 签名冲突）"
fi
"$BT/apksigner" sign \
  --ks "$KS" --ks-key-alias "$KS_ALIAS" \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --out "$TMP/keepalive.apk" "$TMP/aligned.apk"

echo "==> 7/7 校验并落盘"
"$BT/apksigner" verify --print-certs "$TMP/keepalive.apk" > "$TMP/verify.txt" 2>&1 \
  || fail "apksigner verify 失败：$(cat "$TMP/verify.txt")"
head -3 "$TMP/verify.txt"

# 全部成功后才替换旧产物，避免构建失败把上一版 APK 一起删掉
rm -rf "$OUT"
mv "$TMP" "$OUT"
ls -lh "$OUT/keepalive.apk"

if [ "${1:-}" = "install" ]; then
  ADB="$SDK/platform-tools/adb"
  echo "==> 安装到设备"
  "$ADB" install -r "$OUT/keepalive.apk"
fi
