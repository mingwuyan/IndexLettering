#!/usr/bin/env python3
"""
第一步：从压缩包图片中提取文字索引，生成 JSON 包和 TXT 包。

用法:
    python3 t2s_extract_index_zip.py <图片压缩包.zip>

输出:
    <原名>_索引JSON.zip  每张图片一个 .json，保存简体中文字、气泡关系、列关系和每字坐标
    <原名>_索引TXT.zip   每张图片一个 .txt，另含「00_全部图片汇总.txt」

说明:
    - 原一键脚本 auto_t2s_zip.py 保持不变。
    - JSON / TXT 均不保存识别出的繁体原文，只保存 OpenCC 转换后的简体字。
    - 位置沿用繁体字的 OCR 位置，供第二步脚本擦字后原位写回。
    - 竖排按漫画阅读顺序保存：列从右到左、每列从上到下。
    - 横排按常规顺序保存：行从上到下、每行从左到右。
    - 气泡顺序按从上到下、同一行从右到左排列。

依赖与模型复用 auto_t2s_zip.py 的配置。
"""

import argparse
import json
import shutil
import sys
import tempfile
import time
import zipfile
from pathlib import Path

import cv2
import numpy as np
from PIL import Image

import auto_t2s_zip as base

IMAGE_EXTS = base.IMAGE_EXTS
PUNCT_TO_DROP = '·・.．'
REPEATED_PUNCT = '…～~·。、'
ROTATE_PUNCT = set('—-…（）【】［］｛｝《》「」『』〔〕～~')


def _f(value):
    return round(float(value), 1)


def _bbox(values):
    return [_f(v) for v in values]


def _center_x(bbox):
    return (float(bbox[0]) + float(bbox[2])) / 2.0


def _center_y(bbox):
    return (float(bbox[1]) + float(bbox[3])) / 2.0


def _poly_bbox(poly):
    pts = np.asarray(poly, dtype=np.float32).reshape(4, 2)
    x1, y1 = pts.min(axis=0)
    x2, y2 = pts.max(axis=0)
    return [float(x1), float(y1), float(x2), float(y2)]


def _clean_text_and_boxes(simplified, char_boxes):
    """沿用一键脚本的标点清洗规则，同时同步裁掉对应字框。"""
    if len(simplified) > 2 and simplified[-1] in PUNCT_TO_DROP:
        simplified = simplified[:-1]
        char_boxes = char_boxes[:-1]

    merged = [simplified[0]] if simplified else []
    mboxes = [char_boxes[0]] if char_boxes else []
    for ci in range(1, len(simplified)):
        ch = simplified[ci]
        if ch in REPEATED_PUNCT and ch == merged[-1]:
            continue
        merged.append(ch)
        if ci < len(char_boxes):
            mboxes.append(char_boxes[ci])
    return ''.join(merged), mboxes


def _synthetic_char_boxes(text, bbox, vertical):
    """OCR 字框数量不足时，按原列/行跨度均匀补出每字位置。"""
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
    return boxes


def _make_column(text, char_boxes, bbox, vertical, column_id=None):
    """生成一列/一行：只含简体字和每个字的原位置，不含繁体原文。"""
    bbox = _bbox(bbox)
    boxes = [b for b in char_boxes if b and len(b) >= 4]
    if len(boxes) < len(text):
        fallback = _synthetic_char_boxes(text, bbox, vertical)
        boxes = boxes + fallback[len(boxes):]
    boxes = boxes[:len(text)]

    if vertical:
        boxes = sorted(boxes, key=lambda b: (float(b[1]), float(b[0])))
    else:
        boxes = sorted(boxes, key=lambda b: (float(b[0]), float(b[1])))

    chars = []
    for i, (ch, box) in enumerate(zip(text, boxes), start=1):
        chars.append({
            'index': i,
            'char': ch,
            'bbox': _bbox(box[:4]),
        })

    column = {
        'column_id': column_id,
        'direction': 'vertical_top_to_bottom' if vertical else 'horizontal_left_to_right',
        'bbox': bbox,
        'char_count': len(chars),
        'text': ''.join(ch for ch in text),
        'chars': chars,
    }
    if vertical:
        column['special_punctuation_rotate_90'] = [
            c['index'] for c in chars if c['char'] in ROTATE_PUNCT
        ]
    return column


