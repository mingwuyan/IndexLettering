#!/usr/bin/env python3
"""把修改后的中文写回已擦除的干净底图，不再跑检测 / OCR / 擦除模型。

用法:
    python3 t2s_write_zip.py <擦除.zip> <索引JSON.zip> [-o 输出.zip]

输出:
    <擦除文件名>_写回.zip（默认保存在擦除包同目录）

说明:
    - 先解包 <索引JSON.zip>，直接编辑每个 bubble/column 的 "text" 字段
      （也可以改 chars 里的 char），再重新压成 zip 传给本脚本。
    - 字数变了也没关系：字数与 chars 数量不一致时会按列/行 bbox 均分字框。
    - 只做 PIL 字形渲染和粘贴，速度很快；底图必须是 t2s_erase_zip.py
      生成的、已经擦掉原文的图片。
"""
import argparse
import json
import re
import shutil
import sys
import tempfile
import time
import zipfile
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont

import auto_t2s_zip as base

IMAGE_EXTS = base.IMAGE_EXTS
ROTATE_PUNCT = set('—-…（）【】［］｛｝《》「」『』〔〕～~')
HALF_CELL_UPPER_RIGHT = set('，。、')
HALF_CELL_BRACKETS = set('（）【】［］｛｝《》「」『』〔〕')
HALF_CELL_PUNCT = HALF_CELL_UPPER_RIGHT | HALF_CELL_BRACKETS
NARROW_PUNCT = set('!?,')
GAP_RATIO = 0.18
NUMBER_RE = re.compile(r'[0-9]+(?:\.[0-9]+)?%?')


def _normalize_char(ch, vertical=False):
    if ch in ('！', '？'):
        return {'！': '!', '？': '?'}[ch]
    if ch == '，' and not vertical:
        return ','
    return ch


def split_units(text, vertical=False):
    """4 位及以内数字/小数/百分数作为一个横排单元；竖排保留全角逗号。"""
    units = []
    index = 0
    while index < len(text):
        match = NUMBER_RE.match(text, index)
        if match is None:
            if text.startswith('!!', index):
                units.append(('!!', index, 2))
                index += 2
            else:
                units.append((_normalize_char(text[index], vertical), index, 1))
                index += 1
            continue
        raw = match.group(0)
        digits = sum(ch.isdigit() for ch in raw)
        if digits <= 4:
            units.append((raw, index, len(raw)))
        else:
            for offset, ch in enumerate(raw):
                units.append((ch, index + offset, 1))
        index += len(raw)
    return units


def build_font_map():
    cn = base.AI_DIR / 'font_file' / 'CN'
    return {
        'dialogue': str(cn / 'special/LXGWWenKai-Regular.ttf'),
        'bold_dialogue': str(cn / 'SourceHanSansSC-Heavy-2.otf'),
        'medium_dialogue': str(cn / 'SourceHanSansSC-Medium-2.otf'),
        'kai': str(cn / 'special/LXGWWenKai-Regular.ttf'),
        'narration': str(cn / 'SourceHanSerifCN-Regular-1.otf'),
        'handwriting': str(cn / 'setofont.ttf'),
        'sfx': str(cn / 'special/SmileySans-Oblique.ttf'),
        'whisper': str(cn / 'special/KleeOne-Regular.ttf'),
        'thought': str(cn / 'SourceHanSansSC-Medium-2.otf'),
        'title': str(cn / 'SourceHanSansSC-Heavy-2.otf'),
    }


def _is_space_unit(text):
    return bool(text) and all(ch in ' \u3000\t' for ch in text)


def _is_han(ch):
    return '\u4e00' <= ch <= '\u9fff'


def _synthetic_boxes(count, bbox, vertical):
    if not bbox or count <= 0:
        return []
    x1, y1, x2, y2 = [float(v) for v in bbox]
    span = (y2 - y1) if vertical else (x2 - x1)
    cross = (x2 - x1) if vertical else (y2 - y1)
    cell = max(1.0, span / count)
    inset = min(2.0, cross * 0.08)
    boxes = []
    for i in range(count):
        if vertical:
            cy = y1 + cell * (i + 0.5)
            boxes.append((x1 + inset, cy - cell * 0.45, x2 - inset, cy + cell * 0.45))
        else:
            cx = x1 + cell * (i + 0.5)
            boxes.append((cx - cell * 0.45, y1 + inset, cx + cell * 0.45, y2 - inset))
    return boxes


