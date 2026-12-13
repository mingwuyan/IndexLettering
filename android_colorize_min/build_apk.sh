#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="/workspace/android_colorize_min"
TOOLS_DIR="/workspace/tools"
SDK_DIR="/workspace/android-sdk"
OUTPUT_DIR="/workspace"

echo "==> 检查基础命令"
MISSING=()
for cmd in curl unzip tar; do
    if ! command -v "$cmd" >/dev/null 2>&1; then
        MISSING+=("$cmd")
    fi
done
if [ "${#MISSING[@]}" -gt 0 ]; then
    echo "安装缺失命令: ${MISSING[*]}"
    apt-get update -qq
    apt-get install -y -qq "${MISSING[@]}"
fi

echo "==> 检查 JDK 17"
JDK_HOME=""
for d in "$TOOLS_DIR"/jdk-17*; do
    if [ -x "$d/bin/java" ]; then
        JDK_HOME="$d"
        break
    fi
done
if [ -z "$JDK_HOME" ]; then
    echo "未找到 JDK 17，开始下载 Temurin JDK 17..."
    mkdir -p "$TOOLS_DIR"
    curl -L --fail --silent --show-error \
        -o "$TOOLS_DIR/jdk17.tar.gz" \
        'https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse'
    tar -xzf "$TOOLS_DIR/jdk17.tar.gz" -C "$TOOLS_DIR"
    for d in "$TOOLS_DIR"/jdk-17*; do
        if [ -x "$d/bin/java" ]; then
            JDK_HOME="$d"
            break
        fi
    done
fi
export JAVA_HOME="$JDK_HOME"
export PATH="$JAVA_HOME/bin:$PATH"
echo "JDK: $JAVA_HOME"

echo "==> 检查 Android SDK 命令行工具"
SDKMANAGER="$SDK_DIR/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$SDKMANAGER" ]; then
    echo "未找到 sdkmanager，开始下载 Android 命令行工具..."
    mkdir -p "$SDK_DIR/cmdline-tools" "$TOOLS_DIR/cmdline-extract"
    curl -L --fail --silent --show-error \
        -o "$TOOLS_DIR/cmdline-tools.zip" \
        'https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip'
    rm -rf "$TOOLS_DIR/cmdline-extract"/*
    unzip -q "$TOOLS_DIR/cmdline-tools.zip" -d "$TOOLS_DIR/cmdline-extract"
    rm -rf "$SDK_DIR/cmdline-tools/latest"
    mv "$TOOLS_DIR/cmdline-extract/cmdline-tools" "$SDK_DIR/cmdline-tools/latest"
fi

export ANDROID_HOME="$SDK_DIR"
export ANDROID_SDK_ROOT="$SDK_DIR"

echo "==> 接受 Android SDK 许可"
yes | "$SDKMANAGER" --licenses >/dev/null 2>&1 || true

echo "==> 安装/检查 Android SDK 组件"
"$SDKMANAGER" --install \
    'platforms;android-35' \
    'build-tools;35.0.0' \
    'platform-tools' >/dev/null

printf 'sdk.dir=%s\n' "$SDK_DIR" > "$PROJECT_DIR/local.properties"

cd "$PROJECT_DIR"
chmod +x gradlew

if [ ! -f gradle/wrapper/gradle-wrapper.jar ]; then
    echo "==> 下载 Gradle Wrapper JAR"
    curl -L --fail --silent --show-error \
        -o gradle/wrapper/gradle-wrapper.jar \
        'https://raw.githubusercontent.com/gradle/gradle/v8.9.0/gradle/wrapper/gradle-wrapper.jar'
fi

if [ ! -f app/release.jks ]; then
    echo "错误: 缺少仓库内的发布签名 app/release.jks" >&2
    exit 1
fi
echo "==> 使用仓库内签名 app/release.jks"

echo "==> 构建 Debug 和 Release APK"
./gradlew assembleDebug assembleRelease --no-daemon

DEBUG_APK="$PROJECT_DIR/app/build/outputs/apk/debug/app-debug.apk"
RELEASE_APK="$PROJECT_DIR/app/build/outputs/apk/release/app-release.apk"

cp "$DEBUG_APK" "$OUTPUT_DIR/ColorizeMin-debug.apk"
cp "$RELEASE_APK" "$OUTPUT_DIR/ColorizeMin-release.apk"

echo "==> 构建完成"
ls -lh "$OUTPUT_DIR/ColorizeMin-debug.apk" "$OUTPUT_DIR/ColorizeMin-release.apk"
echo "Debug:   $OUTPUT_DIR/ColorizeMin-debug.apk"
echo "Release: $OUTPUT_DIR/ColorizeMin-release.apk"
