#!/bin/bash
# 无障碍保活 —— 构建脚本（Gradle + MDC-Android Material 3）
# 用法：./build.sh [install]
set -euo pipefail

PROJ="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [ -z "$SDK" ]; then
  for d in "$HOME/android-sdk" "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do
    if [ -d "$d" ]; then
      SDK="$d"
      break
    fi
  done
fi
[ -n "$SDK" ] || { echo "错误：找不到 Android SDK（请设置 ANDROID_SDK_ROOT 或 ANDROID_HOME）" >&2; exit 1; }
export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"

if [ -z "${JAVA_HOME:-}" ]; then
  if [ -x "/usr/libexec/java_home" ]; then
    JAVA_HOME="$(/usr/libexec/java_home -v 17 2>/dev/null || /usr/libexec/java_home 2>/dev/null || true)"
  fi
fi
[ -n "${JAVA_HOME:-}" ] && export JAVA_HOME

KS="$PROJ/keystore.jks"
if [ -z "${KS_PASS:-}" ] && [ -f "$PROJ/keystore.pass" ]; then
  KS_PASS="$(tr -d '\r\n' < "$PROJ/keystore.pass")"
fi
KS_PASS="${KS_PASS:-android}"
KS_ALIAS="${KS_ALIAS:-keepalive}"
if [ ! -f "$KS" ]; then
  KEYTOOL="${JAVA_HOME:+$JAVA_HOME/bin/}keytool"
  "$KEYTOOL" -genkeypair -keystore "$KS" -alias "$KS_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=AccessibilityKeepAlive, O=Local, C=CN" >/dev/null 2>&1
  echo "已生成签名库 keystore.jks"
fi

GRADLE_CMD=""
if [ -x "$PROJ/gradlew" ]; then
  GRADLE_CMD="$PROJ/gradlew"
elif command -v gradle >/dev/null 2>&1; then
  GRADLE_CMD="$(command -v gradle)"
else
  GRADLE_CMD="$(find "$HOME/.gradle/wrapper/dists/gradle-8.11.1-bin" -name "gradle" -type f 2>/dev/null | head -n 1 || true)"
fi
[ -n "$GRADLE_CMD" ] || { echo "错误：找不到 gradlew 或 gradle 8.11.1" >&2; exit 1; }

cd "$PROJ"
"$GRADLE_CMD" assembleRelease

APK_SRC="$PROJ/build/outputs/apk/release/AccessibilityKeeper-release.apk"
if [ ! -f "$APK_SRC" ]; then
  APK_SRC="$(find "$PROJ/build/outputs/apk/release" -name "*.apk" | head -n 1)"
fi
cp "$APK_SRC" "$PROJ/build/keepalive.apk"
ls -lh "$PROJ/build/keepalive.apk"

if [ "${1:-}" = "install" ]; then
  ADB="$SDK/platform-tools/adb"
  echo "==> 安装到设备"
  "$ADB" install -r "$PROJ/build/keepalive.apk"
fi
