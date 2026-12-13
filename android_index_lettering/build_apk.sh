#!/usr/bin/env bash
# 索引嵌字（IndexLettering）Android 项目打包脚本。
#
# 这个项目是什么：
#   一个本地离线 Android 漫画嵌字校对工具。它读取图片和对应的文字索引 JSON，
#   在图片上预览/编辑文字的位置、字号、字距、行距、描边和清残区域，并可导出
#   烘焙后的 PNG 或修改过的索引 JSON。它不是 OCR、翻译或 AI 擦字模型，不包含
#   LaMa/ONNX，也不联网；真正的擦字/写回由仓库里的 Python 脚本完成。
#
# 这个脚本做什么：
#   1. 准备 JDK 17 和 Android SDK；
#   2. 接受 SDK 许可并安装 Android 35 构建组件；
#   3. 写入 local.properties、检查 Gradle Wrapper、Release 签名和内置字体；
#   4. 构建 Debug 与 Release APK；
#   5. 复制 APK 到输出目录并打印 SHA-256。
#
# 默认产物：
#   /workspace/IndexLettering-debug.apk
#   /workspace/IndexLettering-release.apk
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="${PROJECT_DIR:-$SCRIPT_DIR}"
TOOLS_DIR="${TOOLS_DIR:-/workspace/tools}"
SDK_DIR="${SDK_DIR:-/workspace/android-sdk}"
OUTPUT_DIR="${OUTPUT_DIR:-$(dirname "$PROJECT_DIR")}"
CLEAN_BUILD="${CLEAN_BUILD:-0}"

usage() {
    cat <<EOF
索引嵌字 Android 打包脚本

用途:
  构建 IndexLettering 的 Debug 和 Release APK。
  IndexLettering 是一个离线漫画嵌字校对 App：读取图片 + 索引 JSON，
  在图片上编辑文字位置/字号/描边/清残，并保存索引或导出 PNG。
  它不包含 OCR、翻译或 LaMa/ONNX 擦字模型。

用法:
  bash build_apk.sh [--clean] [-o 输出目录]

选项:
  --clean       构建前执行 gradlew clean
  -o, --output  指定 APK 输出目录（默认项目上级目录）
  -h, --help    显示帮助

环境变量:
  TOOLS_DIR     JDK / cmdline-tools 下载目录（默认 /workspace/tools）
  SDK_DIR       Android SDK 目录（默认 /workspace/android-sdk）
  PROJECT_DIR   项目目录（默认脚本所在目录）
  OUTPUT_DIR    APK 输出目录（默认项目上级目录）
  CLEAN_BUILD   设为 1 等价于 --clean

产物:
  IndexLettering-debug.apk    调试版，便于测试
  IndexLettering-release.apk  正式版，使用仓库内 app/release.jks 签名

示例:
  bash build_apk.sh
  bash build_apk.sh --clean -o /workspace/apks
  OUTPUT_DIR=/workspace/apks bash build_apk.sh
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        -o|--output)
            OUTPUT_DIR="$2"
            shift 2
            ;;
        --clean)
            CLEAN_BUILD=1
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "未知参数: $1" >&2
            usage
            exit 1
            ;;
    esac
done

mkdir -p "$OUTPUT_DIR"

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
if [ -z "${JDK_HOME:-}" ]; then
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
if [ -z "${JDK_HOME:-}" ]; then
    echo "错误: JDK 17 准备失败" >&2
    exit 1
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

for font in SourceHanSansSC-Medium-2.otf LXGWWenKai-Regular.ttf; do
    if [ ! -f "app/src/main/assets/fonts/$font" ]; then
        echo "错误: 缺少内置字体 app/src/main/assets/fonts/$font" >&2
        exit 1
    fi
done
echo "==> 签名与内置字体检查通过"

if [ "$CLEAN_BUILD" = "1" ]; then
    echo "==> 清理旧构建"
    ./gradlew clean --no-daemon
fi

echo "==> 构建 Debug 和 Release APK"
./gradlew assembleDebug assembleRelease --no-daemon

DEBUG_APK="$PROJECT_DIR/app/build/outputs/apk/debug/app-debug.apk"
RELEASE_APK="$PROJECT_DIR/app/build/outputs/apk/release/app-release.apk"
if [ ! -f "$DEBUG_APK" ] || [ ! -f "$RELEASE_APK" ]; then
    echo "错误: 构建完成但未找到 APK" >&2
    exit 1
fi

cp "$DEBUG_APK" "$OUTPUT_DIR/IndexLettering-debug.apk"
cp "$RELEASE_APK" "$OUTPUT_DIR/IndexLettering-release.apk"

echo "==> 构建完成"
ls -lh "$OUTPUT_DIR/IndexLettering-debug.apk" "$OUTPUT_DIR/IndexLettering-release.apk"
echo "Debug:   $OUTPUT_DIR/IndexLettering-debug.apk"
echo "Release: $OUTPUT_DIR/IndexLettering-release.apk"
if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$OUTPUT_DIR/IndexLettering-debug.apk" "$OUTPUT_DIR/IndexLettering-release.apk"
fi
