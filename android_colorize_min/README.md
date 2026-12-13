# 漫画上色（Android）

一个面向 arm64-v8a 手机的最小漫画/图片上色 App。核心推理使用 `manga-light-colorizer`（SAM encoder + generator，ONNX Runtime CPU，FP32 权重），推理管线与工作台里的 `auto_colorize_zip.py` 保持一致。

## 功能

- 单张上色：选择一张图片，推理后保存到相册。
- 批量上色：选择一个文件夹，递归读取所有图片（包含子文件夹）。
- 保留目录结构：输出保存到 `Pictures/ColorizeMin/<选中文件夹名>/<子文件夹>/<原文件名>`。
- 已处理跳过：批量开始前检测已保存文件，默认跳过，不重复推理。
- 覆盖模式：勾选“重新处理已上色的文件（覆盖）”后，强制重新处理并真正覆盖同名文件，同时清理 `xxx(1)` 之类的重复副本。
- 下载权重：首次使用从魔搭仓库下载两个 ONNX 模型，支持断点续传和 SHA-256 校验。
- 屏幕常亮：App 在前台时保持屏幕常亮；处理期间持有 `PARTIAL_WAKE_LOCK`，防止后台被杀。
- 全部文件权限：启动时申请 `MANAGE_EXTERNAL_STORAGE`，授权后直接读取真实目录检测已保存文件；不授权则回退到 MediaStore 方式。
- 正式版：Release 构建开启 R8 混淆与资源压缩，使用 `app/release.jks` 签名。

## 项目结构

```text
android_colorize_min/
├── app/
│   ├── build.gradle.kts                  # 模块构建配置、签名、R8
│   ├── proguard-rules.pro                # 保留 ONNX Runtime JNI 类
│   ├── release.jks                       # Release 签名密钥库
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/                       # 模型占位（当前模型改为运行时下载）
│       ├── java/com/example/colorizemin/
│       │   ├── MainActivity.kt           # UI、选图/选文件夹、批量流程、权限、保存
│       │   ├── Colorizer.kt              # ONNX 推理封装（缓冲区复用）
│       │   └── ModelDownloader.kt        # 从魔搭下载权重、断点续传、校验
│       └── res/                          # 布局、主题、图标
├── build.gradle.kts                      # 插件版本
├── settings.gradle.kts                   # 阿里云 Maven 镜像
├── gradle/wrapper/                       # Gradle 8.9 Wrapper
├── local.properties                      # 本地 Android SDK 路径
├── build_apk.sh                          # 一键安装依赖并打包脚本
└── README.md                             # 本文件
```

## 构建

在当前工作台环境可直接运行：

```bash
cd /workspace/android_colorize_min
bash build_apk.sh
```

脚本会自动：

1. 检查/下载 JDK 17；
2. 检查/下载 Android 命令行工具和 SDK 组件；
3. 接受 SDK 许可；
4. 写入 `local.properties`；
5. 构建 Debug 和 R8 Release APK；
6. 复制产物到 `/workspace/ColorizeMin-debug.apk` 和 `/workspace/ColorizeMin-release.apk`。

Gradle 依赖使用阿里云 Maven 镜像，避免 Maven Central 限流。

## 安装与权限

- 包名：`com.example.colorizemin`
- 最低 Android 8.0（API 26），目标 Android 15（API 35）。
- 仅包含 `arm64-v8a` 原生库，针对骁龙 8s Gen 3 等 arm64 设备。
- 需要的权限：
  - `INTERNET`：下载权重。
  - `WAKE_LOCK`：处理期间保持 CPU 唤醒。
  - `MANAGE_EXTERNAL_STORAGE`：授权后直接检测相册目录里的已保存文件。

安装 Release 版前，如果手机上装的是 Debug 版，需要先卸载，因为两者签名不同。Release 版本之间可以用同一个密钥覆盖升级。

`MANAGE_EXTERNAL_STORAGE` 属于敏感权限，本地自用没问题；上架应用商店需要按平台政策声明。

## 模型

首次运行会下载：

- `v6_sam_encoder.onnx`（约 104 MB）
- `v6_generator.onnx`（约 183 MB）

来源：魔搭仓库 `mingwuyan/manga-light-colorizer-weights`

```text
https://www.modelscope.cn/models/mingwuyan/manga-light-colorizer-weights
```

原模型来自 Hugging Face `sharky172/manga-light-colorizer`，权重许可证为 `CC BY-NC-SA 4.0`（非商业、相同方式共享）。

推理为 FP32，不做量化，以保留工作台脚本相同的精度。

## 输出规则

- 单张：保存到相册 `Pictures/ColorizeMin/`，文件名带时间戳。
- 批量：保存到相册 `Pictures/ColorizeMin/<选中文件夹名>/`，并保留源文件夹的子目录结构和文件名。
- 为控制内存，输入图片最大边超过 2048 时会先采样再处理，输出最大边也是 2048。
- 批量处理按图片顺序逐张推理，不并行；模型只加载一次。

## 签名

Release 使用仓库内公共签名：

```text
app/release.jks
alias: colorizemin
storePassword: 123456
keyPassword: 123456
```

`release.jks` 已随仓库提交，`build_apk.sh` 会直接使用它，不会重新生成。升级 Release 版必须使用同一密钥，不要删除或替换该文件。

## 已知限制

- 只支持 arm64-v8a。
- 批量是顺序处理，图片很多时耗时较长。
- 未做进度细分到单张图片内部；进度条按图片张数推进。
- 未授权全部文件权限时，已处理文件检测依赖 MediaStore，可能不如直接读文件可靠。
- 模型许可证限制商业使用和再分发，请自行确认授权。
