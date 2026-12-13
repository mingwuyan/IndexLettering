#!/usr/bin/env python3
"""
一键压缩包繁体转简体脚本（逐列原位替换版）

用法:
    python3 auto_t2s_zip.py <压缩包路径>

功能:
    1. 解压指定 zip 到临时目录
    2. 对每张图片：检测文字 → 中文 OCR → 繁转简 → 擦除原文 → 按原位置逐列嵌回简体字
    3. 重新打包为 "<原名>简体.zip"，保存在原压缩包同目录
    4. 清理临时目录

关键设计:
    - 繁转简是一字对一字替换，因此按检测器给出的每一列原始 bbox 单独嵌字，
      保持原来的列位置、分列方式、左右顺序不变，不重新排版、不新增列。
    - 省略号/括号等标点由 vertical_typesetter 在竖排时自动旋转 90 度。
    - 竖排文本行先旋转到水平再做 PP-OCR 识别，取置信度更高的方向。

依赖:
    pip install onnxruntime opencv-python-headless openai httpx \
                pyclipper shapely opencc-python-reimplemented jieba pyyaml

模型:
    02_繁体转简体/comic-translate-ai/  (ComiTrans：检测+LaMa擦字+嵌字)
    02_繁体转简体/comic-translate-ai/models/ppocr/PP-OCRv6_rec_small.onnx
      (PP-OCRv6 多语言识别模型，含繁体中文；内置字典，支持竖排)
"""

import argparse
import shutil
import sys
import tempfile
import time
import zipfile
from pathlib import Path

import cv2
import numpy as np
from PIL import Image

SCRIPT_DIR = Path(__file__).resolve().parent
COMITRANS_DIR = SCRIPT_DIR / 'models' / 'zh_convert'
AI_DIR = COMITRANS_DIR / 'comic-translate-ai'
HALF_CELL_UPPER_RIGHT = set('，。、')
HALF_CELL_BRACKETS = set('（）【】［］｛｝《》「」『』〔〕')
HALF_CELL_PUNCT = HALF_CELL_UPPER_RIGHT | HALF_CELL_BRACKETS


def _find_core_root():
    """定位 comic_translate_core 所在目录（ComiTrans 项目根目录）。"""
    candidates = [COMITRANS_DIR, SCRIPT_DIR / '02_繁体转简体']
    for base in candidates:
        if (base / 'comic_translate_core').is_dir():
            return base.resolve()
    raise RuntimeError(
        '找不到 comic_translate_core，请检查模型/代码目录:\n'
        + '\n'.join(f'  {c}' for c in candidates)
    )


CORE_ROOT = _find_core_root()
AI_DIR = CORE_ROOT / 'comic-translate-ai' if (CORE_ROOT / 'comic-translate-ai').is_dir() else AI_DIR
sys.path[:0] = [str(CORE_ROOT), str(AI_DIR / 'main')]

IMAGE_EXTS = {'.jpg', '.jpeg', '.png', '.webp', '.bmp'}


def build_pipeline():
    from comic_translator_pipeline import ComicTranslatorPipeline
    patch_ocr_for_vertical()

    CN = AI_DIR / 'font_file' / 'CN'
    font_map = {
        'dialogue': str(CN / 'special/LXGWWenKai-Regular.ttf'),
        'bold_dialogue': str(CN / 'SourceHanSansSC-Heavy-2.otf'),
        'medium_dialogue': str(CN / 'SourceHanSansSC-Medium-2.otf'),
        'narration': str(CN / 'SourceHanSerifCN-Regular-1.otf'),
        'handwriting': str(CN / 'setofont.ttf'),
        'sfx': str(CN / 'special/SmileySans-Oblique.ttf'),
        'whisper': str(CN / 'special/KleeOne-Regular.ttf'),
        'thought': str(CN / 'SourceHanSansSC-Medium-2.otf'),
        'title': str(CN / 'SourceHanSansSC-Heavy-2.otf'),
    }

    chinese_ocr = AI_DIR / 'models/ppocr/PP-OCRv6_rec_small.onnx'
    if not chinese_ocr.is_file():
        raise FileNotFoundError(
            f'繁体识别模型不存在: {chinese_ocr}\n'
            '请下载 RapidOCR 的 PP-OCRv6_rec_small.onnx（多语言，含繁体中文）到该目录。'
        )

    print('初始化 ComiTrans 流水线 (CPU)...')
    pipeline = ComicTranslatorPipeline(
        det_model_path=str(AI_DIR / 'models/split-detector/detector-v4-s_int8.onnx'),
        lama_path=str(AI_DIR / 'models/manga-lama/lama-manga-dynamic.onnx'),
        font_map=font_map, font_size=16,
        use_gpu=False,
        ocr_backend='ppocr',
        # source_language 用 en 是为了让内置 ppocr 后端启用；实际模型是中英日混合的中文模型。
        ocr_config={'source_language': 'en', 'english_ocr_model': str(chinese_ocr)},
        api_base_url='https://placeholder.invalid/v1',
        api_key='placeholder',
        translation_model='offline',
        target_language='zh-Hans',
        watermark_enabled=False,
    )
    return pipeline, font_map


