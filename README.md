# 漫画图片本地处理工具集

本仓库包含两套**完全本地运行**的漫画图片处理模型与脚本，无需联网、无需 GPU、无需上传图片：

| 目录 | 功能 | 模型 | 运行环境 |
|---|---|---|---|
| `01_图片增强/` | 黑白漫画去模糊、线条锐化、2~4 倍放大 | Real-ESRGAN anime（ONNX） | Python + onnxruntime，纯 CPU |
| `02_繁体转简体/` | 图片文字检测 → OCR → 擦除原文 → 嵌回简体字 | ComiTrans（ONNX 检测+OCR+LaMa 擦字+嵌字） | Python 3.12 + onnxruntime，纯 CPU |

两套工具都是**实测跑通**的（无 GPU 环境，16G 内存）。

---

## 零、一键压缩包脚本（推荐）

仓库根目录有两个**独立的**一键脚本，各做各的，均无需大模型参与：

| 脚本 | 功能 | 输出 |
|---|---|---|
| `auto_enhance_zip.py` | 只做图片增强 | `<原名>增强.zip` |
| `auto_t2s_zip.py` | 只做繁体转简体（擦字+嵌字，逐字原位替换） | `<原名>简体.zip` |

```bash
# 只增强（2倍放大，可加 --scale 3/4）
python3 auto_enhance_zip.py 压缩包.zip

# 只繁转简
python3 auto_t2s_zip.py 压缩包.zip
```

两个脚本都会：自动解压 → 处理所有图片（保持目录结构）→ 重新打包到原压缩包同目录 → 清理临时目录。

**推荐处理顺序**：先繁转简，再增强。即先 `auto_t2s_zip.py`，再对输出的 `xxx简体.zip` 跑 `auto_enhance_zip.py`。反过来（先放大）会导致文字检测器失效。

两个脚本都从**脚本所在目录**的 `models/` 读取模型，不依赖 `/tmp`。

`auto_t2s_zip.py` 的中文 OCR 模型为 `02_繁体转简体/comic-translate-ai/models/ppocr/PP-OCRv6_rec_small.onnx`（多语言，含繁体中文，内置字典，已随仓库提供），缺失时脚本会直接报错提示，不会静默用回日语模型。

仓库的 Python 由 `uv` 管理（系统 Python 禁止直接 `pip install`），本机实测需先建虚拟环境：

```bash
cd /workspace && uv venv .venv && uv pip install --python .venv/bin/python \
    onnxruntime opencv-python-headless openai httpx pyclipper shapely \
    opencc-python-reimplemented jieba pyyaml Pillow numpy
.venv/bin/python auto_t2s_zip.py 压缩包.zip
```

---

## 一、图片增强（01_图片增强）

### 作用
对模糊的黑白漫画进行 AI 超分辨率增强：线条更清晰、网点恢复、文字笔画锐利，**不破坏原有细节**。

### 模型说明
- 主模型：`models/anime_fp32.onnx`（18MB，RealESRGAN_x4plus_anime_6B 的 ONNX fp32 版）
  - 专门针对动漫/漫画线稿训练，不会像通用模型那样把线条画得油乎乎
  - 原生 4 倍放大，脚本默认做 2 倍（可通过参数改）
- 另附 `realesrgan-ncnn-vulkan` 可执行文件 + `models/` 里的 ncnn 格式模型（如果有 Vulkan 设备可用）
  - 当前工作台实测：Vulkan 创建实例失败（`vkCreateInstance failed`），所以走 ONNX CPU 方案

### 依赖
```bash
pip install onnxruntime opencv-python-headless numpy
```

### 使用方法

**单张/批量增强：**
```bash
# 增强整个目录的 jpg → 输出到另一个目录（默认 2 倍）
python3 scripts/batch_enhance.py <输入目录> <输出目录> [限制张数]

# 示例
python3 scripts/batch_enhance.py ./input ./output
python3 scripts/batch_enhance.py ./input ./output 10   # 只处理前10张
```

**核心脚本逻辑**（`scripts/batch_enhance.py`）：
- ONNX Runtime CPU 推理
- 256×256 分块 + 16px 重叠融合（避免大图内存爆炸）
- 输出放大 2 倍的图片

### 实测数据
- 845×1298 的漫画页 → 1690×2596，单张约 **33 秒**（纯 CPU）
- 875 张图约 8 小时；175 张约 1.6 小时

