# IndexLettering 打包说明

## 这是什么

`android_index_lettering` 是一个**本地离线漫画嵌字校对 Android App**。

它读取：

- 漫画图片：`JPG / PNG / WebP / BMP`
- 对应的文字索引 JSON：由工作台脚本从原图提取出来

然后在手机上：

- 浏览图片和叠加的索引文字
- 长按文字气泡直接进入编辑
- 调整气泡/文字的位置、字号、字距、行距、字体、描边
- 手动画范围清除残留文字（`清残`）
- 保存修改后的索引 JSON
- 导出烘焙了文字的 PNG

它不是：

- 不是 OCR 识别 App
- 不是翻译 App
- 不是整页自动擦字 App；新增手动点选黑线范围后本地擦除
- 已接入 ONNX Runtime Android，首次使用时按需下载本地 LaMa 擦线模型
- 不调用在线大模型；模型下载完成后完全本地运行

也就是说：**它负责“看索引、改嵌字、导出结果”。**  
前置的文字识别、模型擦字和最终批量写回，仍然由桌面 Python 脚本完成。

---

## 一键打包

在 Linux 环境下：

```bash
cd /workspace/android_index_lettering
bash build_apk.sh
```

默认产物会复制到项目上级目录：

```text
/workspace/IndexLettering-debug.apk
/workspace/IndexLettering-release.apk
```

脚本会打印：

- APK 路径
- 文件大小
- SHA-256（系统有 `sha256sum` 时）

首次打包需要联网，因为脚本会准备 JDK 17 和 Android SDK。后续重复打包通常会复用已下载工具。

---

## Debug 和 Release 的区别

| APK | 用途 | 签名 |
|---|---|---|
| `IndexLettering-debug.apk` | 调试、试用、频繁安装 | Android 调试签名 |
| `IndexLettering-release.apk` | 正式使用 | 仓库内 `app/release.jks` |

两者签名不同。  
如果手机上已经装了 Debug 版，改装 Release 版前需要先卸载；Release 版之间可以使用同一密钥覆盖升级。

---

## 打包脚本做了什么

`build_apk.sh` 会自动完成：

1. 检查基础命令：
   - `curl`
   - `unzip`
   - `tar`

2. 准备 JDK 17：
   - 优先使用 `$TOOLS_DIR/jdk-17*`
   - 没有则下载 Temurin JDK 17 到 `$TOOLS_DIR`

3. 准备 Android SDK：
   - SDK 目录：`$SDK_DIR`
   - `sdkmanager` 路径：`$SDK_DIR/cmdline-tools/latest/bin/sdkmanager`
   - 没有则下载 Android command-line tools

4. 接受 SDK 许可。

5. 安装构建组件：

```text
platforms;android-35
build-tools;35.0.0
platform-tools
```

6. 写入 `local.properties`，指向当前 SDK 路径。

7. 检查 Gradle Wrapper：
   - 如果 `gradle/wrapper/gradle-wrapper.jar` 缺失，会下载 Gradle 8.9 Wrapper。

8. 检查 Release 签名：
   - 必须存在：`app/release.jks`
   - 缺失会直接报错，不会生成 Release APK。

9. 检查内置字体：
   - `app/src/main/assets/fonts/SourceHanSansSC-Medium-2.otf`
   - `app/src/main/assets/fonts/LXGWWenKai-Regular.ttf`

10. 构建：

```bash
./gradlew assembleDebug assembleRelease --no-daemon
```

11. 复制 APK 到输出目录并打印校验信息。

---

## 常用参数

```bash
# 构建前先 clean
bash build_apk.sh --clean

# 指定输出目录
bash build_apk.sh -o /workspace/apks

# 清理并指定输出目录
bash build_apk.sh --clean -o /workspace/apks

# 查看帮助
bash build_apk.sh --help
```

---

## 环境变量