def _recognize_vertical_safe(ocr_engine, pil):
    """竖条文本旋转到水平再识别，取置信度更高的方向。"""
    results = []
    for angle in (90, 270):
        text, conf = ocr_engine.recognize(pil.rotate(angle, expand=True))
        results.append((text, conf))
    return max(results, key=lambda r: r[1])


def patch_ocr_for_vertical():
    """让 prepare_comic_page 内部的 OCR 也能识别竖条（否则 raw 为空导致不擦字）。"""
    from comic_translate_core.onnx_ppocr import OnnxPPOcr
    original_recognize = OnnxPPOcr.recognize

    def recognize_auto(self, image):
        if image.height > image.width * 1.15:
            results = [original_recognize(self, image.rotate(a, expand=True))
                       for a in (90, 270)]
            return max(results, key=lambda r: r[1])
        return original_recognize(self, image)

    OnnxPPOcr.recognize = recognize_auto


def _rectify_line(points, img_cv, margin_ratio=0.0):
    """把检测到的文本行多边形透视变换成正立的小图，并返回逆变换矩阵。"""
    pts = np.asarray(points, dtype=np.float32).reshape(4, 2)
    h_vec, v_vec = pts[1] - pts[0], pts[3] - pts[0]
    margin = max(2.0, min(12.0, float(np.linalg.norm(v_vec)) * margin_ratio))
    h_unit = h_vec / max(1.0, float(np.linalg.norm(h_vec))) * margin
    v_unit = v_vec / max(1.0, float(np.linalg.norm(v_vec))) * margin
    p = pts + np.asarray([-h_unit - v_unit, h_unit - v_unit,
                          h_unit + v_unit, -h_unit + v_unit])
    p[:, 0] = np.clip(p[:, 0], 0, img_cv.shape[1] - 1)
    p[:, 1] = np.clip(p[:, 1], 0, img_cv.shape[0] - 1)
    lw = int(max(np.linalg.norm(p[1] - p[0]), np.linalg.norm(p[2] - p[3])))
    lh = int(max(np.linalg.norm(p[3] - p[0]), np.linalg.norm(p[2] - p[1])))
    if lw < 2 or lh < 2:
        return None, 0, 0, None
    dest = np.float32([[0, 0], [lw - 1, 0], [lw - 1, lh - 1], [0, lh - 1]])
    matrix = cv2.getPerspectiveTransform(p, dest)
    inv_matrix = cv2.getPerspectiveTransform(dest, p)
    rect = cv2.warpPerspective(img_cv, matrix, (lw, lh), borderMode=cv2.BORDER_REPLICATE)
    return rect, lw, lh, inv_matrix


def _recognize_line_with_boxes(ocr_engine, pil):
    """一行识别三次（90°/270°/放大2倍），逐字按置信度选最佳。

    返回 (text, confidence, boxes, angle)，boxes 为旋转图坐标下的字级框。
    """
    vertical = pil.height > pil.width * 1.15
    specs = ((90, 1), (270, 1), (90, 2)) if vertical else ((0, 1), (0, 2), (0, 3))
    candidates = []
    for angle, scale in specs:
        rotated = pil.rotate(angle, expand=True) if angle else pil
        if scale != 1:
            rotated = rotated.resize(
                (rotated.width * scale, rotated.height * scale), Image.Resampling.LANCZOS
            )
        text, conf, boxes = ocr_engine.recognize_with_boxes(rotated)
        boxes = [(ch, x1 / scale, x2 / scale, c) for ch, x1, x2, c in boxes]
        candidates.append((text.strip(), conf, boxes, angle, scale))

    # 投票不能只比置信度：放大识别常把小标点吃掉但置信度反而更高。
    # 优先选字数多的（标点也是字），字数相同才比置信度。
    text, conf, _boxes, angle, _scale = max(
        candidates, key=lambda r: (len(r[0]), r[1])
    )
    # 位置/字号只取原始尺寸（scale=1）的字框，放大识别仅用于选字内容。
    # 否则放大后映射回来的字框会偏大，写入时字重叠。
    base_boxes = next(b for _, _, b, a, s in candidates if a == angle and s == 1)
    if len(base_boxes) == len(text):
        boxes = base_boxes
    # 逐字投票只替换文字内容，不替换位置。
    for cand_text, _cand_conf, cand_boxes, cand_angle, _s in candidates:
        if cand_angle != angle or len(cand_boxes) != len(boxes) or len(cand_text) != len(text):
            continue
        for i in range(len(text)):
            if cand_boxes[i][3] > boxes[i][3]:
                text = text[:i] + cand_text[i] + text[i + 1:]
    return text, conf, boxes, angle