def _is_fragmented(block, box):
    widths = []
    for poly in block.lines:
        pts = np.asarray(poly, dtype=np.float32).reshape(4, 2)
        widths.append(pts[:, 0].max() - pts[:, 0].min())
    very_narrow = sum(1 for w in widths if w < 12)
    wide_cols = sum(1 for w in widths if w > 40)
    return (len(block.lines) >= 3 and very_narrow >= 2
            and wide_cols >= 1 and (box[2] - box[0]) > 50
            and (box[3] - box[1]) > (box[2] - box[0]) * 1.15)


def _sort_columns(columns, bubble_direction):
    vertical = [c for c in columns if c['direction'].startswith('vertical')]
    horizontal = [c for c in columns if c['direction'].startswith('horizontal')]

    vertical.sort(key=lambda c: (-_center_x(c['bbox']), c['bbox'][1], c['bbox'][0]))
    horizontal.sort(key=lambda c: (c['bbox'][1], c['bbox'][0]))

    if bubble_direction == 1:
        ordered = vertical + horizontal
    else:
        ordered = horizontal + vertical

    for i, column in enumerate(ordered, start=1):
        column['column_id'] = i
    return ordered


def _sort_bubbles(bubbles, img_height):
    """气泡从上到下；同一行从右到左。"""
    ordered = sorted(
        bubbles,
        key=lambda b: (_center_y(b['bbox']), -_center_x(b['bbox']), b['bbox'][1])
    )
    tolerance = max(40.0, img_height * 0.08)

    rows = []
    for bubble in ordered:
        cy = _center_y(bubble['bbox'])
        if rows and abs(cy - rows[-1]['center_y']) <= tolerance:
            rows[-1]['items'].append(bubble)
            ys = [_center_y(b['bbox']) for b in rows[-1]['items']]
            rows[-1]['center_y'] = sum(ys) / len(ys)
        else:
            rows.append({'center_y': cy, 'items': [bubble]})

    result = []
    for row in rows:
        result.extend(sorted(row['items'], key=lambda b: -_center_x(b['bbox'])))
    for i, bubble in enumerate(result, start=1):
        bubble['id'] = i
    return result


