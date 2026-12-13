#!/usr/bin/env python3
"""
第二步：按翻译后的文字索引 JSON，把日文原图 zip 里的文字原位写回中文。

用法:
    python3 ja_apply_index_zip.py <原图.zip> <翻译JSON.zip> [-o 输出.zip]

输入:
    原图.zip          原始漫画图片压缩包
    翻译JSON.zip      ja_extract_index_zip.py 生成、已翻译好的 JSON 包

输出:
    <原名>翻译写回.zip  默认保存在原图 zip 同目录

说明:
    - 文字内容、气泡/列/单字坐标全部来自索引 JSON，不按 OCR 结果改字。
    - 擦字沿用 auto_t2s_zip.py 的完整流程：ComiTrans 检测 + repair_comic_page() + LaMa；
      只有该流程失败时，才回退到按 JSON 字框生成的笔画 mask。
    - 横排大字沿用完整脚本的「只掩黑字笔画」二次修复，避免整块被 LaMa 糊掉。
    - TXT 包只用于人工校验，本脚本不读取。
    - 擦字流水线换成 CharSpot 日语 OCR，确保日文原文能被检测到并擦除。
"""

import argparse
import io
import json
import math
import os
import sys
import tempfile
import time
import zipfile
from functools import lru_cache
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont

import auto_t2s_zip as base
import ja_extract_index_zip as ja
import t2s_extract_index_zip as idx

IMAGE_EXTS = base.IMAGE_EXTS
GAP_RATIO = 0.18
MIN_COLUMN_GAP = 3.0
ROTATE_PUNCT = set('—-…（）【】［］｛｝《》「」『』〔〕～~')
HALF_CELL_UPPER_RIGHT = set('，。、')
HALF_CELL_BRACKETS = set('（）【】［］｛｝《》「」『』〔〕')
HALF_CELL_PUNCT = HALF_CELL_UPPER_RIGHT | HALF_CELL_BRACKETS
PUNCT_TO_COLLAPSE = set('，。、！？：；…⋯～~・·—－「」『』（）【】《》〈〉')
IMAGE_FORMATS = {
    '.jpg': 'JPEG',
    '.jpeg': 'JPEG',
    '.png': 'PNG',
    '.webp': 'WEBP',
    '.bmp': 'BMP',
}


def _normalize_name(name):
    parts = str(name).replace('\\', '/').split('/')
    if any(part == '..' for part in parts):
        return ''
    parts = [part for part in parts if part and part != '.']
    return '/'.join(parts)


def _iter_zip_files(zip_path):
    with zipfile.ZipFile(zip_path, 'r') as zf:
        for info in zf.infolist():
            if info.is_dir():
                continue
            name = _normalize_name(info.filename)
            if name:
                yield name, zf.read(info)


def _load_index_zip(zip_path):
    indexes = {}
    for name, data in _iter_zip_files(zip_path):
        if not name.lower().endswith('.json'):
            continue
        key = name[:-5]
        try:
            doc = json.loads(data.decode('utf-8'))
        except Exception as ex:
            print(f'  警告: 索引 {name} 解析失败: {ex}', flush=True)
            continue
        rel = doc.get('image')
        if isinstance(rel, str) and rel.strip():
            key = rel.strip().replace('\\', '/')
        indexes[key] = doc
    return indexes


def _open_image(data):
    img = Image.open(io.BytesIO(data))
    img.load()
    return img.convert('RGB')


def _encode_image(img, name):
    fmt = IMAGE_FORMATS.get(Path(name).suffix.lower(), 'PNG')
    buf = io.BytesIO()
    if fmt == 'JPEG':
        img.save(buf, format=fmt, quality=95, subsampling=0)
    else:
        img.save(buf, format=fmt)
    return buf.getvalue()


def _clip_bbox(bbox, width, height):
    if not bbox or len(bbox) < 4:
        return None
    try:
        x1, y1, x2, y2 = [float(v) for v in bbox[:4]]
    except (TypeError, ValueError):
        return None
    left = max(0, min(width - 1, int(round(min(x1, x2)))))
    top = max(0, min(height - 1, int(round(min(y1, y2)))))
    right = max(left + 1, min(width, int(round(max(x1, x2)))))
    bottom = max(top + 1, min(height, int(round(max(y1, y2)))))
    return left, top, right, bottom


def _collect_mask_boxes(doc, width, height):
    boxes = []
    for bubble in doc.get('bubbles', []):
        has_text = False
        for column in bubble.get('columns', []):
            chars = column.get('chars') or []
            if chars:
                for item in chars:
                    box = _clip_bbox(item.get('bbox'), width, height)
                    if box:
                        boxes.append(box)
                        has_text = True
            else:
                box = _clip_bbox(column.get('bbox'), width, height)
                if box:
                    boxes.append(box)
                    has_text = True
        if not has_text:
            box = _clip_bbox(bubble.get('bbox'), width, height)
            if box:
                boxes.append(box)
    return boxes


