# 日文漫画 OCR 索引与中文写回流程

本目录包含两个独立脚本，用来处理日文原图压缩包：

1. `ja_extract_index_zip.py`：识别日文，生成 JSON/TXT 索引包。
2. `ja_apply_index_zip.py`：按翻译后的 JSON，擦除原日文并写回简体中文。

两个脚本均为本地 CPU 运行，不调用外部翻译 API。

---

## 一、环境与模型

推荐使用仓库已有的虚拟环境：

```bash
cd /workspace
.venv-t2s/bin/python <脚本> ...
```

主要依赖：

```bash
onnxruntime opencv-python-headless openai httpx pyclipper shapely \
opencc-python-reimplemented jieba pyyaml Pillow numpy
```

日文 OCR 使用：

- `02_繁体转简体/comic-translate-ai/models/charspot-small/`

擦字和检测使用：

- `02_繁体转简体/comic-translate-ai/models/split-detector/detector-v4-s_int8.onnx`
- `02_繁体转简体/comic-translate-ai/models/manga-lama/lama-manga-dynamic.onnx`

字体复用 ComiTrans 的中文字体配置。

---

## 二、第一步：识别日文，生成索引包

### 用法

```bash
.venv-t2s/bin/python ja_extract_index_zip.py <日文图片压缩包.zip>
```

常用参数：

```bash
--limit N     # 只处理前 N 张，测试用
--force       # 覆盖已存在的输出包
```

示例：

```bash
.venv-t2s/bin/python ja_extract_index_zip.py 雏子.zip
```

### 输出

假设输入为 `雏子.zip`，输出在同目录：

| 文件 | 用途 |
|---|---|
| `雏子_日文索引JSON.zip` | 每图一个 `.json`，供翻译和写回使用 |
| `雏子_日文索引TXT.zip` | 每图一个 `.txt`，另有 `00_全部图片汇总.txt`，供人工检查 |

### 识别配置

- 检测器：ComiTrans 文字检测器
- OCR：CharSpot Small 日语模型
- 不做 OpenCC、不翻译
- JSON / TXT 保存识别出的原始日文
- 字级 bbox 按气泡或列跨度均匀生成，便于人工校正

### JSON 结构

顶层字段：

```json
{
  "image": "12.jpg",
  "image_width": 843,
  "image_height": 1200,
  "bubble_count": 10,
  "reading_order": "...",
  "bubbles": []
}
```

每个 `bubbles[]` 包含：

- `id`：气泡编号
- `bbox`：气泡框 `[x1, y1, x2, y2]`
- `direction`：竖排 `vertical_right_to_left` 或横排 `horizontal_top_to_bottom`
- `style`、`font_size`：检测器给出的风格和字号
- `text`：该气泡全文
- `columns`：列/行数组

每个 `columns[]` 包含：

- `column_id`
- `direction`
- `bbox`
- `text`
- `chars`：每个字及 bbox

翻译时**只改 `text`**，不要改 `bbox`、`direction`、`image` 等结构字段。

---

## 三、人工翻译与校正

1. 解压 `*_日文索引JSON.zip`
2. 把每个 `text` 从日文改成简体中文
3. 保留所有坐标和气泡结构
4. 如有重复气泡，可删除重复项
5. 如需保留原图某些区域，可在 JSON 顶层加：

```json
"preserve_bboxes": [[x1, y1, x2, y2]]
```

写回时会把该区域从原图贴回，不擦除也不写字。

6. 重新压缩成 `翻译JSON.zip`，注意 JSON 文件名必须和图片对应：

```text
12.jpg      -> 12.jpg.json
13.jpg      -> 13.jpg.json
```

---

## 四、第二步：擦除日文并写回简体中文

### 用法

```bash
.venv-t2s/bin/python ja_apply_index_zip.py <日文原图.zip> <翻译JSON.zip>
```

常用参数：

```bash
-o, --output OUT.zip   # 指定输出 zip
--force                # 覆盖已存在的输出
--limit N              # 只处理前 N 张，测试用
```

示例：

```bash
.venv-t2s/bin/python ja_apply_index_zip.py 雏子.zip 雏子json_修复版.zip -o 雏子_中文写回.zip
```

默认输出：

```text
<原图名>翻译写回.zip
```

### 写回流程

1. 用 ComiTrans 检测器检测气泡和原日文位置。
2. 用 CharSpot Small 日语 OCR 辅助原生擦字流程，确保日文原文能被识别并擦除。
3. 用 LaMa 擦掉原文。
4. 按 JSON 中的中文文字和坐标写回简体中文。
5. 自动处理多列竖排、字号、标点和重复气泡。

### 写回脚本的自动处理规则

- 日文索引原本合成一列时，按原检测列数或气泡尺寸自动拆成多列。
- 列数选择以**字号最大优先**：能放更多列且字更大，就使用更多列。
- 字数按列数平均分配，零头给更高的列，避免某列只有两三个字。
- 不使用常用词分词；只按字数均衡分列。
- 竖排气泡在估算可用高度时，会在检测框下方额外加 **20%** 余量，上限 **24px**，用于利用气泡下方的空白。
- 同一气泡内所有竖排列使用共同字号。
- 多列气泡强制对齐每列第一个字的起始 y 坐标，起点取气泡顶部 + 2px。
- 竖排多列气泡中，连续标点只保留第一个。
- 只有标点正好卡到换列边界时，才挪到上一列末尾。
- 同文字且气泡框高度重叠的重复气泡只写一次。
- 支持 `preserve_bboxes`，用于保留不翻译的原始区域。

---

## 五、推荐完整流程

```bash
# 1. 识别日文，生成索引
.venv-t2s/bin/python ja_extract_index_zip.py 雏子.zip

# 2. 解压 雏子_日文索引JSON.zip，人工把 text 翻译成简体中文

# 3. 重新打包为 雏子json_修复版.zip

# 4. 擦除日文并写回中文
.venv-t2s/bin/python ja_apply_index_zip.py 雏子.zip 雏子json_修复版.zip
```

---

## 六、注意事项

- OCR 无法保证 100% 准确，第一步输出必须人工检查 JSON/TXT。
- 没有被检测并收录进 JSON 的拟声词、小字会保留原样。
- 翻译时文字长度变化过大，可能需要手动调整列结构或 bbox。
- 多列气泡字号受气泡宽高和字数限制；空间不足时不能无限放大。
- 输出包不会修改原图 zip，也不会自动推送到仓库。

---

## 七、可选：高清化

`auto_enhance_zip.py` 支持 `--scale 1.5 / 2 / 3 / 4`，默认 2。

```bash
.venv-t2s/bin/python auto_enhance_zip.py <压缩包.zip> --scale 1.5
```

模型路径：

```text
models/image_enhance/anime_fp32.onnx
```

该模型用于 Real-ESRGAN anime 漫画超分，输出 `<原名>增强.zip`。