def extract_page_index(pipeline, input_path, image_rel):
    from opencc import OpenCC

    cc = OpenCC('t2s')
    prepared = pipeline.prepare_comic_page(str(input_path))
    img_cv = prepared['img_cv']
    height, width = img_cv.shape[:2]
    ocr_engine = pipeline.ocr_engine.recognizer

    bubbles = []
    for box, meta in zip(prepared['bubbles_data'], prepared['bubble_metadata']):
        bubble_box = _bbox(box[:4])
        bubble_direction = int(meta.get('direction', box[4] if len(box) > 4 else 1))
        bubble = {
            'id': 0,
            'bbox': bubble_box,
            'direction': 'vertical_right_to_left' if bubble_direction == 1 else 'horizontal_top_to_bottom',
            'style': str(meta.get('style', '') or ''),
            'font_size': int(meta.get('target_font_size') or 0),
            'column_count': 0,
            'char_count': 0,
            'text': '',
            'columns': [],
        }

        columns = []
        block = pipeline._ocr_blocks.get(tuple(box[:4]))
        if block is not None:
            if _is_fragmented(block, box):
                bx1, by1, bx2, by2 = map(int, box[:4])
                xmid = (bx1 + bx2) // 2
                for half_x1, half_x2 in [(xmid, bx2), (bx1, xmid)]:
                    crop = img_cv[by1:by2, half_x1:half_x2]
                    if crop.size == 0:
                        continue
                    pil = Image.fromarray(cv2.cvtColor(crop, cv2.COLOR_BGR2RGB))
                    best_text, best_conf = '', 0.0
                    for angle in (90, 270):
                        text, conf = ocr_engine.recognize(pil.rotate(angle, expand=True))
                        if conf > best_conf:
                            best_text, best_conf = text, conf
                    if not best_text or best_conf < 0.5:
                        continue
                    simplified = cc.convert(best_text.strip())
                    if not simplified:
                        continue
                    simplified, _ = _clean_text_and_boxes(simplified, [])
                    col_bbox = (float(half_x1), float(by1), float(half_x2), float(by2))
                    columns.append(_make_column(simplified, [], col_bbox, vertical=True))
            else:
                for poly in block.lines:
                    rect, lw, lh, inv = base._rectify_line(poly, img_cv)
                    if rect is None:
                        continue
                    pil = Image.fromarray(cv2.cvtColor(rect, cv2.COLOR_BGR2RGB))
                    text, _conf, boxes, angle = base._recognize_line_with_boxes(ocr_engine, pil)
                    if not text:
                        continue
                    simplified = cc.convert(text)
                    char_boxes = base._char_boxes_to_image(boxes, angle, lw, lh, inv)
                    simplified, char_boxes = _clean_text_and_boxes(simplified, char_boxes)
                    if not simplified:
                        continue
                    column_bbox = _poly_bbox(poly)
                    column_w = column_bbox[2] - column_bbox[0]
                    column_h = column_bbox[3] - column_bbox[1]
                    vertical = column_h > column_w * 1.15
                    columns.append(_make_column(
                        simplified,
                        [b[1:5] for b in char_boxes],
                        column_bbox,
                        vertical,
                    ))

        ordered = _sort_columns(columns, bubble_direction)
        bubble['columns'] = ordered
        bubble['column_count'] = len(ordered)
        bubble['char_count'] = sum(c['char_count'] for c in ordered)
        bubble['text'] = ''.join(c['text'] for c in ordered)
        bubbles.append(bubble)

    bubbles = _sort_bubbles(bubbles, height)
    return {
        'image': Path(image_rel).as_posix(),
        'image_width': int(width),
        'image_height': int(height),
        'bubble_count': len(bubbles),
        'reading_order': (
            '气泡从上到下、同一行从右到左；'
            '竖排列从右到左且每列从上到下；'
            '横排行从上到下且每行从左到右'
        ),
        'bubbles': bubbles,
    }


def _format_bbox(bbox):
    return '[' + ', '.join(str(v) for v in bbox) + ']'


def render_image_txt(doc):
    lines = [
        f"图片：{doc['image']}",
        f"尺寸：{doc['image_width']}x{doc['image_height']}",
        f"气泡数：{doc['bubble_count']}",
        '',
    ]
    for bubble in doc['bubbles']:
        direction = '竖排' if bubble['direction'].startswith('vertical') else '横排'
        lines.append(
            f"气泡{bubble['id']}：{bubble['text']}"
        )
        lines.append(
            f"  {direction}｜{bubble['column_count']}列｜{bubble['char_count']}字｜"
            f"位置{_format_bbox(bubble['bbox'])}"
        )
        for column in bubble['columns']:
            if column['direction'].startswith('vertical'):
                order = '右→左，字序上→下'
            else:
                order = '上→下，字序左→右'
            lines.append(
                f"  第{column['column_id']}列（{order}）：{column['text']}"
            )
        lines.append('')
    return '\n'.join(lines).rstrip() + '\n'