### 放大倍数调整
脚本顶部 `SCALE = 2` 改成 `4` 即为 4 倍（更慢，文件更大）。

---

## 二、繁体转简体 + 擦字嵌字（02_繁体转简体）

### 作用
对图片里的繁体中文：检测文字位置 → OCR 识别 → 擦除原文 → 用 OpenCC 转成简体 → **按每个字的原位置逐字嵌回**。
**不做 AI 翻译，只做繁简字形转换**（和 legado 阅读器的 `ChineseUtils.t2s` 等价）。

### 最终效果（目标）
- **一字对一字替换**：简体字写入每一个原字的位置，字数不变、不增不减
- **三级定位**：气泡 → 每一列（或横行）→ 每个字；同气泡内不同列字号可以不同（如第一列大、第二列小）
- **每字位置与大小贴合原图**：横排按原图真实字块 bbox 定位，竖排按列跨度均匀排布；字号通过"渲染→测量→迭代"校准，不重叠、不出气泡
- **分列和位置完全保留**：原图是一列就写一列、三列就写三列；列间距、左右顺序（竖排从右到左）都按检测器给出的原始 bbox 还原，不重新排版、不多分出一列
- **擦字干净无重影**：原文先擦除再写字，不会新字旧字叠在一起
- **标点正确**：省略号 `…`、括号 `（）【】《》「」` 等竖排时自动旋转 90°（PIL 渲染时按 `ROTATE_PUNCT` 集合旋转；竖排改走 PIL 后不再依赖 typesetter 的旋转）
- **文字颜色正确**：默认黑字，中等粗细黑体（`medium_dialogue`，思源黑体 Medium），比 Heavy 稍细一档，避免过粗；不用细楷（过细）

### 之前遇到的问题与修复

| 问题 | 原因 | 修复 |
|---|---|---|
| 识别词不达意，如"求求你"→"求求伽" | ComiTrans 自带 CharSpot 是**日语 OCR**，拿它认繁体中文会大量认错 | 换成中文 OCR 模型，脚本启动时强制校验模型存在，缺失即报错，不静默回退日语模型 |
| 中文模型几乎认不出字 | 检测器给出的文本行是**竖长条**（高 > 宽），PP-OCR 只能认横行，竖着送进去被压成 16px 宽 | 竖条先旋转到水平再识别；90°/270° 各识别一次，取置信度高的方向（`patch_ocr_for_vertical`） |
| 擦字跳过、新旧字重叠（粗字上叠细字） | 内部 `prepare_comic_page` 的 OCR 没做竖排旋转，多数气泡 `raw` 为空 → `repair_comic_page` 认为无需擦除 → 旧字留着，新字又写上去 | 同一个竖排识别补丁同时作用于内部 OCR，保证 `raw` 非空、擦字正常执行 |
| 重新分列，如"她真的很"的"很"被单独分到另一列 | 原实现用 `pipeline.process_comic_page()` 整页重新排版，`finish_comic_page` 会按字号重新折行分列 | 改为逐列处理：从 `block.lines` 拿每一列的多边形 bbox，每列单独 OCR→繁转简→按该 bbox 嵌字，不重新排版 |
| 竖排左右顺序写反 | OCR 按 top-to-bottom 返回多行，而竖排阅读顺序是从右到左 | 逐列按多边形实际 x 坐标定位写入，不依赖 OCR 文本行序；列的左右位置天然正确 |
| **繁体专用模型识别更差**（"哇"→"佳"、"啊啊啊"→"鲁鲁量量"） | 误把"繁体专用"当唯一指标，选了 `chinese_cht_PP-OCRv3_rec_infer.onnx`——2022 年 v3 架构，训练以印刷体为主，漫画粗拟声字/艺术字识别很差 | 改用 **PP-OCRv6 small**（多语言含繁体，v6 架构，艺术字识别率远高于 v3 专用）；PaddleOCR 从 v5 起已不再单独出繁体专用模型，繁体并入多语言大模型 |
| **整列字消失**（如"啊啊啊啊啊！"整列没了） | 检测器漏检该列，但 `repair_comic_page()` 按整个气泡擦除 → 漏检列被擦掉且 `columns` 里没有它，无法写回 | 属检测器能力边界；已检出的列正常逐字写回。彻底解决需换更强检测器或字符级检测 |
| **单个字偏小一半到三分之二**（标点尤其严重） | 用 CTC 字框高度当字号。CTC 给标点/窄字分配的时间步极少（"！"字框仅 6px，检测字号却是 36），字框高度 ≈ 0.2~1.0 × 真实字高，比值极不稳定（实测 0.95~5.84），固定系数无法补偿 | 改为**渲染→测量→调字号迭代**：每字先在探测画布渲染，量实际墨迹高度，按与目标高度之比调字号，最多 4 次，直到匹配 |
| **字大小不一 / 同气泡内不同列字号不同** | 用整个气泡的统一字号 | 每列独立计算字号；字距 = 列跨度 ÷ 字数，迭代校准墨迹高度（竖排目标 = 字距 × 0.9） |
| **OCR 偶尔认错单个字** | 单次识别受方向、缩放影响 | 每行识别三次（90°/270°/放大 2 倍），同一方向下逐字按置信度投票选最佳字；位置仍取原始尺寸的字框 |
| **横排字小、缝大、整体往里缩**（"哇！出去出去！"字宽只有原图 55%，起点从 x=279 跑到 x=396） | ① 把竖排的"均分格子"逻辑套到横排：665px÷7字=95px 格子，但字只渲染到 50px，剩下 45px 成空隙；② **CTC 字框是均分 95px 的，不是真实字位置**；③ 中文字体字身是正方形（宽/高≈1.05），原图横排字是宽扁的（宽/高≈1.6） | 横排单独处理：用**投影法**直接从原图检测真实字块（按列黑像素投影、空隙 >3px 切分），得到每个字的真实 bbox；按 bbox 定位，汉字横向拉伸到原图宽高比，标点保持原比例，RGBA 透明粘贴（检测字数与 OCR 字数不符时回退 CTC 框） |
| **字看着小其实是字体问题** | 检测器把黑体漫画字判成 `dialogue`/`sfx`，映射的是细楷 / 细斜体（粗细比 0.28），字面率比原图小一圈 | 统一用 `medium_dialogue`（思源黑体 Medium，0.451）；Heavy（0.627）过粗，Medium 是折中 |
| **修改后凭肉眼判断，反复调不对** | 每次改完只看图，没有量化对比 | 建立闭环：写检测脚本量原图/输出每字的 bbox（位置 x/y、宽、高、字间距），逐字对比；本例横排最终逐字误差 1~2px |

