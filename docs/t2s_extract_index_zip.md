# t2s_extract_index_zip.py

从 zip 压缩包里的漫画图片中提取**文字索引**，生成 JSON 包和 TXT 包。脚本只提取位置，不改原图、不写回文字。

它是原来 `auto_t2s_zip.py` 拆分出来的第一步。`auto_t2s_zip.py` 保持不变。第二步脚本尚未编写，会在 JSON 校验完成后再实现。

## 作用

对每张图片：

1. 检测文字气泡；
2. 对竖排文字先旋转再 OCR；
3. 用 OpenCC 把繁体字转成简体字；
4. 记录气泡、列、每个简体字的位置；
5. 按图片生成 JSON 和 TXT；
6. 分别打包成两个 zip。

JSON / TXT **不保存识别出的繁体原文**，只保存简体字和坐标，避免多存一份繁体文本。

## 用法

```bash
cd /workspace
.venv-t2s/bin/python t2s_extract_index_zip.py <压缩包.zip>
```

如果当前环境还没有虚拟环境，先建：

```bash
cd /workspace
uv venv .venv-t2s
uv pip install --python .venv-t2s/bin/python \
    onnxruntime opencv-python-headless openai httpx pyclipper shapely \
    opencc-python-reimplemented jieba pyyaml Pillow numpy
```

示例：

```bash
.venv-t2s/bin/python t2s_extract_index_zip.py 双胞胎s.zip
```

## 输出

输入 `双胞胎s.zip` 会生成：

| 文件 | 内容 |
|---|---|
| `双胞胎s_索引JSON.zip` | 每张图片一个 `.json`，用于程序写回 |
| `双胞胎s_索引TXT.zip` | 每张图片一个 `.txt`，另含 `00_全部图片汇总.txt`，用于人工校验 |

输出文件保存在输入压缩包同目录。

## JSON 结构

每张图片对应一个 JSON，文件名是 `<图片相对路径>.json`，例如 `000.jpg.json`。

顶层字段：

| 字段 | 说明 |
|---|---|
| `image` | 图片在输入 zip 中的相对路径 |
| `image_width` / `image_height` | 图片宽高 |
| `bubble_count` | 气泡数量 |
| `reading_order` | 阅读顺序说明 |
| `bubbles` | 气泡数组 |

每个 `bubbles[]` 元素：

| 字段 | 说明 |
|---|---|
| `id` | 气泡编号，从 1 开始 |
| `bbox` | 气泡框 `[x1, y1, x2, y2]` |
| `direction` | `vertical_right_to_left` 或 `horizontal_top_to_bottom` |
| `style` / `font_size` | 检测器给出的字体风格和字号，供第二步写回参考 |
| `column_count` | 该气泡内有多少列/行 |
| `char_count` | 该气泡内有多少个简体字 |
| `text` | 该气泡按正确阅读顺序拼出的简体文字 |
| `columns` | 列/行数组 |

每个 `columns[]` 元素：

| 字段 | 说明 |
|---|---|
| `column_id` | 列/行编号，从 1 开始，按阅读顺序 |
| `direction` | `vertical_top_to_bottom` 或 `horizontal_left_to_right` |
| `bbox` | 列/行框 `[x1, y1, x2, y2]` |
| `char_count` | 该列/行字数 |
| `text` | 该列/行简体文字 |
| `chars` | 每个字的位置数组 |
| `special_punctuation_rotate_90` | 竖排时需要旋转 90° 的标点序号 |

每个 `chars[]` 元素：

```json
{
  "index": 1,
  "char": "好",
  "bbox": [123.0, 456.0, 140.0, 470.0]
}
```

`char` 是简体字，`bbox` 是原图中对应繁体字的位置。第二步脚本按这个位置擦字并写回简体字。

## 阅读顺序

脚本按漫画阅读顺序保存：

- 气泡：从上到下；同一行内从右到左；
- 竖排列：从右到左；
- 每列内的字：从上到下；
- 横排行：从上到下；
- 每行内的字：从左到右。

因此 `bubbles[].text` 和 `columns[].text` 可以直接按字符串顺序读，不需要再自己倒序列。

## TXT 校验文件

每张图片一个 TXT，内容示例：

```text
图片：000.jpg
尺寸：866x1316
气泡数：1

气泡1：双胞胎飨宴
  横排｜1列｜5字｜位置[42.0, 1072.0, 854.0, 1310.0]
  第1列（上→下，字序左→右）：双胞胎飨宴
```

`00_全部图片汇总.txt` 会把所有图片的每个气泡文字按图片顺序汇总到一个文件里，方便整体检查。

## 校验流程

1. 运行本脚本，得到索引 JSON 包和 TXT 包；
2. 解压索引包，人工检查 JSON 或 TXT；
3. 重点检查：
   - 气泡数量是否漏检；
   - 竖排列顺序是不是右→左；
   - 列内字序是不是上→下；
   - 有没有明显 OCR 错字；
   - 每字 `bbox` 是否落在对应原字位置；
4. 修改并保存 JSON；
5. 把校验后的 JSON 压缩包发回，再执行第二步写回脚本。

## 人工校正替换

如果用户上传的是手动校正后的图片，处理方式是：

1. 按 `双胞胎s.zip` 中同名图片的尺寸把校正图缩放回去（例如 1690×2596 → 845×1298）；
2. 对校正图重新跑 OCR；
3. 只替换对应的 `<图片>.json` 和 `<图片>.txt`；
4. 根据全部最新 JSON 重建 `00_全部图片汇总.txt`；
5. 覆盖原索引 JSON 包和 TXT 包。

这样未校正的图片保持原索引不变，校正过的图片使用新的简体文字和原始尺寸坐标。

## 实测结果

在本工作台对 `双胞胎s.zip` 实跑：

| 项目 | 初次提取 | 校正替换后 |
|---|---|---|
| 图片 | 175/175 | 175/175 |
| 校正图片 | - | 16 |
| 气泡 | 1539 | 1531 |
| 竖排气泡 | 1497 | 1490 |
| 横排气泡 | 42 | 41 |
| 竖排列 | 2202 | 2198 |
| 横排行 | 100 | 95 |
| 字数 | - | 9960 |
| 残留繁体字 | 0 | 0 |
| 竖排右→左列序错误 | 0 | 0 |
| 初次提取耗时 | 约 96 秒 | - |
| 校正图片 OCR 耗时 | - | 约 12 秒 |
| JSON 包 | 约 403 KB | 约 401 KB |
| TXT 包 | 约 121 KB | 约 121 KB |

上表的「字数」是校正替换后校验时统计的 `chars[]` 总数；各图片的气泡数和字数分布因校正发生改变。

## 与其它脚本的关系

- `auto_t2s_zip.py`：原一键脚本，直接 OCR、擦字、写回，保持不动；
- `t2s_extract_index_zip.py`：本脚本，只生成可校验的索引；
- 第二步脚本：根据校验后的 JSON 在原图上擦字并写回简体字，等索引校验完成后再编写。
