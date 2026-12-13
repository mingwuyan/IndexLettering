# auto_colorize_zip.py

一键给 zip 压缩包里的黑白漫画自动上色，逐张处理、超时跳过、自动重新打包。

## 用法

```bash
cd /workspace
.venv/bin/python auto_colorize_zip.py <压缩包.zip>
```

输出为同目录下的 `<原文件名>上色.zip`。

可选参数：

| 参数 | 默认值 | 说明 |
|---|---|---|
| `--infer-size` | `1280` | 上色推理边长。值越大颜色过渡越细腻，速度越慢 |
| `--timeout` | `0` | 固定单张超时秒数；`0` 表示按实际耗时自动设置 |

示例：

```bash
.venv/bin/python auto_colorize_zip.py 双胞胎s增强简体.zip
.venv/bin/python auto_colorize_zip.py 双胞胎s增强简体.zip --infer-size 1024 --timeout 60
```

## 模型

使用 `manga-light-colorizer`（SAM 语义引导 + generator，ONNX Runtime CPU）：

- `models/colorization/manga-light/v6_sam_encoder.onnx`（约 104MB）
- `models/colorization/manga-light/v6_generator.onnx`（约 183MB）

模型权重为 FP32，是当前仓库提供的该模型最高精度版本。仓库没有 FP16/INT8 之外的更高精度版本可选。

### 许可证

- 模型权重：`CC BY-NC-SA 4.0`（署名、非商业、相同方式共享）
- 推理代码思路来源：GPL-3.0 项目

因此该模型适合本地个人使用；再分发或商业使用请先确认授权。

## 处理流程

1. 解压输入 zip 到临时目录；
2. 查找所有 `jpg/jpeg/png/webp/bmp/tif/tiff` 图片；
3. 常驻工作进程加载两个 ONNX 模型；
4. 每张图：
   - 转灰度并按 `--infer-size` 缩放到正方形；
   - SAM encoder 提取语义特征；
   - generator 输出 RGB 颜色；
   - 放大回原图尺寸并保存；
5. 如果单张图超时或失败，跳过该图并自动重启工作进程，继续下一张；
6. 全部处理完后按原目录结构重新打包为 `<原文件名>上色.zip`；
7. 清理临时目录。

## 超时策略

- 自动模式下，超时时间 = 当前已观测最大单张耗时 × 2，且至少 20 秒；
- 遇到更慢的图会自动上调超时；
- 超时会终止卡住的工作进程、跳过当前图片、重启进程继续处理；
- 被跳过的图片会以原始黑白版本保留在输出 zip 中。

## 性能参考

本工作台（8 核 CPU，16GB 内存）：

| 推理尺寸 | 单张耗时 |
|---|---|
| 768×768 | 约 2.4 秒 |
| 1280×1280 | 约 4.7 秒 |

175 张图、1280 推理、全自动跑通：175/175 成功，0 跳过，约 14 分钟。输出约 180MB；如果下载受限，可按图片拆分为多个小于 100MB 的 zip。