### 技术栈
- **ComiTrans**（`github.com/Aaaaamadeus/ComiTrans`）—— ONNX 全流程：
  - 文字检测：`models/split-detector/`（ogkalu Small INT8 + manga_det）
  - OCR：`models/ppocr/PP-OCRv6_rec_small.onnx`（多语言含繁体，内置 18708 字符字典，支持竖排）
  - 擦字修复：`models/manga-lama/lama-manga-dynamic.onnx`（LaMa，196MB）
  - 嵌字：`comic-translate-ai/main/vertical_typesetter.py`（竖排标点自动旋转）
- **字级定位**：`comic_translate_core/onnx_ppocr.py` 的 `recognize_with_boxes()` —— CTC 时间步对齐给出每个字的 x 区间；无内置字典的模型从同目录 `<模型名>_dict.txt` 读取
- **原图真实字框**：横排用 NumPy 投影法直接扫描原图黑像素切分字块（纯代码，不依赖模型）
- **OpenCC**：`opencc-python-reimplemented`，`t2s`（繁→简）
- **字体**：统一用 `medium_dialogue`（思源黑体 Medium，粗细比 0.451），介于 Heavy（0.627，过粗）和细楷（0.279，过细）之间

### 依赖（最小集，无 PySide6、无 PyTorch、无 CUDA）
```bash
pip install onnxruntime opencv-python-headless openai httpx \
            pyclipper shapely opencc-python-reimplemented jieba pyyaml
```
已包含：`Pillow`、`numpy`。

### 使用方法

**批量处理压缩包（推荐）**：
```bash
python3 auto_t2s_zip.py 压缩包.zip
# 输出：同目录下的 <原名>简体.zip
```

