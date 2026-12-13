#!/usr/bin/env python3
"""从压缩包图片中提取日文文字索引，生成 JSON 包和 TXT 包。

用法:
    python3 ja_extract_index_zip.py <图片压缩包.zip>

输出:
    <原名>_日文索引JSON.zip
    <原名>_日文索引TXT.zip

说明:
    - 使用 ComiTrans 检测器 + CharSpot Small 日语 OCR。
    - 不做 OpenCC、不做翻译，JSON/TXT 保存原始日文识别结果。
    - 字级 bbox 目前按气泡列/行跨度均匀生成，供人工校验和后续写回使用。
"""

import argparse
import json
import shutil
import sys
import tempfile
import time
import zipfile
from pathlib import Path

import auto_t2s_zip as base
import t2s_extract_index_zip as idx

IMAGE_EXTS = base.IMAGE_EXTS


def build_ja_pipeline():
    from comic_translator_pipeline import ComicTranslatorPipeline

    ai_dir = base.AI_DIR
    cn_dir = ai_dir / 'font_file' / 'CN'
    font_map = {
        'dialogue': str(cn_dir / 'special/LXGWWenKai-Regular.ttf'),
        'bold_dialogue': str(cn_dir / 'SourceHanSansSC-Heavy-2.otf'),
        'medium_dialogue': str(cn_dir / 'SourceHanSansSC-Medium-2.otf'),
        'narration': str(cn_dir / 'SourceHanSerifCN-Regular-1.otf'),
        'handwriting': str(cn_dir / 'setofont.ttf'),
        'sfx': str(cn_dir / 'special/SmileySans-Oblique.ttf'),
        'whisper': str(cn_dir / 'special/KleeOne-Regular.ttf'),
        'thought': str(cn_dir / 'SourceHanSansSC-Medium-2.otf'),
        'title': str(cn_dir / 'SourceHanSansSC-Heavy-2.otf'),
    }
    charspot = ai_dir / 'models' / 'charspot-small'
    if not charspot.is_dir():
        raise FileNotFoundError(f'日文 OCR 模型不存在: {charspot}')

    print('初始化日文 OCR 流水线 (CPU, CharSpot Small)...')
    pipeline = ComicTranslatorPipeline(
        det_model_path=str(ai_dir / 'models/split-detector/detector-v4-s_int8.onnx'),
        lama_path=str(ai_dir / 'models/manga-lama/lama-manga-dynamic.onnx'),
        font_map=font_map, font_size=16,
        use_gpu=False,
        ocr_backend='charspot',
        ocr_config={
            'source_language': 'ja',
            'ocr_backend': 'charspot',
            'charspot_ocr_model': str(charspot),
        },
        api_base_url='https://placeholder.invalid/v1',
        api_key='placeholder',
        translation_model='offline',
        target_language='zh-Hans',
        watermark_enabled=False,
    )
    return pipeline, font_map


def extract_page_index(pipeline, input_path, image_rel):
    prepared = pipeline.prepare_comic_page(str(input_path))
    img_cv = prepared['img_cv']
    height, width = img_cv.shape[:2]
    bubbles = []

    for box, meta in zip(prepared['bubbles_data'], prepared['bubble_metadata']):
        text = (meta.get('raw') or '').strip()
        if not text:
            continue

        bubble_box = idx._bbox(box[:4])
        direction = int(meta.get('direction', box[4] if len(box) > 4 else 1))
        vertical = direction == 1
        parts = [part.strip() for part in text.splitlines() if part.strip()] or [text]

        columns = []
        if len(parts) == 1:
            columns.append(idx._make_column(parts[0], [], bubble_box, vertical))
        else:
            x1, y1, x2, y2 = bubble_box
            if vertical:
                slot = (x2 - x1) / len(parts)
                for i, part in enumerate(parts):
                    col_box = [x2 - (i + 1) * slot, y1, x2 - i * slot, y2]
                    columns.append(idx._make_column(part, [], col_box, True))
            else:
                slot = (y2 - y1) / len(parts)
                for i, part in enumerate(parts):
                    row_box = [x1, y1 + i * slot, x2, y1 + (i + 1) * slot]
                    columns.append(idx._make_column(part, [], row_box, False))

        bubble = {
            'id': 0,
            'bbox': bubble_box,
            'direction': 'vertical_right_to_left' if vertical else 'horizontal_top_to_bottom',
            'style': str(meta.get('style', '') or ''),
            'font_size': int(meta.get('target_font_size') or 0),
            'column_count': len(columns),
            'char_count': sum(c['char_count'] for c in columns),
            'text': ''.join(c['text'] for c in columns),
            'columns': columns,
        }
        bubbles.append(bubble)

    bubbles = idx._sort_bubbles(bubbles, height)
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


def extract_zip(zip_path, limit=0, force=False):
    zip_path = Path(zip_path).resolve()
    if not zip_path.is_file():
        print(f'错误: 文件不存在: {zip_path}')
        sys.exit(1)

    stem = zip_path.stem
    out_json = zip_path.parent / f'{stem}_日文索引JSON.zip'
    out_txt = zip_path.parent / f'{stem}_日文索引TXT.zip'
    for output in (out_json, out_txt):
        if output.exists() and not force:
            print(f'错误: 输出文件已存在: {output}\n如需覆盖请加 --force')
            sys.exit(1)

    pipeline, _font_map = build_ja_pipeline()
    work_dir = Path(tempfile.mkdtemp(prefix='ja_index_'))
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
        if limit > 0:
            images = images[:limit]

        print(f'找到 {len(images)} 张图片，开始提取日文索引...')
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
                txt_path.write_text(idx.render_image_txt(doc), encoding='utf-8')
                docs.append(doc)
            except Exception as ex:
                print(f'  警告: {rel} 提取失败: {ex}', flush=True)

            if i == 0 or (i + 1) % 10 == 0 or i == len(images) - 1:
                print(f'  [{i+1}/{len(images)}] {rel} 累计{time.time()-t0:.0f}s', flush=True)

        summary_path = txt_dir / '00_全部图片汇总.txt'
        summary_path.write_text(idx.render_summary_txt(stem, docs), encoding='utf-8')

        print('打包索引文件...')
        idx._pack_dir(json_dir, out_json)
        idx._pack_dir(txt_dir, out_txt)
        print(f'完成: {len(docs)}/{len(images)} 张，耗时 {time.time()-t0:.0f}s')
        print(f'  {out_json} ({out_json.stat().st_size/1024/1024:.2f} MB)')
        print(f'  {out_txt} ({out_txt.stat().st_size/1024/1024:.2f} MB)')
    finally:
        shutil.rmtree(work_dir, ignore_errors=True)
        print('临时目录已清理')


def main():
    parser = argparse.ArgumentParser(description='提取压缩包图片里的日文文字索引')
    parser.add_argument('zip_file', help='要提取的图片 zip 压缩包')
    parser.add_argument('--limit', type=int, default=0, help='只处理前 N 张，0 表示全部')
    parser.add_argument('--force', action='store_true', help='覆盖已存在的输出文件')
    args = parser.parse_args()
    extract_zip(args.zip_file, args.limit, args.force)


if __name__ == '__main__':
    main()