def render_summary_txt(stem, docs):
    lines = [
        f'{stem} 文字索引汇总',
        f'图片数：{len(docs)}',
        '阅读顺序：气泡从上到下、同一行从右到左；竖排列从右到左且每列从上到下；横排行从上到下且每行从左到右。',
        '说明：索引只保存简体字和对应位置，不保存繁体原文。',
        '',
    ]
    for doc in docs:
        lines.append('=' * 60)
        lines.append(f"图片：{doc['image']}（气泡数：{doc['bubble_count']}）")
        for bubble in doc['bubbles']:
            lines.append(f"气泡{bubble['id']}：{bubble['text']}")
        lines.append('')
    return '\n'.join(lines).rstrip() + '\n'


def _pack_dir(source_dir, output_zip):
    output_zip.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(output_zip, 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        for path in sorted(source_dir.rglob('*')):
            if path.is_file():
                zf.write(path, path.relative_to(source_dir).as_posix())


def extract_zip(zip_path):
    zip_path = Path(zip_path).resolve()
    if not zip_path.exists():
        print(f'错误: 文件不存在: {zip_path}')
        sys.exit(1)

    stem = zip_path.stem
    out_json = zip_path.parent / f'{stem}_索引JSON.zip'
    out_txt = zip_path.parent / f'{stem}_索引TXT.zip'
    print(f'输入: {zip_path.name}')
    print(f'JSON输出: {out_json.name}')
    print(f'TXT输出: {out_txt.name}')

    pipeline, _font_map = base.build_pipeline()
    work_dir = Path(tempfile.mkdtemp(prefix='t2s_index_'))
    json_dir = work_dir / 'json'
    txt_dir = work_dir / 'txt'
    json_dir.mkdir()
    txt_dir.mkdir()

    try:
        with zipfile.ZipFile(zip_path, 'r') as zf:
            zf.extractall(work_dir / 'images')
        image_root = work_dir / 'images'
        images = sorted(
            f for f in image_root.rglob('*')
            if f.is_file() and f.suffix.lower() in IMAGE_EXTS
        )
        if not images:
            print('压缩包里没有图片!')
            return

        print(f'找到 {len(images)} 张图片，开始提取文字索引...')
        t0 = time.time()
        docs = []
        for i, image_path in enumerate(images):
            rel = image_path.relative_to(image_root).as_posix()
            try:
                doc = extract_page_index(pipeline, image_path, rel)

                json_path = json_dir / f'{rel}.json'
                json_path.parent.mkdir(parents=True, exist_ok=True)
                json_path.write_text(
                    json.dumps(doc, ensure_ascii=False, indent=2) + '\n',
                    encoding='utf-8',
                )

                txt_path = txt_dir / f'{rel}.txt'
                txt_path.parent.mkdir(parents=True, exist_ok=True)
                txt_path.write_text(render_image_txt(doc), encoding='utf-8')

                docs.append(doc)
            except Exception as ex:
                print(f'  警告: {rel} 提取失败: {ex}', flush=True)

            if (i + 1) % 5 == 0 or i == 0 or i == len(images) - 1:
                print(f'  [{i+1}/{len(images)}] {rel} 累计{time.time()-t0:.0f}s', flush=True)

        summary_path = txt_dir / '00_全部图片汇总.txt'
        summary_path.write_text(render_summary_txt(stem, docs), encoding='utf-8')

        print('打包索引文件...')
        _pack_dir(json_dir, out_json)
        _pack_dir(txt_dir, out_txt)

        print(f'完成: {len(docs)}/{len(images)} 张，耗时 {time.time()-t0:.0f}s')
        print(f'  {out_json} ({out_json.stat().st_size/1024/1024:.1f} MB)')
        print(f'  {out_txt} ({out_txt.stat().st_size/1024/1024:.1f} MB)')
    finally:
        shutil.rmtree(work_dir, ignore_errors=True)
        print('临时目录已清理')


def main():
    parser = argparse.ArgumentParser(description='提取繁体竖排图片文字索引（只生成 JSON/TXT，不改图）')
    parser.add_argument('zip_file', help='要提取的图片 zip 压缩包路径')
    args = parser.parse_args()
    extract_zip(args.zip_file)


if __name__ == '__main__':
    main()