`auto_t2s_zip.py` 的处理流程（`process_page_in_place`）：
1. `build_pipeline()` —— 初始化流水线（PP-OCRv6 + LaMa），并把竖排 OCR 补丁装到 `OnnxPPOcr.recognize`
2. `prepare_comic_page()` —— 检测气泡 + 每一列的多边形 + 逐列 OCR（竖条自动旋转识别）
3. **三级结构**：气泡（整句 bbox）→ 竖列/横行（多边形 + 字数）→ 单字（CTC 字级框 + 置信度）
4. 每行做三次识别（90°/270°/放大 2 倍），同方向下逐字按置信度投票选最佳字
5. OpenCC `t2s` 繁转简（繁简一一对应，不增不减）
6. `repair_comic_page()` —— LaMa 擦掉所有有文字的气泡
7. **逐字写回**：
   - 竖排：每列独立计算字号；先渲染到探测画布量墨迹高度，迭代调到目标（字距 × 0.9），按列跨度均匀排布每个字
   - 横排：投影法从原图检测真实字块 bbox，按真实位置/大小写；汉字横向拉伸到原图宽扁比例，标点保持原比例，间距 2px
8. 保存并重新打包

**验证方法**：修改嵌字逻辑后必须量化验证，不能只看图。用投影法分别量原图和输出的每个字 bbox（x、宽、高、间距），逐字对比。实测 161.jpg 横条最终逐字误差 1~2px：

```
原图 哇 x=[279,369] w=91 h=57  →  输出 x=[279,369] w=91 h=57
原图 出 x=[470,554] w=85 h=57  →  输出 x=[470,554] w=85 h=56
```

单张示例（旧版整页排版流程）见 `scripts/convert_007_correct2.py`；**批量请用 `auto_t2s_zip.py`**，它走的是逐字原位替换。

**建议处理顺序**：先繁转简（在原图上），再增强。反过来（先放大）会导致文字检测器失效（实测放大后只检测到 2 个气泡，原图能检测到 15 个）。

### 实测数据
- 1690×2596 的漫画页，纯 CPU 约 **6 秒**/页（含三次识别 + 逐字迭代校准）
- 擦字效果：LaMa 干净移除原文，无重影残留
- 嵌字效果：每字落在原 bbox 内，位置/大小与原图误差 1~2px；分列、左右顺序一致；省略号/括号正常旋转
- 端到端验证：`161.zip` → `161简体.zip`（2 张图约 12 秒），解压后逐字量化检测通过

### 字体
`comic-translate-ai/font_file/` 自带中文字体（CN/TC/JP/Manga 四类，共 402MB），无需外挂。
`auto_t2s_zip.py` 统一使用 `medium_dialogue`（思源黑体 Medium）：检测器给的 `dialogue`/`sfx` 是细楷/细斜体（粗细比 0.28），过细会导致"字号对但看着小"；Heavy（0.627）又偏粗，Medium（0.451）是两者之间的折中。实测字体墨迹占比：

| 字体 | 粗细比（同字号墨迹/字框） |
|---|---|
| Heavy（原用） | 0.627（偏粗） |
| **Medium（现用）** | **0.451（适中）** |
| WenKai 细楷 / Serif 宋 | 0.279 / 0.288（过细） |

### 关于"用不用 AI 大模型"
脚本运行**完全不联网、不调用任何外部 API**，也不需要大模型：
- `api_base_url='https://placeholder.invalid/v1'` 只是 pipeline 初始化的占位参数，`translation_model='offline'` 不会发请求
- 用到的都是本地 ONNX 小模型：检测器 10MB、OCR 21MB、LaMa 196MB
- **原图真实字框用投影法**（NumPy 黑像素投影 + 空隙切分，约 20 行代码），零模型、纯 CPU
- 繁简转换用 OpenCC 本地字表（`t2s`），一字对一字，确定性替换

---

## 三、典型完整流程（繁体漫画 → 简体清晰版）

```bash
# 1. 先繁转简 + 擦字嵌字（原图尺寸）
python3 scripts/convert_007_correct2.py   # 输出 output_t2s.jpg

# 2. 再增强（2倍放大）
python3 ../01_图片增强/scripts/batch_enhance.py ./t2s_output ./final_output
```

---

## 四、目录结构