def _make_stroke_mask(img_cv, boxes, pad=2, dilate=2):
    mask = np.zeros(img_cv.shape[:2], dtype=np.uint8)
    height, width = mask.shape
    for x1, y1, x2, y2 in boxes:
        xa, ya = max(0, x1 - pad), max(0, y1 - pad)
        xb, yb = min(width, x2 + pad), min(height, y2 + pad)
        crop = img_cv[ya:yb, xa:xb]
        if crop.size == 0:
            continue
        gray = cv2.cvtColor(crop, cv2.COLOR_BGR2GRAY)
        if np.median(gray) < 110:
            _, stroke = cv2.threshold(gray, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
        else:
            _, stroke = cv2.threshold(gray, 0, 255, cv2.THRESH_BINARY_INV + cv2.THRESH_OTSU)
        mask[ya:yb, xa:xb] = np.maximum(mask[ya:yb, xa:xb], stroke)
    if dilate > 0:
        mask = cv2.dilate(mask, np.ones((3, 3), np.uint8), iterations=dilate)
    return mask


def _make_rect_mask(shape, boxes, pad=2):
    mask = np.zeros(shape, dtype=np.uint8)
    height, width = shape
    for x1, y1, x2, y2 in boxes:
        xa, ya = max(0, x1 - pad), max(0, y1 - pad)
        xb, yb = min(width, x2 + pad), min(height, y2 + pad)
        mask[ya:yb, xa:xb] = 255
    return mask


@lru_cache(maxsize=None)
def _font(path, size):
    return ImageFont.truetype(path, size)


def _render_glyph(ch, size, font_path, rotate=False):
    font = _font(font_path, size)
    tmp = Image.new('L', (size * 3, size * 3), 255)
    ImageDraw.Draw(tmp).text((size, size // 6), ch, font=font, fill=0)
    ink = tmp.point(lambda value: 255 if value < 128 else 0)
    bbox = ink.getbbox()
    glyph = tmp.crop(bbox) if bbox else tmp
    if rotate:
        glyph = glyph.rotate(-90, expand=True, resample=Image.Resampling.BICUBIC)
        bbox = glyph.point(lambda value: 255 if value < 128 else 0).getbbox()
        if bbox:
            glyph = glyph.crop(bbox)
    return glyph


def _alpha_layer(glyph):
    alpha = glyph.point(lambda value: 255 - value if value < 160 else 0)
    layer = Image.new('RGBA', glyph.size, (0, 0, 0, 0))
    layer.putalpha(alpha)
    return layer


def _is_cjk(ch):
    return '\u4e00' <= ch <= '\u9fff'


def _synthetic_char_boxes(text, bbox, vertical):
    x1, y1, x2, y2 = bbox
    span = (y2 - y1) if vertical else (x2 - x1)
    cross = (x2 - x1) if vertical else (y2 - y1)
    cell = max(1.0, span / max(1, len(text)))
    inset = min(2.0, cross * 0.08)
    boxes = []
    for i in range(len(text)):
        if vertical:
            cy = y1 + cell * (i + 0.5)
            boxes.append((x1 + inset, cy - cell * 0.45, x2 - inset, cy + cell * 0.45))
        else:
            cx = x1 + cell * (i + 0.5)
            boxes.append((cx - cell * 0.45, y1 + inset, cx + cell * 0.45, y2 - inset))
    return [
        (int(max(0, min(x1, x2))), int(max(0, min(y1, y2))),
         int(max(1, max(x1, x2))), int(max(1, max(y1, y2))))
        for x1, y1, x2, y2 in boxes
    ]


def _column_char_items(column, bbox, vertical, width, height):
    text = column.get('text')
    chars = column.get('chars') or []
    if not isinstance(text, str) or not text:
        text = ''.join(str(item.get('char', '')) for item in chars)
    text = ''.join(ch for ch in text if ch)
    if not text:
        return [], []

    if len(chars) == len(text):
        boxes = []
        for item in chars:
            box = _clip_bbox(item.get('bbox'), width, height)
            if box is None:
                box = _clip_bbox(bbox, width, height) or (0, 0, 1, 1)
            boxes.append(box)
    else:
        boxes = _synthetic_char_boxes(
            text, _clip_bbox(bbox, width, height) or (0, 0, width, height), vertical
        )
    return list(text), boxes


def _write_vertical(canvas, column, font_path, width, height, stats):
    bbox = _clip_bbox(column.get('bbox'), width, height)
    if bbox is None:
        return 0
    text, _boxes = _column_char_items(column, bbox, True, width, height)
    n_chars = len(text)
    if not n_chars:
        return 0

    x1, y1, x2, y2 = bbox
    span, cross = y2 - y1, x2 - x1
    if span < 2 or cross < 2:
        return 0

    weights = [0.5 if ch in HALF_CELL_PUNCT else 1.0 for ch in text]
    effective_n = max(1.0, sum(weights))
    cell = span / effective_n
    target_ink = cell * 0.9
    initial = max(10, min(int(cell), int(cross / 0.9)))
    ideal = []
    for ch in text:
        size = initial
        for _ in range(4):
            ink = _render_glyph(ch, size, font_path).height
            if ink <= 0:
                break
            ratio = target_ink / ink
            if abs(ratio - 1.0) < 0.05:
                break
            size = max(10, min(int(cross), int(size * ratio)))
        ideal.append(size)

    han = [size for ch, size in zip(text, ideal) if _is_cjk(ch)]
    base_font = int(np.median(han)) if han else int(np.median(ideal))
    denom = effective_n * (1 + GAP_RATIO) - GAP_RATIO
    col_font = max(10, min(base_font, int(span / denom)))
    step = col_font * (1 + GAP_RATIO)
    advances = [step * w for w in weights]
    total_h = sum(advances) - col_font * GAP_RATIO * weights[-1]
    cursor = column.get('first_char_y')
    if cursor is None:
        cursor = y1 + (span - total_h) / 2
    cursor = float(cursor)
    center_x = (x1 + x2) // 2
    available_width = max(4, int(cross - 6))

    for ch, advance in zip(text, advances):
        glyph = _render_glyph(ch, col_font, font_path, rotate=(ch in ROTATE_PUNCT))
        layer = _alpha_layer(glyph)
        if ch in HALF_CELL_UPPER_RIGHT:
            margin = max(1, int(col_font * 0.08))
            gx = int(center_x + available_width / 2 - margin - glyph.width)
            gy = int(cursor + margin)
        else:
            gx = int(center_x - glyph.width / 2)
            gy = int(cursor + (col_font - glyph.height) / 2)
        canvas.paste(layer, (gx, gy), layer)
        cursor += advance
    return n_chars


def _detect_glyphs(src_cv, x1, y1, x2, y2):
    region = cv2.cvtColor(src_cv[y1:y2, x1:x2], cv2.COLOR_BGR2GRAY)
    dark = region < 160
    cols = np.flatnonzero(dark.sum(axis=0) > 0)
    groups = []
    if len(cols):
        start = prev = int(cols[0])
        for value in cols[1:]:
            value = int(value)
            if value - prev > 3:
                groups.append((start, prev))
                start = value
            prev = value
        groups.append((start, prev))

    out = []
    for gx1, gx2 in groups:
        rows = np.flatnonzero(dark[:, gx1:gx2 + 1].sum(axis=1) > 0)
        if len(rows):
            out.append((x1 + gx1, y1 + int(rows[0]), x1 + gx2 + 1, y1 + int(rows[-1]) + 1))
    return out


def _write_horizontal(canvas, src_cv, column, font_path, width, height, stats):
    bbox = _clip_bbox(column.get('bbox'), width, height)
    if bbox is None:
        return 0
    text, boxes = _column_char_items(column, bbox, False, width, height)
    n_chars = len(text)
    if not n_chars:
        return 0

    x1, y1, x2, y2 = bbox
    heights = [box[3] - box[1] for box in boxes]
    big_title = bool(heights) and float(np.median(heights)) > 60
    uni_w = 0

    if column.get('force_char_boxes'):
        glyph_boxes = list(boxes)
        stats['forced_frames'] += 1
    elif big_title:
        glyph_boxes = list(boxes)
        han_widths = [
            box[2] - box[0] for box, ch in zip(glyph_boxes, text) if _is_cjk(ch)
        ]
        if han_widths:
            uni_w = int(np.median(han_widths))
        if uni_w:
            glyph_boxes = [
                (x1 + i * uni_w, box[1], x1 + (i + 1) * uni_w, box[3])
                for i, box in enumerate(glyph_boxes)
            ]
    else:
        glyph_boxes = _detect_glyphs(src_cv, x1, y1, x2, y2)
        if len(glyph_boxes) != n_chars:
            glyph_boxes = list(boxes)
            stats['fallback_frames'] += 1

    for ch, box in zip(text, glyph_boxes):
        gx1, gy1, gx2, gy2 = box
        bw, bh = max(4, gx2 - gx1), max(4, gy2 - gy1)
        if uni_w and _is_cjk(ch):
            bw = uni_w
        elif big_title and uni_w:
            bw = int(uni_w * 0.6)

        glyph = _render_glyph(ch, int(bh * 1.1), font_path)
        if _is_cjk(ch):
            glyph = glyph.resize((bw, bh), Image.Resampling.LANCZOS)
        else:
            pw = min(bw, max(2, glyph.width))
            ph = max(2, int(glyph.height * pw / max(1, glyph.width)))
            glyph = glyph.resize((pw, ph), Image.Resampling.LANCZOS)

        layer = _alpha_layer(glyph)
        paste_y = gy1 if _is_cjk(ch) else gy1 + (bh - glyph.height) / 2
        canvas.paste(layer, (int(gx1), int(paste_y)), layer)
    return n_chars


def _native_repair_page(pipeline, data, suffix, src_img):
    fd, tmp_path = tempfile.mkstemp(suffix=suffix or '.png')
    try:
        with os.fdopen(fd, 'wb') as handle:
            handle.write(data)
        prepared = pipeline.prepare_comic_page(tmp_path)
        repaired = pipeline.repair_comic_page(prepared)
        return repaired['canvas'].convert('RGB'), prepared
    finally:
        try:
            os.unlink(tmp_path)
        except OSError:
            pass


def _fix_large_titles(canvas, pipeline, src_cv, src_img, doc, width, height, stats):
    for bubble in doc.get('bubbles', []):
        for column in bubble.get('columns', []):
            if str(column.get('direction', '')).startswith('vertical'):
                continue
            column_bbox = _clip_bbox(column.get('bbox'), width, height)
            if column_bbox is None:
                continue
            sx1, sy1, sx2, sy2 = column_bbox
            if sy2 - sy1 < 60:
                continue
            text, _boxes = _column_char_items(column, column_bbox, False, width, height)
            if not text:
                continue

            pad = 6
            x1, y1 = max(0, sx1 - pad), max(0, sy1 - pad)
            x2, y2 = min(width, sx2 + pad), min(height, sy2 + pad)
            crop_cv = src_cv[y1:y2, x1:x2]
            if crop_cv.size == 0:
                continue

            gray = cv2.cvtColor(crop_cv, cv2.COLOR_BGR2GRAY)
            # 完整脚本的这套二次修复是给「白底黑字大标题」用的。
            # 彩色背景或浅色字会把它误当成黑笔画，擦完反而留下原字，
            # 所以只在接近白纸的背景上启用。
            if float(np.median(gray)) < 200:
                continue
            _, stroke = cv2.threshold(gray, 0, 255, cv2.THRESH_BINARY_INV + cv2.THRESH_OTSU)
            stroke = cv2.morphologyEx(stroke, cv2.MORPH_CLOSE, np.ones((3, 3), np.uint8))
            if not np.any(stroke) or float(stroke.mean() / 255) > 0.35:
                continue

            mask_full = np.zeros((height, width), dtype=np.uint8)
            mask_full[y1:y2, x1:x2] = stroke
            canvas.paste(src_img.crop((x1, y1, x2, y2)), (x1, y1))
            canvas = pipeline.inpainter(canvas, Image.fromarray(mask_full)).convert('RGB')
            stats['large_title_fix'] += 1
    return canvas


def _bbox_iou(a, b):
    if not a or not b:
        return 0.0
    ix1, iy1 = max(a[0], b[0]), max(a[1], b[1])
    ix2, iy2 = min(a[2], b[2]), min(a[3], b[3])
    if ix2 <= ix1 or iy2 <= iy1:
        return 0.0
    inter = (ix2 - ix1) * (iy2 - iy1)
    area_a = (a[2] - a[0]) * (a[3] - a[1])
    area_b = (b[2] - b[0]) * (b[3] - b[1])
    return inter / max(1, area_a + area_b - inter)


def _dedupe_bubbles(doc, width, height, stats):
    keep = []
    for bubble in doc.get('bubbles', []):
        text = bubble.get('text', '')
        bbox = _clip_bbox(bubble.get('bbox'), width, height)
        duplicate = False
        for old in keep:
            if old.get('text', '') != text:
                continue
            old_bbox = _clip_bbox(old.get('bbox'), width, height)
            if _bbox_iou(bbox, old_bbox) >= 0.6:
                duplicate = True
                break
        if duplicate:
            stats['duplicate_bubbles'] += 1
            continue
        keep.append(bubble)
    for i, bubble in enumerate(keep, 1):
        bubble['id'] = i
    doc['bubbles'] = keep
    doc['bubble_count'] = len(keep)


def _collapse_text_punctuation(text, stats):
    kept = []
    prev_punct = False
    for ch in text:
        if ch in PUNCT_TO_COLLAPSE:
            if prev_punct:
                stats['punctuation_collapsed'] += 1
                continue
            kept.append('…' if ch == '⋯' else ch)
            prev_punct = True
        else:
            kept.append(ch)
            prev_punct = False
    return ''.join(kept)


def _collapse_repeated_punctuation(doc, stats):
    for bubble in doc.get('bubbles', []):
        if not str(bubble.get('direction', '')).startswith('vertical'):
            continue
        columns = bubble.get('columns', [])
        if len(columns) < 2:
            continue
        for column in columns:
            text = column.get('text', '')
            chars = column.get('chars', [])
            if not text:
                continue
            kept_text = []
            kept_chars = []
            prev_punct = False
            for i, ch in enumerate(text):
                if ch in PUNCT_TO_COLLAPSE:
                    if prev_punct:
                        stats['punctuation_collapsed'] += 1
                        continue
                    kept_text.append('…' if ch == '⋯' else ch)
                    prev_punct = True
                else:
                    kept_text.append(ch)
                    prev_punct = False
                if i < len(chars):
                    kept_chars.append(chars[i])
            if len(kept_text) == len(text):
                continue
            for index, char in enumerate(kept_chars, 1):
                char['index'] = index
            column['text'] = ''.join(kept_text)
            column['chars'] = kept_chars
            column['char_count'] = len(kept_text)
        bubble['text'] = ''.join(column.get('text', '') for column in bubble.get('columns', []))
        bubble['char_count'] = sum(column.get('char_count', 0) for column in bubble.get('columns', []))


def _distribute_counts(total, heights):
    """优先平均分配，只把零头给更高的列，避免某列只有两三个字。"""
    n = max(1, len(heights))
    base, remainder = divmod(total, n)
    counts = [base] * n
    order = sorted(range(n), key=lambda i: heights[i], reverse=True)
    for index in order[:remainder]:
        counts[index] += 1
    return counts


def _estimate_columns_font(col_boxes, text_len):
    heights = [max(1, box[3] - box[1]) for box in col_boxes]
    counts = _distribute_counts(text_len, heights)
    scores = []
    for box, count in zip(col_boxes, counts):
        span, cross = box[3] - box[1], box[2] - box[0]
        denom = count * (1 + GAP_RATIO) - GAP_RATIO
        scores.append(min(span / max(1, denom), cross / 0.9))
    return min(scores) if scores else 0.0


def _split_vertical_columns(doc, prepared, width, height, stats):
    """把日文索引里合成的一列，按原检测列数或气泡尺寸自动拆成多列。"""
    if prepared is None:
        return
    ocr_blocks = getattr(prepared, '_ocr_blocks', {}) or {}
    for bubble in doc.get('bubbles', []):
        if not str(bubble.get('direction', '')).startswith('vertical'):
            continue
        columns = bubble.get('columns') or []
        if len(columns) > 1:
            continue
        text = columns[0].get('text', '') if columns else bubble.get('text', '')
        if not text:
            continue
        collapsed = _collapse_text_punctuation(text, stats)
        if collapsed != text:
            text = collapsed
            if columns:
                columns[0]['text'] = text
            bubble['text'] = text
        bbox = _clip_bbox(bubble.get('bbox'), width, height)
        if bbox is None:
            continue

        key = tuple(int(round(v)) for v in bubble.get('bbox', [])[:4])
        bx1, by1, bx2, by2 = bbox
        extra = min(24, max(0, int((by2 - by1) * 0.2)))
        if extra and by2 + extra <= height:
            bbox = (bx1, by1, bx2, by2 + extra)
            bubble['bbox'] = [bx1, by1, bx2, by2 + extra]

        detector_boxes = []
        block = ocr_blocks.get(key)
        x1, y1, x2, y2 = bbox
        max_cols = max(1, int((x2 - x1) // 16))
        if block is not None:
            for poly in block.lines:
                clipped = _clip_bbox(idx._poly_bbox(poly), width, height)
                if clipped and (clipped[2] - clipped[0]) >= 6 and (clipped[3] - clipped[1]) >= 20:
                    detector_boxes.append(clipped)
            detector_boxes.sort(key=lambda box: -(box[0] + box[2]) / 2.0)
            if len(detector_boxes) > max_cols:
                detector_boxes = []

        candidates = []
        if detector_boxes:
            candidates.append(detector_boxes)
        for n_cols in range(1, min(max_cols, len(text)) + 1):
            slot = (x2 - x1) / n_cols
            candidates.append([
                (x2 - (i + 1) * slot, y1, x2 - i * slot, y2)
                for i in range(n_cols)
            ])
        if not candidates:
            continue
        scored = []
        for boxes in candidates:
            if len(boxes) > len(text):
                continue
            scored.append((len(boxes), _estimate_columns_font(boxes, len(text)), boxes))
        if not scored:
            continue
        col_boxes = max(scored, key=lambda item: item[1])[2]
        if len(col_boxes) < 2:
            continue

        if len(col_boxes) > len(text):
            col_boxes = col_boxes[:len(text)]
        if len(col_boxes) < 2:
            continue

        heights = [max(1, box[3] - box[1]) for box in col_boxes]
        counts = _distribute_counts(len(text), heights)

        chunks = []
        cursor = 0
        for count in counts:
            chunks.append(text[cursor:cursor + count])
            cursor += count

        # 标点不能作为新列的第一个字：挪到上一列末尾，允许上一列略微溢出。
        for i in range(1, len(chunks)):
            if chunks[i] and chunks[i][0] in PUNCT_TO_COLLAPSE:
                chunks[i - 1] += chunks[i][0]
                chunks[i] = chunks[i][1:]
                stats['punctuation_moved'] += 1

        new_columns = []
        for box, chunk in zip(col_boxes, chunks):
            if chunk:
                new_columns.append(idx._make_column(chunk, [], box, True))
        if len(new_columns) > 1:
            bubble['columns'] = new_columns
            bubble['column_count'] = len(new_columns)
            bubble['char_count'] = sum(c['char_count'] for c in new_columns)
            stats['split_columns'] += 1


def _unify_vertical_font(doc, width, height, stats):
    """同一气泡的竖排列使用共同字号，取各列可容纳的最小上限。"""
    for bubble in doc.get('bubbles', []):
        if not str(bubble.get('direction', '')).startswith('vertical'):
            continue
        columns = bubble.get('columns', [])
        if len(columns) < 2:
            continue
        sizes = []
        for column in columns:
            box = _clip_bbox(column.get('bbox'), width, height)
            text = column.get('text', '')
            if box is None or not text:
                continue
            n = len(text)
            span, cross = box[3] - box[1], box[2] - box[0]
            denom = n * (1 + GAP_RATIO) - GAP_RATIO
            sizes.append(min(span / max(1, denom), cross / 0.9))
        if not sizes:
            continue
        centers = []
        for column in columns:
            box = _clip_bbox(column.get('bbox'), width, height)
            if box is not None:
                centers.append((box[0] + box[2]) / 2.0)
        gap_limit = None
        if len(centers) >= 2:
            centers.sort(reverse=True)
            min_distance = min(a - b for a, b in zip(centers, centers[1:]))
            gap_limit = (min_distance - MIN_COLUMN_GAP) / 0.9
        target = min(sizes)
        if gap_limit is not None:
            target = min(target, gap_limit)
        target = max(10.0, target)
        for column in columns:
            box = _clip_bbox(column.get('bbox'), width, height)
            text = column.get('text', '')
            if box is None or not text:
                continue
            n = len(text)
            cross = target * 0.9
            span = target * (n * (1 + GAP_RATIO) - GAP_RATIO)
            cx, cy = (box[0] + box[2]) / 2.0, (box[1] + box[3]) / 2.0
            new_box = [
                round(cx - cross / 2, 1), round(cy - span / 2, 1),
                round(cx + cross / 2, 1), round(cy + span / 2, 1),
            ]
            column_id = column.get('column_id')
            rebuilt = idx._make_column(text, [], new_box, True)
            if column_id is not None:
                rebuilt['column_id'] = column_id
            column.update(rebuilt)
        stats['unified_bubbles'] += 1


def _align_vertical_columns(doc, width, height, stats):
    for bubble in doc.get('bubbles', []):
        if not str(bubble.get('direction', '')).startswith('vertical'):
            continue
        columns = bubble.get('columns', [])
        if len(columns) < 2:
            continue
        boxes = [_clip_bbox(column.get('bbox'), width, height) for column in columns]
        if any(box is None for box in boxes):
            continue

        cursor_tops = []
        total_heights = []
        for column, box in zip(columns, boxes):
            n = max(1, len(column.get('text', '')))
            span, cross = box[3] - box[1], box[2] - box[0]
            denom = n * (1 + GAP_RATIO) - GAP_RATIO
            font = max(10.0, min(span / denom, cross / 0.9))
            total_h = font * denom
            total_heights.append(total_h)
            cursor_tops.append(box[1] + (span - total_h) / 2.0)

        bubble_box = _clip_bbox(bubble.get('bbox'), width, height)
        bubble_top = float(bubble_box[1]) if bubble_box else max(cursor_tops)
        common_cursor = bubble_top + 2.0
        if common_cursor + max(total_heights) > height:
            common_cursor = height - max(total_heights)
        if common_cursor < 0:
            common_cursor = 0.0
        for column in columns:
            column['first_char_y'] = round(common_cursor, 1)
        stats['aligned_bubbles'] += 1


def _restore_preserved_regions(canvas, src_img, doc, width, height, stats):
    for bbox in doc.get('preserve_bboxes', []):
        box = _clip_bbox(bbox, width, height)
        if box is None:
            continue
        canvas.paste(src_img.crop(box), (box[0], box[1]))
        stats['preserved_regions'] += 1
    return canvas


def process_page(pipeline, font_path, src_img, doc, stats, data, name):
    src_cv = cv2.cvtColor(np.asarray(src_img), cv2.COLOR_RGB2BGR)
    height, width = src_cv.shape[:2]

    declared_w, declared_h = doc.get('image_width'), doc.get('image_height')
    if declared_w and declared_h:
        if abs(int(declared_w) - width) > 2 or abs(int(declared_h) - height) > 2:
            stats['size_mismatch'] += 1
            print(
                f'  警告: 索引尺寸 {declared_w}x{declared_h} 与图片 {width}x{height} 不一致，按图片实际尺寸写回',
                flush=True,
            )

    prepared = None
    try:
        canvas, prepared = _native_repair_page(pipeline, data, Path(name).suffix, src_img)
    except Exception as ex:
        stats['native_repair_failed'] += 1
        print(f'  警告: {name} 原生擦字失败，改用字框 mask: {ex}', flush=True)
        boxes = _collect_mask_boxes(doc, width, height)
        mask = _make_stroke_mask(src_cv, boxes)
        if not np.any(mask):
            mask = _make_rect_mask(src_cv.shape[:2], boxes)
            stats['mask_fallback'] += 1
        canvas = pipeline.inpainter(src_img, Image.fromarray(mask))

    _dedupe_bubbles(doc, width, height, stats)
    _collapse_repeated_punctuation(doc, stats)
    _split_vertical_columns(doc, prepared, width, height, stats)
    _unify_vertical_font(doc, width, height, stats)
    _align_vertical_columns(doc, width, height, stats)
    canvas = _fix_large_titles(canvas, pipeline, src_cv, src_img, doc, width, height, stats)
    canvas = _restore_preserved_regions(canvas, src_img, doc, width, height, stats)

    written = 0
    bubbles = doc.get('bubbles', [])
    for bubble in bubbles:
        for column in bubble.get('columns', []):
            vertical = str(column.get('direction', '')).startswith('vertical')
            if vertical:
                written += _write_vertical(canvas, column, font_path, width, height, stats)
            else:
                written += _write_horizontal(canvas, src_cv, column, font_path, width, height, stats)
    stats['bubbles'] += len(bubbles)
    stats['chars'] += written
    return canvas


def main():
    parser = argparse.ArgumentParser(description='按翻译 JSON 把日文图片文字原位写回中文')
    parser.add_argument('image_zip', help='原图 zip 压缩包')
    parser.add_argument('index_zip', help='t2s_extract_index_zip.py 生成的索引 JSON zip')
    parser.add_argument('-o', '--output', help='输出 zip 路径，默认 <原图名>翻译写回.zip')
    parser.add_argument('--force', action='store_true', help='覆盖已存在的输出文件')
    parser.add_argument('--limit', type=int, default=0, help='只处理前 N 张图片，0 表示全部')
    args = parser.parse_args()

    image_zip = Path(args.image_zip).resolve()
    index_zip = Path(args.index_zip).resolve()
    for path in (image_zip, index_zip):
        if not path.is_file():
            print(f'错误: 文件不存在: {path}')
            sys.exit(1)

    output = Path(args.output).resolve() if args.output else image_zip.parent / f'{image_zip.stem}翻译写回.zip'
    if output in (image_zip, index_zip):
        print('错误: 输出路径不能等于输入文件')
        sys.exit(1)
    if output.exists() and not args.force:
        print(f'错误: 输出文件已存在: {output}\n如需覆盖请加 --force')
        sys.exit(1)

    indexes = _load_index_zip(index_zip)
    if not indexes:
        print('错误: 索引包里没有可用的 JSON')
        sys.exit(1)

    with zipfile.ZipFile(image_zip, 'r') as zf:
        entries = {}
        for info in zf.infolist():
            if info.is_dir():
                continue
            name = _normalize_name(info.filename)
            if name:
                entries[name] = info

    images = sorted(name for name in entries if Path(name).suffix.lower() in IMAGE_EXTS)
    if not images:
        print('错误: 原图压缩包里没有图片')
        sys.exit(1)
    if args.limit > 0:
        images = images[:args.limit]

    missing = [name for name in images if name not in indexes]
    if missing:
        print(f'错误: {len(missing)} 张图片找不到索引，前 10 个:')
        for name in missing[:10]:
            print(f'  {name}')
        sys.exit(1)
    unused = [name for name in indexes if name not in entries]
    if unused:
        print(f'警告: {len(unused)} 条索引在原图包里找不到对应图片，已忽略', flush=True)

    pipeline, font_map = ja.build_ja_pipeline()
    font_path = font_map.get('medium_dialogue')
    if not font_path or not Path(font_path).is_file():
        print(f'错误: 字体不存在: {font_path}')
        sys.exit(1)

    stats = {
        'bubbles': 0, 'chars': 0, 'fallback_frames': 0, 'forced_frames': 0,
        'mask_fallback': 0, 'size_mismatch': 0, 'native_repair_failed': 0,
        'large_title_fix': 0, 'preserved_regions': 0, 'split_columns': 0,
        'duplicate_bubbles': 0, 'punctuation_collapsed': 0, 'unified_bubbles': 0,
        'punctuation_moved': 0, 'aligned_bubbles': 0,
    }
    ok, failed = 0, []
    t0 = time.time()
    output.parent.mkdir(parents=True, exist_ok=True)
    tmp_output = output.with_name(output.name + '.tmp')
    if tmp_output.exists():
        tmp_output.unlink()

    print(f'输入: {image_zip.name} + {index_zip.name}')
    print(f'输出: {output.name}')
    print(f'找到 {len(images)} 张图片，开始按索引写回...')

    try:
        with zipfile.ZipFile(image_zip, 'r') as zin, \
                zipfile.ZipFile(tmp_output, 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as zout:
            image_set = set(images)
            processed = 0
            for name, info in sorted(entries.items()):
                data = zin.read(info)
                if name in image_set:
                    processed += 1
                    try:
                        src_img = _open_image(data)
                        result = process_page(pipeline, font_path, src_img, indexes[name], stats, data, name)
                        data = _encode_image(result, name)
                        ok += 1
                    except Exception as ex:
                        failed.append(name)
                        print(f'  警告: {name} 写回失败，保留原图: {ex}', flush=True)
                    if processed == 1 or processed % 5 == 0 or processed == len(images):
                        print(f'  [{processed}/{len(images)}] {name} 累计{time.time() - t0:.0f}s', flush=True)
                zout.writestr(name, data)
        os.replace(tmp_output, output)
    finally:
        if tmp_output.exists():
            tmp_output.unlink(missing_ok=True)

    print(f'完成: {ok}/{len(images)} 张写回，气泡 {stats["bubbles"]} 个，文字 {stats["chars"]} 字，耗时 {time.time() - t0:.0f}s')
    if failed:
        print(f'保留原图 {len(failed)} 张: {", ".join(failed[:10])}')
    if stats['native_repair_failed']:
        print(f'提示: {stats["native_repair_failed"]} 张图原生擦字失败，已回退到字框 mask')
    if stats['large_title_fix']:
        print(f'提示: {stats["large_title_fix"]} 行横排大字做了笔画级二次擦除')
    if stats['preserved_regions']:
        print(f'提示: {stats["preserved_regions"]} 个区域按 JSON 要求保留原图')
    if stats['split_columns']:
        print(f'提示: {stats["split_columns"]} 个气泡按原日文列数或气泡尺寸自动分列')
    if stats['duplicate_bubbles']:
        print(f'提示: 跳过 {stats["duplicate_bubbles"]} 个重复气泡')
    if stats['punctuation_collapsed']:
        print(f'提示: 合并了 {stats["punctuation_collapsed"]} 个连续标点')
    if stats['unified_bubbles']:
        print(f'提示: {stats["unified_bubbles"]} 个多列气泡统一了列字号')
    if stats['punctuation_moved']:
        print(f'提示: {stats["punctuation_moved"]} 个边界标点挪到了上一列末尾')
    if stats['aligned_bubbles']:
        print(f'提示: {stats["aligned_bubbles"]} 个多列气泡对齐了首字')
    if stats['mask_fallback']:
        print(f'提示: {stats["mask_fallback"]} 张图的笔画 mask 为空，已改用字框矩形擦除')
    if stats['forced_frames']:
        print(f'提示: {stats["forced_frames"]} 行横排按索引字框强制写入')
    if stats['fallback_frames']:
        print(f'提示: {stats["fallback_frames"]} 行横排字块检测数量不符，已回退到索引字框')
    print(f'输出: {output} ({output.stat().st_size / 1024 / 1024:.1f} MB)')


if __name__ == '__main__':
    main()