def _char_boxes_to_image(char_boxes, angle, rect_w, rect_h, inv_matrix):
    """把旋转图中的字级 x 区间还原为正立图坐标，再逆透视回原图 bbox。"""
    result = []
    for ch, x1, x2, conf in char_boxes:
        if angle == 90:
            rect_box = (0.0, x1, float(rect_w - 1), x2)
        elif angle == 270:
            rect_box = (0.0, rect_h - 1 - x2, float(rect_w - 1), rect_h - 1 - x1)
        else:
            rect_box = (x1, 0.0, x2, float(rect_h - 1))
        rx1, ry1, rx2, ry2 = rect_box
        corners = np.array([[[rx1, ry1], [rx2, ry1], [rx2, ry2], [rx1, ry2]]], dtype=np.float32)
        mapped = cv2.perspectiveTransform(corners, inv_matrix)[0]
        gx1, gy1 = mapped.min(axis=0)
        gx2, gy2 = mapped.max(axis=0)
        result.append((ch, float(gx1), float(gy1), float(gx2), float(gy2), conf))
    return result


def process_page_in_place(pipeline, font_map, input_path, output_path):
    """检测每句 → 繁体 OCR（句级+字级位置）→ 繁转简 → 擦字 → 逐字原位嵌回。"""
    from opencc import OpenCC
    from vertical_typesetter import VerticalTypesetter

    cc = OpenCC('t2s')
    prepared = pipeline.prepare_comic_page(str(input_path))
    img_cv = prepared['img_cv']
    ocr_engine = pipeline.ocr_engine.recognizer
    typesetter = VerticalTypesetter(font_map=font_map, font_size=16)

    lines = []
    for box, meta in zip(prepared['bubbles_data'], prepared['bubble_metadata']):
        block = pipeline._ocr_blocks.get(tuple(box[:4]))
        if block is None:
            continue

        # 检测碎片列：粗艺术字气泡常被切成多个极窄列(9~10px) + 一个大框，
        # 此时按气泡 x 中线切成两半，各自旋转 OCR，能正确分出两列文字。
        widths = []
        for poly in block.lines:
            pts = np.asarray(poly, dtype=np.float32).reshape(4, 2)
            widths.append(pts[:, 0].max() - pts[:, 0].min())
        # 碎片特征：既有极窄列(<12px，笔画碎片)，又有很宽的列(>40px，混在一起的框)，
        # 两者宽度悬殊。正常多列竖排的列宽是均匀的(如 14/14/16px)，不能误判。
        very_narrow = sum(1 for w in widths if w < 12)
        wide_cols = sum(1 for w in widths if w > 40)
        fragmented = (len(block.lines) >= 3 and very_narrow >= 2
                      and wide_cols >= 1 and (box[2] - box[0]) > 50)

        if fragmented:
            bx1, by1, bx2, by2 = map(int, box[:4])
            xmid = (bx1 + bx2) // 2
            # 竖排从右到左：右半是第1列，左半是第2列
            for half_x1, half_x2 in [(xmid, bx2), (bx1, xmid)]:
                crop = img_cv[by1:by2, half_x1:half_x2]
                if crop.size == 0:
                    continue
                pil = Image.fromarray(cv2.cvtColor(crop, cv2.COLOR_BGR2RGB))
                # 直接旋转识别（不用透视变换）
                text, conf = None, 0
                for angle in (90, 270):
                    r = pil.rotate(angle, expand=True)
                    t, c = ocr_engine.recognize(r)
                    if c > conf:
                        text, conf = t, c
                if not text or conf < 0.5:
                    continue
                simplified = cc.convert(text.strip())
                if not simplified:
                    continue
                # 构造均匀字框（后面按字数排布，不用 CTC 框）
                lines.append((
                    (float(half_x1), float(by1), float(half_x2), float(by2)),
                    simplified, [], meta['style'],
                    int(meta['target_font_size']), True,
                ))
            continue

        for poly in block.lines:
            rect, lw, lh, inv = _rectify_line(poly, img_cv)
            if rect is None:
                continue
            pil = Image.fromarray(cv2.cvtColor(rect, cv2.COLOR_BGR2RGB))
            text, _conf, boxes, angle = _recognize_line_with_boxes(ocr_engine, pil)
            if not text:
                continue
            simplified = cc.convert(text)
            char_boxes = _char_boxes_to_image(boxes, angle, lw, lh, inv)

            # 末尾孤立小点（如「穿成那样·」的「·」）多为误识别或气泡边框，
            # 不该占一个字的空间，直接去掉。
            if len(simplified) > 2 and simplified[-1] in '·・.．':
                simplified = simplified[:-1]
                char_boxes = char_boxes[:-1]
            # 连续相同标点（如「～～」「……」）常是一次识别被重复，
            # 只保留一个，避免挤占空间压小字号。
            merged = [simplified[0]] if simplified else []
            mboxes = [char_boxes[0]] if char_boxes else []
            for ci in range(1, len(simplified)):
                ch = simplified[ci]
                if ch in '…～~·。、' and ch == merged[-1]:
                    continue
                merged.append(ch)
                if ci < len(char_boxes):
                    mboxes.append(char_boxes[ci])
            simplified = ''.join(merged)
            char_boxes = mboxes

            pts = np.asarray(poly, dtype=np.float32).reshape(4, 2)
            x1, y1 = pts.min(axis=0)
            x2, y2 = pts.max(axis=0)
            lines.append((
                (float(x1), float(y1), float(x2), float(y2)),
                simplified, char_boxes, meta['style'],
                int(meta['target_font_size']), lh > lw,
            ))

    repaired = pipeline.repair_comic_page(prepared)
    canvas = repaired['canvas'].convert('RGB')

    # 大标题：ComiTrans 的 mask 覆盖率常 >90%（粗艺术字），LaMa 会把整块
    # 重绘成灰色。改用「只掩黑字笔画」的精确 mask 重跑 LaMa，保留白底/网点。
    for (sx1, sy1, sx2, sy2), simplified, _cb, _st, _bs, vertical in lines:
        if not simplified or vertical or (sy2 - sy1) < 60:
            continue
        pad = 6
        x1, y1 = max(0, int(sx1) - pad), max(0, int(sy1) - pad)
        x2, y2 = min(img_cv.shape[1], int(sx2) + pad), min(img_cv.shape[0], int(sy2) + pad)
        crop_cv = img_cv[y1:y2, x1:x2]
        gray = cv2.cvtColor(crop_cv, cv2.COLOR_BGR2GRAY)
        # 只把深色笔画标为要擦除；阈值取 Otsu，保留白色背景和网点。
        _, stroke = cv2.threshold(gray, 0, 255, cv2.THRESH_BINARY_INV + cv2.THRESH_OTSU)
        stroke = cv2.morphologyEx(stroke, cv2.MORPH_CLOSE, np.ones((3, 3), np.uint8))
        mask_full = np.zeros(img_cv.shape[:2], np.uint8)
        mask_full[y1:y2, x1:x2] = stroke
        from PIL import Image as PILImage
        # 先把原图那块贴回（恢复被 LaMa 糊掉的背景），再只擦笔画。
        canvas.paste(PILImage.fromarray(cv2.cvtColor(crop_cv, cv2.COLOR_BGR2RGB)),
                     (x1, y1))
        fixed = pipeline.inpainter(canvas, PILImage.fromarray(mask_full))
        canvas = fixed.convert('RGB')

    written = 0
    for (sx1, sy1, sx2, sy2), simplified, char_boxes, style, base_size, vertical in lines:
        direction = 1 if vertical else 0
        n_chars = len(simplified)
        if n_chars == 0:
            continue

        # 每列独立计算：列跨度÷字数 = 字距（格子），字号取格子与横向尺寸的较小值，
        # 留 8% 间距保证字不重叠、不出气泡，其余尽量放大。
        span = (sy2 - sy1) if vertical else (sx2 - sx1)
        # 字必须装进气泡的横向尺寸：竖排看宽度，横排看高度。
        cross = (sx2 - sx1) if vertical else (sy2 - sy1)
        weights = ([0.5 if ch in HALF_CELL_PUNCT else 1.0 for ch in simplified]
                   if vertical else [1.0] * n_chars)
        effective_n = max(1.0, sum(weights))
        cell = span / effective_n
        # 初始字号：字形高度约为字号的 0.9，目标墨迹 = 气泡横向尺寸 × 0.85。
        size = max(10, min(int(cell), int(cross / 0.9)))

        # 原图为黑体漫画字；检测给的 dialogue/sfx 是细楷/斜体，
        # 统一用中等粗细黑体（比 Heavy 稍细一档，避免过粗或过细）。
        use_style = 'medium_dialogue'
        start = sy1 if vertical else sx1

        # 目标墨迹高度 = 气泡横向尺寸 × 0.85。不同字形（如「！」）实际
        # 墨迹比汉字矮，用「渲染→测量→调字号」迭代，保证每个字视觉大小一致。
        target_ink = cell * 0.9 if vertical else min(cell * 0.6, cross * 0.8)

        def ink_height(image, threshold=100):
            gray = cv2.cvtColor(np.asarray(image), cv2.COLOR_RGB2GRAY)
            rows = (gray < threshold).sum(axis=1)
            active = np.flatnonzero(rows > 2)
            return int(active[-1] - active[0] + 1) if len(active) else 0

        # 竖排：逐字算理想字号 → 取汉字中位数 → 按「字号×间距比例」检查整列
        # 是否放得下，放不下就整列一起缩小，保证字号统一且间距随字号等比变化。
        sized = []
        if vertical:
            from PIL import ImageDraw, ImageFont
            font_path = font_map['medium_dialogue']
            GAP_RATIO = 0.18   # 间距 = 字号 × 该比例

            def glyph_ink(ch, trial_size):
                font = ImageFont.truetype(font_path, trial_size)
                tmp = Image.new('L', (trial_size * 2, trial_size * 2), 255)
                ImageDraw.Draw(tmp).text((trial_size // 2, 0), ch, font=font, fill=0)
                g = np.asarray(tmp)
                rows = (g < 100).sum(axis=1)
                active = np.flatnonzero(rows > 2)
                return (active[-1] - active[0] + 1) if len(active) else 0

            # 1) 逐字计算理想字号（只计算，不直接决定写入字号）
            ideal = []
            for ch in simplified:
                t = size
                for _ in range(4):
                    ink = glyph_ink(ch, t)
                    if ink == 0:
                        break
                    ratio = target_ink / ink
                    if abs(ratio - 1.0) < 0.05:
                        break
                    t = max(10, min(int(cross), int(t * ratio)))
                ideal.append(t)
            # 2) 取汉字理想字号的中位数作为列基准（标点不参与，避免误导）
            han = [t for ch, t in zip(simplified, ideal) if '\u4e00' <= ch <= '\u9fff']
            base_font = int(np.median(han)) if han else int(np.median(ideal))
            # 3) 按间距比例检查整列能否放下，放不下就整列缩小。
            #    标点（逗号/顿号/省略号等）在原图中本身占据一大块空白，
            #    即使字形小也要给它额外的间距，否则看起来字挤在一起。
            # 标点只占自己一个格子（step=字号+间距），不再额外加空格。
            # 原来的额外 0.8×字号空格会和标点自身格子重复占位，
            # 导致「标点/空一格/文字」，且压缩整体字号。
            denom = effective_n * (1 + GAP_RATIO) - GAP_RATIO
            max_font = span / denom
            col_font = max(10, min(base_font, int(max_font)))
            sized = [(ch, col_font, 0, 0) for ch in simplified]

        # 横排：直接从原图检测每个字的真实 bbox（CTC 框是均分的，不可靠）。
        # 用投影法在气泡内切出字块，按真实位置/大小写简体字，汉字横向拉伸贴合原图。
        if not vertical:
            from PIL import ImageDraw, ImageFont
            font_path = font_map['medium_dialogue']

            def detect_glyphs(src, x1, y1, x2, y2):
                region = np.asarray(
                    Image.fromarray(src).crop((x1, y1, x2, y2)).convert('L')
                )
                dark = region < 128
                cols = np.flatnonzero(dark.sum(axis=0) > 0)
                groups = []
                if len(cols):
                    s = p = cols[0]
                    for c in cols[1:]:
                        if c - p > 3:
                            groups.append((s, p))
                            s = c
                        p = c
                    groups.append((s, p))
                out = []
                for gx1, gx2 in groups:
                    rows = np.flatnonzero(dark[:, gx1:gx2 + 1].sum(axis=1) > 0)
                    if len(rows):
                        out.append((x1 + gx1, y1 + rows[0], x1 + gx2, y1 + rows[-1]))
                return out

            # 大字标题：擦字后底图有残影/底纹，投影法会把字和背景混在一起
            # （检测出 bw=429px 的错误块）。改用 CTC 字框 + 统一汉字宽度。
            # 小字：投影法更准（CTC 框是均分的），保持原逻辑。
            ctc_heights = [b[4] - b[2] for b in char_boxes]
            big_title = bool(ctc_heights) and np.median(ctc_heights) > 60
            if big_title:
                glyphs = [(int(b[1]), int(b[2]), int(b[3]), int(b[4])) for b in char_boxes]
                han_widths = [gx2 - gx1 + 1 for (gx1, gy1, gx2, gy2), ch in zip(glyphs, simplified)
                              if '\u4e00' <= ch <= '\u9fff']
                uni_w = int(np.median(han_widths)) if han_widths else 0
            else:
                glyphs = detect_glyphs(img_cv, int(sx1), int(sy1), int(sx2), int(sy2))
                if len(glyphs) != n_chars:
                    glyphs = [(int(b[1]), int(b[2]), int(b[3]), int(b[4])) for b in char_boxes]
                uni_w = 0
            for i, ((gx1, gy1, gx2, gy2), simp_ch) in enumerate(zip(glyphs, simplified)):
                bw, bh = max(4, gx2 - gx1 + 1), max(4, gy2 - gy1 + 1)
                if big_title and uni_w:
                    # 大字标题：按等宽重新排布，不用 CTC 原 x1（会重叠）。
                    bw = uni_w if '\u4e00' <= simp_ch <= '\u9fff' else int(uni_w * 0.6)
                    gx1 = sx1 + i * uni_w
                elif uni_w and '\u4e00' <= simp_ch <= '\u9fff':
                    bw = uni_w               # 汉字统一宽度
                fsize = int(bh * 1.1)
                font = ImageFont.truetype(font_path, fsize)
                tmp = Image.new('L', (fsize * 2, fsize * 2), 255)
                ImageDraw.Draw(tmp).text((fsize // 2, 0), simp_ch, font=font, fill=0)
                bbox = tmp.point(lambda v: 255 if v < 128 else 0).getbbox()
                glyph = tmp.crop(bbox) if bbox else tmp
                if '\u4e00' <= simp_ch <= '\u9fff':
                    glyph = glyph.resize((bw, bh), Image.Resampling.LANCZOS)
                else:
                    # 标点保持原始宽高比，只按宽度等比缩放，绝不拉伸高度。
                    # 「…」是横排三点、本身很矮，拉到 bh(108px) 高会变成三条竖线。
                    pw = min(bw, max(2, glyph.width))
                    ph = max(2, int(glyph.height * pw / max(1, glyph.width)))
                    glyph = glyph.resize((pw, ph), Image.Resampling.LANCZOS)
                alpha = glyph.point(lambda v: 255 - v if v < 160 else 0)
                layer = Image.new('RGBA', glyph.size, (0, 0, 0, 0))
                layer.putalpha(alpha)
                # 标点（如横排省略号）字形矮，按字框垂直居中；汉字保持原位。
                paste_y = gy1
                if not ('\u4e00' <= simp_ch <= '\u9fff'):
                    paste_y = gy1 + (bh - glyph.height) / 2
                canvas.paste(layer, (int(gx1), int(paste_y)), layer)
                written += 1
        else:
            # 竖排：统一字号 + 比例间距（间距 = 字号×GAP_RATIO），
            # 按实际墨迹高度居中落在每个步长格子里，整列在跨度内居中。
            from PIL import ImageDraw, ImageFont
            font_path = font_map['medium_dialogue']
            fsize = sized[0][1]
            gap = fsize * GAP_RATIO
            step = fsize + gap          # 字号 + 间距，字号越大间距越大
            font = ImageFont.truetype(font_path, fsize)
            glyphs = []
            # 竖排标点需旋转 90°（括号、省略号、破折号等），与 typesetter 一致。
            ROTATE_PUNCT = set('—-…（）【】［］｛｝《》「」『』〔〕～~')
            for simp_ch in simplified:
                tmp = Image.new('L', (fsize * 2, fsize * 2), 255)
                ImageDraw.Draw(tmp).text((fsize // 2, 0), simp_ch, font=font, fill=0)
                bbox = tmp.point(lambda v: 255 if v < 128 else 0).getbbox()
                g = tmp.crop(bbox) if bbox else tmp
                if simp_ch in ROTATE_PUNCT:
                    g = g.rotate(-90, expand=True, resample=Image.Resampling.BICUBIC)
                    bb = g.point(lambda v: 255 if v < 128 else 0).getbbox()
                    if bb:
                        g = g.crop(bb)
                glyphs.append(g)
            # 逗号/句号/顿号只占半个 step，贴在右上；其余字仍占整格。
            advances = [step * w for w in weights]
            total_h = sum(advances) - gap * weights[-1]
            cursor = sy1 + (span - total_h) / 2
            center_x = int((sx1 + sx2) // 2)
            available_width = max(4, int(cross - 6))
            for simp_ch, glyph, advance in zip(simplified, glyphs, advances):
                alpha = glyph.point(lambda v: 255 - v if v < 160 else 0)
                layer = Image.new('RGBA', glyph.size, (0, 0, 0, 0))
                layer.putalpha(alpha)
                if simp_ch in HALF_CELL_UPPER_RIGHT:
                    margin = max(1, int(fsize * 0.08))
                    gx = center_x + available_width // 2 - margin - glyph.width
                    gy = int(cursor + margin)
                else:
                    gx = center_x - glyph.width // 2
                    gy = int(cursor + (fsize - glyph.height) / 2)
                canvas.paste(layer, (gx, gy), layer)
                cursor += advance
                written += 1

    out = Path(output_path)
    out.parent.mkdir(parents=True, exist_ok=True)
    canvas.save(out)
    return written


def process_zip(zip_path):
    zip_path = Path(zip_path).resolve()
    if not zip_path.exists():
        print(f'错误: 文件不存在: {zip_path}')
        sys.exit(1)

    stem = zip_path.stem
    out_zip = zip_path.parent / f'{stem}简体.zip'
    print(f'输入: {zip_path.name}')
    print(f'输出: {out_zip.name}')

    pipeline, font_map = build_pipeline()

    tmp_dir = Path(tempfile.mkdtemp(prefix='t2s_zip_'))
    print(f'临时目录: {tmp_dir}')

    try:
        with zipfile.ZipFile(zip_path, 'r') as zf:
            zf.extractall(tmp_dir)
        print('解压完成')

        images = sorted([f for f in tmp_dir.rglob('*')
                        if f.is_file() and f.suffix.lower() in IMAGE_EXTS])
        if not images:
            print('压缩包里没有图片!')
            return

        print(f'找到 {len(images)} 张图片，开始繁转简...')
        t0 = time.time()
        ok = 0

        for i, img_path in enumerate(images):
            try:
                process_page_in_place(pipeline, font_map, str(img_path), str(img_path))
                ok += 1
            except Exception as ex:
                print(f'  警告: {img_path.name} 处理失败: {ex}')
            if (i + 1) % 5 == 0 or i == 0 or i == len(images) - 1:
                print(f'  [{i+1}/{len(images)}] {img_path.name} 累计{time.time()-t0:.0f}s', flush=True)

        print(f'繁转简完成: {ok}/{len(images)} 张，耗时 {time.time()-t0:.0f}s')

        print('重新打包...')
        with zipfile.ZipFile(out_zip, 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
            for f in tmp_dir.rglob('*'):
                if f.is_file():
                    zf.write(f, f.relative_to(tmp_dir))

        size_mb = out_zip.stat().st_size / 1024 / 1024
        print(f'完成: {out_zip} ({size_mb:.1f} MB)')

    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)
        print('临时目录已清理')


def main():
    parser = argparse.ArgumentParser(description='一键压缩包繁体转简体（按列原位替换）')
    parser.add_argument('zip_file', help='要处理的 zip 压缩包路径')
    args = parser.parse_args()
    process_zip(args.zip_file)


if __name__ == '__main__':
    main()