```
01_图片增强/
├── realesrgan-ncnn-vulkan        # ncnn 可执行文件（备选，需要 Vulkan）
├── models/
│   ├── anime_fp32.onnx           # ONNX 动漫超分模型（实际使用）
│   ├── realesrgan-x4plus-anime.bin/.param
│   ├── realesr-animevideov3-x2/x3/x4.bin/.param
│   └── realesrgan-x4plus.bin/.param
└── scripts/
    └── batch_enhance.py          # ONNX CPU 批量增强脚本

02_繁体转简体/
├── comic-translate-ai/           # ComiTrans 核心流水线 + 全部 ONNX 模型 + 字体
│   ├── main/                     # pipeline.py、vertical_typesetter.py、manga_lama.py
│   ├── models/                   # 检测(10MB) + OCR(PP-OCRv6,21MB) + LaMa(196MB)
│   └── font_file/                # 中文字体(402MB)
├── comic_translate_core/         # OCR/翻译/掩膜/ONNX 会话抽象
├── comic_translate_desktop/      # 桌面 UI（可选，headless 不需）
├── run.py                        # 启动桌面 UI（本仓库无头环境不用）
├── requirements-build.txt
└── scripts/
    ├── convert_007_correct2.py   # 繁转简完整示例（多模态识别+OpenCC+擦字嵌字）
    └── test_one_t2s.py           # 直接用 OCR 结果的简化版
```

---

## 五、粗黑直线段擦除（`erase_thick_straight_lines.py`）

用于擦除压在画面/文字上的**粗黑、较直**线段（例如划线、遮挡线）。细线、弯线不会被处理，避免误伤被横线切割的纵向笔画。

### 用法

```bash
# 输出默认保存在同目录：<原名>_擦直线.<扩展名>
.venv/bin/python erase_thick_straight_lines.py 图片.png

# 指定输出路径并保存检测蒙版
.venv/bin/python erase_thick_straight_lines.py 图片.png \
  -o 输出.png --debug-mask 蒙版.png
```

### 处理流程

1. 灰度阈值 + 形态学开运算，先去掉细线、文字笔画和网点；
2. 按面积、长度、宽度、长宽比筛选连通域；
3. 沿拟合方向分段统计宽度，并分别拟合两侧边缘，只保留宽度稳定、两侧边缘大体平行的带状线段；
4. 再用中线和边缘残差过滤弯线、尖细笔画和变宽发丝；
5. 蒙版只沿每条线自身的方向拉长（`15×9` 旋转矩形），垂直方向只留很窄余量，避免吃掉穿过的纵向笔画；
6. 调用仓库自带的 LaMa 漫画擦除模型（`02_繁体转简体/comic-translate-ai/models/manga-lama/lama-manga-dynamic.onnx`）擦除蒙版区域。

### 常用参数

| 参数 | 默认值 | 说明 |
|---|---|---|
| `--mask-length` | `15` | 蒙版沿横线方向的长度 |
| `--mask-width` | `9` | 蒙版垂直横线的宽度；调小更不伤纵向笔画，调大更彻底 |
| `--dark-threshold` | `50` | 暗像素阈值，越低越只认接近纯黑的线 |
| `--open-size` | `9` | 开运算核大小，越大越只保留粗线 |
| `--min-area` | `80` | 连通域最小面积 |
| `--min-length` | `20` | 线段最小长度 |
| `--min-aspect` | `1.4` | 最小长宽比，约 1.5 倍的短粗线也能检出 |
| `--max-width` | `100` | 线段最大宽度，允许较宽的直线 |
| `--max-deviation` | `20` | 中线偏移绝对上限（px） |
| `--deviation-ratio` | `0.15` | 中线偏移相对长度上限 |
| `--max-span` | `30` | 中线跨度绝对上限（px） |
| `--span-ratio` | `0.20` | 中线跨度相对长度上限 |
| `--max-angle` | `180` | 与水平方向的最大夹角（度），`180` 表示不限方向 |
| `--max-color-std` | `25` | 灰度标准差上限，越小越要求颜色一致 |
| `--min-width-ratio` | `0.60` | 最窄处/最宽处下限，过滤尖细发丝 |
| `--max-width-cv` | `0.35` | 宽度变异系数上限，越小越要求宽度稳定 |
| `--max-edge-angle-diff` | `12` | 两侧边缘夹角差上限（度），大体平行即可 |
| `--max-edge-rms` | `4` | 两侧边缘直线拟合残差上限（px） |
| `--debug-mask` | 无 | 保存检测到的蒙版，便于检查是否误框 |

---

## 六、版权与来源

- **Real-ESRGAN**：腾讯 ARC Lab，BSD-3-Clause
  - https://github.com/xinntao/Real-ESRGAN
  - ONNX 模型来源：https://huggingface.co/universonic/RealESRGAN
- **ComiTrans**：Aaaaamadeus，GPL-3.0
  - https://github.com/Aaaaamadeus/ComiTrans
- **OpenCC**：BSD-3-Clause

仅用于个人学习与合法漫画阅读，请遵守原模型许可证。