| 变量 | 默认值 | 说明 |
|---|---|---|
| `PROJECT_DIR` | 脚本所在目录 | Android 项目根目录 |
| `TOOLS_DIR` | `/workspace/tools` | JDK / cmdline-tools 下载目录 |
| `SDK_DIR` | `/workspace/android-sdk` | Android SDK 目录 |
| `OUTPUT_DIR` | 项目上级目录 | APK 输出目录 |
| `CLEAN_BUILD` | `0` | 设为 `1` 等价于 `--clean` |

示例：

```bash
OUTPUT_DIR=/workspace/apks bash build_apk.sh
CLEAN_BUILD=1 bash build_apk.sh
```

---

## 手动打包

如果本机已经有 JDK 17 和 Android SDK，可以不用 `build_apk.sh`：

```bash
cd /workspace/android_index_lettering

printf 'sdk.dir=/path/to/android-sdk\n' > local.properties

export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
export PATH="$JAVA_HOME/bin:$PATH"

chmod +x gradlew
./gradlew assembleDebug assembleRelease --no-daemon
```

构建结果在：

```text
app/build/outputs/apk/debug/app-debug.apk
app/build/outputs/apk/release/app-release.apk
```

---

## 安装到手机

通过 `adb`：

```bash
adb install -r /workspace/IndexLettering-debug.apk
```

或正式版：

```bash
adb install -r /workspace/IndexLettering-release.apk
```

如果签名冲突：

```bash
adb uninstall com.example.indexlettering
adb install -r /workspace/IndexLettering-release.apk
```

---

## App 基本信息

版本配置在：

```text
app/build.gradle.kts
```

当前配置：

```kotlin
namespace = "com.example.indexlettering"
applicationId = "com.example.indexlettering"
minSdk = 26
targetSdk = 35
versionCode = 1
versionName = "1.0"
```

含义：

- 包名：`com.example.indexlettering`
- 最低 Android：8.0（API 26）
- 目标 Android：15（API 35）
- 渲染方式：Android 原生 `View / Canvas`
- 网络：首次使用擦线功能时从魔搭仓库下载模型
- 本地模型：LaMa fp32 ONNX，下载后保存在应用私有目录并本地运行

---

## 内置字体

字体位于：

```text
app/src/main/assets/fonts/
```

包含：

- `SourceHanSansSC-Medium-2.otf`：黑体
- `LXGWWenKai-Regular.ttf`：楷体

打包脚本会检查这两个文件，缺失时直接报错。

---

## Release 签名

Release APK 使用仓库内：

```text
app/release.jks
```

不要删除或替换该文件，否则 Release 版无法覆盖升级，只能卸载重装。

---

## 常见问题

### 首次打包很慢

首次需要下载 JDK、Android SDK 组件和 Gradle 依赖。后续会复用缓存。

### `sdkmanager: command not found`

确认：

```text
$SDK_DIR/cmdline-tools/latest/bin/sdkmanager
```

存在。正常情况下 `build_apk.sh` 会自动准备。

### Gradle 下载慢

项目 `settings.gradle.kts` 已配置阿里云 Maven 镜像。  
Gradle Wrapper 本体仍可能从 Gradle 官方地址下载。

### 缺少字体

报错说明 `app/src/main/assets/fonts/` 下字体文件缺失。  
需要把两款字体放回该目录后再打包。

### Release 安装失败

多半是签名冲突：

```bash
adb uninstall com.example.indexlettering
adb install -r IndexLettering-release.apk
```

### 只想构建 Debug

```bash
./gradlew assembleDebug --no-daemon
```

---

## 和桌面脚本的关系

Android App 只负责：

- 查看和修改索引
- 本机预览
- 导出 PNG
- 保存修改后的 JSON

桌面脚本负责：

- `t2s_extract_index_zip.py`：从原图提取文字索引
- `t2s_erase_zip.py`：用模型擦除原文字
- `t2s_write_zip.py`：把修改后的中文写回干净底图

所以完整流程通常是：

```text
原图
  ↓ t2s_extract_index_zip.py
索引 JSON
  ↓ t2s_erase_zip.py
干净底图
  ↓ Android App 修改索引
修改后的索引 JSON
  ↓ t2s_write_zip.py
最终嵌字图
```
