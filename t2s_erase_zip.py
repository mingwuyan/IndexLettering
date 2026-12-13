#!/usr/bin/env python3
"""按文字索引 JSON 的位置擦除原文字，只生成干净底图，不写入任何新文字。

用法:
    python3 t2s_erase_zip.py <原图.zip> <索引JSON.zip> [-o 输出.zip]

输出:
    <原图文件名>_擦除.zip（默认保存在原图同目录）

说明:
    - 只依赖 LaMa 擦字模型，不跑检测器 / OCR，也不做繁转简。
    - 蒙版由索引 JSON 的每列/行 bbox 生成，按列整体擦除；字级 bbox 常有
      偏移，整列更稳，也能同时处理黑字和彩色标题字。
    - 输出的图片文件名、目录结构与输入 zip 完全一致，可直接交给
      t2s_write_zip.py 写回修改后的中文。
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


def _synthetic_boxes(count, bbox, vertical):
    """字数与字框数量不一致时，按列/行跨度均匀补出字框。"""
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


def _column_boxes(column):
    """返回一个列/行里所有要擦的字框，不足时用均分框补齐。"""
    text = column.get('text') or ''
    count = len(text) or int(column.get('char_count') or 0)
    vertical = str(column.get('direction', '')).startswith('vertical')
    boxes = [c.get('bbox') for c in (column.get('chars') or [])
             if c.get('bbox') and len(c['bbox']) >= 4]
    if len(boxes) < count:
        boxes = boxes + _synthetic_boxes(count - len(boxes), column.get('bbox'), vertical)
    return boxes[:count], vertical


def build_mask(img_cv, doc):
    """根据索引 JSON 的字框生成蒙版：逐字框整体擦除。"""
    height, width = img_cv.shape[:2]
    mask = np.zeros((height, width), dtype=np.uint8)

    for bubble in doc.get('bubbles', []):
        for column in bubble.get('columns', []):
            # 用整列/整行 bbox 做蒙版：字级 bbox 常有偏移，整列更稳。
            boxes = [column.get('bbox')] if column.get('bbox') else []
            for box in boxes:
                x1, y1, x2, y2 = [int(round(float(v))) for v in box[:4]]
                pad = 3
                x1, y1 = max(0, x1 - pad), max(0, y1 - pad)
                x2, y2 = min(width, x2 + pad), min(height, y2 + pad)
                if x2 <= x1 or y2 <= y1:
                    continue
                mask[y1:y2, x1:x2] = 255
    return mask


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

    lama_path = base.AI_DIR / 'models/manga-lama/lama-manga-dynamic.onnx'
    if not lama_path.is_file():
        print(f'错误: 擦除模型不存在: {lama_path}')
        sys.exit(1)
    inpainter = None

    tmp = Path(tempfile.mkdtemp(prefix='t2s_erase_'))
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

        print(f'找到 {len(images)} 张图片，开始擦除...')
        t0 = time.time()
        erased = 0
        for i, image_path in enumerate(images, 1):
            rel = image_path.relative_to(img_root).as_posix()
            doc = by_rel.get(rel) or by_image.get(rel) or by_image.get(Path(rel).name)
            if doc is None:
                print(f'  警告: {rel} 没有对应索引，保持原图', flush=True)
                continue
            try:
                img_cv = cv2.imdecode(np.fromfile(str(image_path), dtype=np.uint8),
                                      cv2.IMREAD_COLOR)
                if img_cv is None:
                    raise ValueError('无法读取图片')
                mask = build_mask(img_cv, doc)
                if mask.any():
                    if inpainter is None:
                        from manga_lama import MangaLama
                        inpainter = MangaLama(str(lama_path), device='cpu')
                    canvas = Image.fromarray(cv2.cvtColor(img_cv, cv2.COLOR_BGR2RGB))
                    canvas = inpainter(canvas, Image.fromarray(mask))
                    save_image(canvas, image_path)
                erased += 1
            except Exception as exc:
                print(f'  警告: {rel} 擦除失败: {exc}', flush=True)
            if i % 5 == 0 or i == 1 or i == len(images):
                print(f'  [{i}/{len(images)}] {rel} 累计{time.time()-t0:.0f}s', flush=True)

        print(f'擦除完成: {erased}/{len(images)} 张，耗时 {time.time()-t0:.0f}s')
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
    parser = argparse.ArgumentParser(description='按索引擦除原文字（只擦不写）')
    parser.add_argument('zip_file', help='原图 zip 压缩包')
    parser.add_argument('index_json', help='t2s_extract_index_zip.py 生成的索引 JSON zip')
    parser.add_argument('-o', '--output', help='输出 zip 路径，默认 <原名>_擦除.zip')
    args = parser.parse_args()

    src = Path(args.zip_file).resolve()
    out = Path(args.output).resolve() if args.output else src.with_name(f'{src.stem}_擦除.zip')
    process_zip(src, args.index_json, out)


if __name__ == '__main__':
    main()
