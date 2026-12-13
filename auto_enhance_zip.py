#!/usr/bin/env python3
"""
一键压缩包图片增强脚本

用法:
    python3 auto_enhance_zip.py <压缩包路径>
    python3 auto_enhance_zip.py <压缩包路径> --scale 3

功能:
    1. 解压指定 zip 到临时目录
    2. 对所有图片 (jpg/jpeg/png/webp/bmp) 进行 AI 超分辨率增强
    3. 重新打包为 "<原文件名>增强.zip"，保存在原压缩包同目录
    4. 清理临时目录

依赖:
    pip install onnxruntime opencv-python-headless numpy

模型:
    models/image_enhance/anime_fp32.onnx (Real-ESRGAN anime, 18MB)
"""

import argparse
import cv2
import glob
import numpy as np
import onnxruntime as ort
import os
import shutil
import sys
import tempfile
import time
import zipfile
from pathlib import Path

# 模型路径（相对脚本所在目录）
SCRIPT_DIR = Path(__file__).resolve().parent
MODEL_PATH = SCRIPT_DIR / 'models' / 'image_enhance' / 'anime_fp32.onnx'

IMAGE_EXTS = {'.jpg', '.jpeg', '.png', '.webp', '.bmp', '.JPG', '.JPEG', '.PNG', '.WEBP', '.BMP'}

# 增强参数
TILE = 256
PAD = 16


def load_model():
    if not MODEL_PATH.exists():
        print(f'错误: 模型文件不存在: {MODEL_PATH}')
        sys.exit(1)
    print(f'加载模型: {MODEL_PATH.name}')
    sess = ort.InferenceSession(str(MODEL_PATH), providers=['CPUExecutionProvider'])
    return sess, sess.get_inputs()[0].name, sess.get_outputs()[0].name


def enhance_image(sess, input_name, output_name, img_path, out_path, scale):
    """单张图片增强（分块推理 + 重叠融合）"""
    img = cv2.imread(str(img_path))
    if img is None:
        print(f'  警告: 无法读取 {img_path}, 跳过')
        return False

    h, w = img.shape[:2]
    out_h, out_w = int(round(h * scale)), int(round(w * scale))
    result = np.zeros((out_h, out_w, 3), dtype=np.float32)
    weight = np.zeros((out_h, out_w, 1), dtype=np.float32)

    for y in range(0, h, TILE - PAD * 2):
        for x in range(0, w, TILE - PAD * 2):
            y0, y1 = y, min(y + TILE, h)
            x0, x1 = x, min(x + TILE, w)
            tile = img[y0:y1, x0:x1]

            # 归一化 + BGR→RGB + HWC→NCHW
            t = tile.astype(np.float32) / 255.0
            t = cv2.cvtColor(t, cv2.COLOR_BGR2RGB)
            t = np.transpose(t, (2, 0, 1))[None, ...]

            o = sess.run([output_name], {input_name: t})[0][0]
            o = np.transpose(o, (1, 2, 0))
            o = cv2.cvtColor(o, cv2.COLOR_RGB2BGR)
            o = np.clip(o, 0, 1)

            oy0, oy1 = int(round(y0 * scale)), int(round(y1 * scale))
            ox0, ox1 = int(round(x0 * scale)), int(round(x1 * scale))
            oh, ow = max(1, oy1 - oy0), max(1, ox1 - ox0)
            o = cv2.resize(o, (ow, oh), interpolation=cv2.INTER_LINEAR)

            # 边缘渐变权重
            edge = max(1, int(round(PAD * scale)))
            wy = np.ones(oh, dtype=np.float32)
            wx = np.ones(ow, dtype=np.float32)
            if oh > edge * 2:
                wy[:edge] = np.linspace(0, 1, edge)
                wy[-edge:] = np.linspace(1, 0, edge)
            if ow > edge * 2:
                wx[:edge] = np.linspace(0, 1, edge)
                wx[-edge:] = np.linspace(1, 0, edge)
            wm = (wy[:, None] * wx[None, :])[:, :, None]

            result[oy0:oy1, ox0:ox1] += o * wm
            weight[oy0:oy1, ox0:ox1] += wm

    result = result / np.maximum(weight, 1e-6)
    out = np.clip(result * 255, 0, 255).astype(np.uint8)

    # 输出格式：保持原扩展名
    ext = Path(out_path).suffix.lower()
    if ext in ('.jpg', '.jpeg'):
        cv2.imwrite(str(out_path), out, [cv2.IMWRITE_JPEG_QUALITY, 95])
    else:
        cv2.imwrite(str(out_path), out)
    return True


def process_zip(zip_path, scale):
    zip_path = Path(zip_path).resolve()
    if not zip_path.exists():
        print(f'错误: 文件不存在: {zip_path}')
        sys.exit(1)

    # 输出文件名：原名 + 增强
    stem = zip_path.stem
    out_zip = zip_path.parent / f'{stem}增强.zip'
    print(f'输入: {zip_path.name}')
    print(f'输出: {out_zip.name}')
    print(f'放大倍数: {scale}x')

    sess, input_name, output_name = load_model()

    # 解压到临时目录
    tmp_dir = Path(tempfile.mkdtemp(prefix='enhance_zip_'))
    print(f'临时目录: {tmp_dir}')

    try:
        with zipfile.ZipFile(zip_path, 'r') as zf:
            zf.extractall(tmp_dir)
        print('解压完成')

        # 找所有图片
        images = []
        for f in tmp_dir.rglob('*'):
            if f.is_file() and f.suffix.lower() in IMAGE_EXTS:
                images.append(f)
        images.sort()

        if not images:
            print('压缩包里没有图片!')
            return

        print(f'找到 {len(images)} 张图片，开始增强...')
        t0 = time.time()
        ok_count = 0

        for i, img_path in enumerate(images):
            # 增强后覆盖原文件
            if enhance_image(sess, input_name, output_name, img_path, img_path, scale):
                ok_count += 1
            if (i + 1) % 10 == 0 or i == 0 or i == len(images) - 1:
                elapsed = time.time() - t0
                print(f'  [{i+1}/{len(images)}] {img_path.name} 累计{elapsed:.0f}s', flush=True)

        print(f'增强完成: {ok_count}/{len(images)} 张，耗时 {time.time()-t0:.0f}s')

        # 重新打包（保持原目录结构）
        print('重新打包...')
        with zipfile.ZipFile(out_zip, 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
            for f in tmp_dir.rglob('*'):
                if f.is_file():
                    arcname = f.relative_to(tmp_dir)
                    zf.write(f, arcname)

        size_mb = out_zip.stat().st_size / 1024 / 1024
        print(f'完成: {out_zip} ({size_mb:.1f} MB)')

    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)
        print('临时目录已清理')


def main():
    parser = argparse.ArgumentParser(description='一键压缩包图片增强')
    parser.add_argument('zip_file', help='要处理的 zip 压缩包路径')
    parser.add_argument('--scale', type=float, default=2.0, choices=[1.5, 2.0, 3.0, 4.0],
                        help='放大倍数 (默认 2，可选 1.5/2/3/4)')
    args = parser.parse_args()

    process_zip(args.zip_file, args.scale)


if __name__ == '__main__':
    main()