def _column_boxes(column, text, vertical):
    chars = column.get('chars') or []
    boxes = [c.get('bbox') for c in chars
             if c.get('bbox') and len(c['bbox']) >= 4]
    bbox = column.get('bbox')
    # 宽横排（大标题）的字级 bbox 往往整体右偏，按整行重新均分更贴合原图。
    wide_horizontal = (not vertical and bbox and len(bbox) >= 4
                       and float(bbox[2]) - float(bbox[0]) > 260)
    if wide_horizontal or len(boxes) != len(text):
        boxes = _synthetic_boxes(len(text), bbox, vertical)
    return boxes


def _render_glyph(ch, font, rotate=False):
    width = max(font.size * 2, int(font.getlength(ch)) + font.size)
    tmp = Image.new('L', (width, font.size * 2), 255)
    ImageDraw.Draw(tmp).text((font.size // 2, 0), ch, font=font, fill=0)
    bbox = tmp.point(lambda v: 255 if v < 128 else 0).getbbox()
    glyph = tmp.crop(bbox) if bbox else tmp
    if rotate:
        # PIL 的负角度是顺时针/向右旋转；Android Canvas 对应的是 +90。
        glyph = glyph.rotate(-90, expand=True, resample=Image.Resampling.BICUBIC)
        bbox = glyph.point(lambda v: 255 if v < 128 else 0).getbbox()
        if bbox:
            glyph = glyph.crop(bbox)
    return glyph


def _glyph_ink(ch, font_path, size):
    font = ImageFont.truetype(font_path, size)
    return _render_glyph(ch, font).height


def _alpha_layer(glyph):
    alpha = glyph.point(lambda v: 255 - v if v < 160 else 0)
    layer = Image.new('RGBA', glyph.size, (0, 0, 0, 0))
    layer.putalpha(alpha)
    return layer


def _render_layer(text, font, rotate=False, stroke_color=0, stroke_width=0):
    pad = max(2, stroke_width) + 4
    width = max(font.size * 2, int(font.getlength(text)) + font.size) + pad * 2
    height = font.size * 2 + pad * 2
    tmp = Image.new('RGBA', (width, height), (0, 0, 0, 0))
    draw = ImageDraw.Draw(tmp)
    stroke_fill = None
    if stroke_color == 1:
        stroke_fill = (0, 0, 0, 255)
    elif stroke_color == 2:
        stroke_fill = (255, 255, 255, 255)
    fill = (255, 255, 255, 255) if stroke_color == 1 else (0, 0, 0, 255)
    draw.text(
        (font.size // 2 + pad, pad), text, font=font, fill=fill,
        stroke_width=stroke_width if stroke_fill else 0,
        stroke_fill=stroke_fill
    )
    if rotate:
        tmp = tmp.rotate(-90, expand=True, resample=Image.Resampling.BICUBIC)
    bbox = tmp.getbbox()
    return tmp.crop(bbox) if bbox else tmp


def write_column(canvas, column, font_map, align_mode=0, stroke_color=0, stroke_width=0):
    text = column.get('text') or ''
    bbox = column.get('bbox')
    if not text or not bbox or len(bbox) < 4:
        return 0
    vertical = str(column.get('direction', '')).startswith('vertical')
    x1, y1, x2, y2 = [float(v) for v in bbox]
    char_spacing = int(column.get('_charSpacing', 0) or 0)
    line_spacing = int(column.get('_lineSpacing', 0) or 0)
    column_index = max(0, int(column.get('column_id', 1) or 1) - 1)
    if vertical:
        line_shift = -column_index * line_spacing
        x1 += line_shift
        x2 += line_shift
    else:
        line_shift = column_index * line_spacing
        y1 += line_shift
        y2 += line_shift
    font_index = int(column.get('_fontIndex', 0) or 0)
    font_path = font_map['kai' if font_index == 1 else 'medium_dialogue']
    stroke_color = int(column.get('_strokeColor', stroke_color) or 0)
    stroke_width = int(column.get('_strokeWidth', stroke_width) or 0)
    boxes = _column_boxes(column, text, vertical)
    units = split_units(text, vertical)
    n = len(units)

    if vertical:
        span, cross = y2 - y1, x2 - x1
        weights = [0.5 if unit_text in HALF_CELL_PUNCT else 1.0
                   for unit_text, _, _ in units]
        effective_n = max(1.0, sum(weights))
        cell = span / effective_n
        size = max(10, min(int(cell), int(cross / 0.9)))
        target_ink = cell * 0.9
        ideal = []
        for unit_text, _, _ in units:
            trial = size
            for _ in range(4):
                ink = _glyph_ink(unit_text, font_path, trial)
                if ink <= 0:
                    break
                ratio = target_ink / ink
                if abs(ratio - 1.0) < 0.05:
                    break
                trial = max(10, min(int(cross), int(trial * ratio)))
            ideal.append(trial)
        han = [t for (unit_text, _, _), t in zip(units, ideal)
               if len(unit_text) == 1 and _is_han(unit_text)]
        base_font = int(np.median(han)) if han else int(np.median(ideal))
        denom = effective_n * (1 + GAP_RATIO) - GAP_RATIO
        col_font = max(10, min(base_font, int(span / denom)))
        font = ImageFont.truetype(font_path, col_font)
        gap = max(-col_font * 0.6, col_font * GAP_RATIO + char_spacing)
        step = col_font + gap
        space_step = max(4, int(step * 0.35))
        advances = [
            space_step if _is_space_unit(unit_text)
            else step * 0.5 if unit_text in HALF_CELL_PUNCT
            else step
            for unit_text, _, _ in units
        ]
        total_h = sum(advances)
        cursor = y1 + 2 if align_mode == 1 else y1 + (span - total_h) / 2
        available_width = max(4, int(cross - 6))
        center_x = int((x1 + x2) // 2)
        for (unit_text, _, _), advance in zip(units, advances):
            if _is_space_unit(unit_text):
                cursor += advance
                continue
            rotate = len(unit_text) == 1 and unit_text in ROTATE_PUNCT
            glyph = _render_layer(unit_text, font, rotate, stroke_color, stroke_width)
            if glyph.width > available_width:
                glyph = glyph.resize((available_width, glyph.height), Image.Resampling.LANCZOS)
            if unit_text in HALF_CELL_UPPER_RIGHT:
                margin = max(1, int(col_font * 0.08))
                gx = center_x + available_width // 2 - margin - glyph.width
                gy = int(cursor + margin)
            else:
                gx = center_x - glyph.width // 2
                gy = int(cursor + (col_font - glyph.height) / 2)
            canvas.paste(glyph, (gx, gy), glyph)
            cursor += advance
    else:
        default_cell = (x2 - x1) / n
        for i, (unit_text, start, length) in enumerate(units):
            if start + length <= len(boxes):
                bx1, by1 = boxes[start][0], boxes[start][1]
                box_end = start if unit_text == '!!' else start + length - 1
                bx2 = boxes[box_end][2]
                by2 = boxes[box_end][3]
            else:
                bx1 = x1 + i * default_cell
                bx2 = x1 + (i + 1) * default_cell
                by1, by2 = y1, y2
            bx1 += i * char_spacing
            bx2 += i * char_spacing
            by1 += line_shift
            by2 += line_shift
            bw = max(4, int(round(bx2 - bx1 + 1)))
            bh = max(4, int(round(by2 - by1 + 1)))
            font = ImageFont.truetype(font_path, max(10, int(bh * 1.1)))
            glyph = _render_layer(unit_text, font, False, stroke_color, stroke_width)
            if len(unit_text) == 1 and _is_han(unit_text):
                glyph = glyph.resize((bw, bh), Image.Resampling.LANCZOS)
            else:
                pw = min(bw, max(2, glyph.width))
                ph = max(2, int(glyph.height * pw / max(1, glyph.width)))
                glyph = glyph.resize((pw, ph), Image.Resampling.LANCZOS)
            paste_y = by1 if align_mode == 1 else by1 + (bh - glyph.height) / 2
            canvas.paste(glyph, (int(round(bx1)), int(round(paste_y))), glyph)
    return n


def scale_doc_to_image(doc, width, height):
    """按索引记录的原始尺寸与当前图片尺寸等比缩放所有几何和字号。"""
    if not isinstance(doc, dict) or width <= 0 or height <= 0:
        return False
    try:
        source_width = int(doc.get('image_width', 0) or 0)
        source_height = int(doc.get('image_height', 0) or 0)
    except (TypeError, ValueError):
        return False
    if source_width <= 0 or source_height <= 0:
        doc['image_width'] = width
        doc['image_height'] = height
        return False
    sx, sy = width / source_width, height / source_height
    if abs(sx - 1.0) < 1e-6 and abs(sy - 1.0) < 1e-6:
        return False
    font_scale = min(sx, sy)

    def scale_box(box):
        if not box or len(box) < 4:
            return box
        try:
            x1, y1, x2, y2 = [float(v) for v in box[:4]]
        except (TypeError, ValueError):
            return box
        return [x1 * sx, y1 * sy, x2 * sx, y2 * sy]

    def scale_int(value, factor):
        try:
            return int(round(float(value or 0) * factor))
        except (TypeError, ValueError):
            return 0

    for bubble in doc.get('bubbles', []):
        if not isinstance(bubble, dict):
            continue
        bubble['bbox'] = scale_box(bubble.get('bbox'))
        bubble['_strokeWidth'] = scale_int(bubble.get('_strokeWidth'), font_scale)
        for column in bubble.get('columns', []):
            if not isinstance(column, dict):
                continue
            column['bbox'] = scale_box(column.get('bbox'))
            column['_fontSize'] = scale_int(column.get('_fontSize'), font_scale)
            column['_charSpacing'] = scale_int(column.get('_charSpacing'), font_scale)
            column['_lineSpacing'] = scale_int(column.get('_lineSpacing'), font_scale)
            column['_offsetX'] = scale_int(column.get('_offsetX'), sx)
            column['_offsetY'] = scale_int(column.get('_offsetY'), sy)
            column['_strokeWidth'] = scale_int(column.get('_strokeWidth'), font_scale)
            for char in column.get('chars', []):
                if isinstance(char, dict):
                    char['bbox'] = scale_box(char.get('bbox'))
    for rect in doc.get('_eraseRects', []):
        if isinstance(rect, dict):
            rect['bbox'] = scale_box(rect.get('bbox'))
    doc['image_width'] = width
    doc['image_height'] = height
    return True


def apply_erase_rects(canvas, doc):
    """用索引里保存的清残区域覆盖底色，再在其上写新文字。"""
    rects = doc.get('_eraseRects') or []
    if not rects:
        return 0
    draw = ImageDraw.Draw(canvas)
    applied = 0
    for rect in rects:
        bbox = rect.get('bbox') if isinstance(rect, dict) else None
        if not bbox or len(bbox) < 4:
            continue
        try:
            x1, y1, x2, y2 = [float(v) for v in bbox[:4]]
        except (TypeError, ValueError):
            continue
        color = rect.get('color', '#FFFFFF') if isinstance(rect, dict) else '#FFFFFF'
        if isinstance(color, int):
            rgb = (color >> 16 & 255, color >> 8 & 255, color & 255)
        else:
            text = str(color).lstrip('#')
            try:
                rgb = tuple(int(text[i:i + 2], 16) for i in (0, 2, 4))
            except (ValueError, IndexError):
                rgb = (255, 255, 255)
        draw.rectangle((x1, y1, x2, y2), fill=rgb)
        applied += 1
    return applied


def _bubble_center(bubble, fallback_columns):
    bbox = bubble.get('bbox')
    if bbox and len(bbox) >= 4:
        x1, y1, x2, y2 = [float(v) for v in bbox[:4]]
        if x2 > x1 and y2 > y1:
            return ((x1 + x2) / 2, (y1 + y2) / 2)
    boxes = []
    for column in fallback_columns:
        b = column.get('bbox')
        if b and len(b) >= 4:
            boxes.append([float(v) for v in b[:4]])
    if boxes:
        x1 = min(b[0] for b in boxes)
        y1 = min(b[1] for b in boxes)
        x2 = max(b[2] for b in boxes)
        y2 = max(b[3] for b in boxes)
        return ((x1 + x2) / 2, (y1 + y2) / 2)
    return (0.0, 0.0)


def write_doc(canvas, doc, font_map):
    written = 0
    for bubble in doc.get('bubbles', []):
        align_mode = int(bubble.get('_alignMode', 1) or 0)
        bubble_stroke_color = int(bubble.get('_strokeColor', 0) or 0)
        bubble_stroke_width = int(bubble.get('_strokeWidth', 0) or 0)
        rotation = float(bubble.get('_rotation', 0) or 0)
        columns = bubble.get('columns', [])
        if abs(rotation) < 0.01:
            target = canvas
        else:
            target = Image.new('RGBA', canvas.size, (0, 0, 0, 0))
        for column in columns:
            written += write_column(
                target, column, font_map, align_mode,
                bubble_stroke_color, bubble_stroke_width
            )
        if target is not canvas:
            cx, cy = _bubble_center(bubble, columns)
            rotated = target.rotate(-rotation, resample=Image.Resampling.BICUBIC,
                                    center=(cx, cy), expand=False)
            canvas.alpha_composite(rotated)
    return written


def load_index_docs(index_zip):
    by_rel, by_image = {}, {}
    with zipfile.ZipFile(index_zip, 'r') as zf:
        for name in zf.namelist():
            if not name.lower().endswith('.json') or name.startswith('__MACOSX'):
                continue
            try:
                doc = json.loads(zf.read(name))
            except (UnicodeDecodeError, json.JSONDecodeError):
                continue
            rel = name[:-5].replace('\\', '/')
            by_rel[rel] = doc
            image = str(doc.get('image') or rel).replace('\\', '/')
            by_image[image] = doc
    return by_rel, by_image


def save_image(image, path):
    path = Path(path)
    if path.suffix.lower() in {'.jpg', '.jpeg'}:
        image.convert('RGB').save(path, quality=95)
    else:
        image.save(path)


def process_zip(zip_path, index_zip, out_zip):
    zip_path = Path(zip_path).resolve()
    index_zip = Path(index_zip).resolve()
    out_zip = Path(out_zip).resolve()
    if not zip_path.is_file() or not index_zip.is_file():
        print(f'错误: 文件不存在: {zip_path} / {index_zip}')
        sys.exit(1)

    print(f'输入: {zip_path.name} + {index_zip.name}')
    print(f'输出: {out_zip.name}')
    font_map = build_font_map()
    missing = [p for p in font_map.values() if not Path(p).is_file()]
    if missing:
        print(f'错误: 字体文件缺失: {missing[0]}')
        sys.exit(1)

    tmp = Path(tempfile.mkdtemp(prefix='t2s_write_'))
    img_root = tmp / 'images'
    try:
        with zipfile.ZipFile(zip_path, 'r') as zf:
            zf.extractall(img_root)
        by_rel, by_image = load_index_docs(index_zip)
        images = sorted(p for p in img_root.rglob('*')
                        if p.is_file() and p.suffix.lower() in IMAGE_EXTS)
        if not images:
            print('压缩包里没有图片!')
            return

        print(f'找到 {len(images)} 张图片，开始写回...')
        t0 = time.time()
        total_chars = 0
        scaled = 0
        for i, image_path in enumerate(images, 1):
            rel = image_path.relative_to(img_root).as_posix()
            doc = by_rel.get(rel) or by_image.get(rel) or by_image.get(Path(rel).name)
            if doc is None:
                print(f'  警告: {rel} 没有对应索引，保持底图', flush=True)
                continue
            try:
                img_cv = cv2.imdecode(np.fromfile(str(image_path), dtype=np.uint8),
                                      cv2.IMREAD_COLOR)
                if img_cv is None:
                    raise ValueError('无法读取图片')
                canvas = Image.fromarray(cv2.cvtColor(img_cv, cv2.COLOR_BGR2RGB)).convert('RGBA')
                if scale_doc_to_image(doc, img_cv.shape[1], img_cv.shape[0]):
                    scaled += 1
                apply_erase_rects(canvas, doc)
                total_chars += write_doc(canvas, doc, font_map)
                save_image(canvas, image_path)
            except Exception as exc:
                print(f'  警告: {rel} 写回失败: {exc}', flush=True)
            if i % 10 == 0 or i == 1 or i == len(images):
                print(f'  [{i}/{len(images)}] {rel} 累计{time.time()-t0:.0f}s', flush=True)

        print(f'写回完成: 共写入 {total_chars} 个字，缩放适配 {scaled} 张，耗时 {time.time()-t0:.0f}s')
        print('重新打包...')
        out_zip.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(out_zip, 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
            for path in img_root.rglob('*'):
                if path.is_file():
                    zf.write(path, path.relative_to(img_root))
        print(f'完成: {out_zip} ({out_zip.stat().st_size/1024/1024:.1f} MB)')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
        print('临时目录已清理')


def main():
    parser = argparse.ArgumentParser(description='把修改后的中文写回擦除包（只写不擦）')
    parser.add_argument('clean_zip', help='t2s_erase_zip.py 生成的擦除包')
    parser.add_argument('index_json', help='已编辑文字的索引 JSON zip')
    parser.add_argument('-o', '--output', help='输出 zip 路径，默认 <擦除包名>_写回.zip')
    args = parser.parse_args()

    src = Path(args.clean_zip).resolve()
    out = Path(args.output).resolve() if args.output else src.with_name(f'{src.stem}_写回.zip')
    process_zip(src, args.index_json, out)


if __name__ == '__main__':
    main()
