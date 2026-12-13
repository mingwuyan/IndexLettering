#!/usr/bin/env python3
"""一键压缩包漫画上色：逐张处理、超时跳过、自动打包。

用法:
    python3 auto_colorize_zip.py <压缩包.zip> [--infer-size 1280] [--timeout 0]

输出:
    <原文件名>上色.zip，保存在原压缩包同目录。

模型:
    models/colorization/manga-light/v6_generator.onnx
    models/colorization/manga-light/v6_sam_encoder.onnx
"""
import argparse
import multiprocessing as mp
import shutil
import sys
import tempfile
import time
import zipfile
from pathlib import Path

import cv2
import numpy as np
import onnxruntime as ort

SCRIPT_DIR = Path(__file__).resolve().parent
MODEL_DIR = SCRIPT_DIR / 'models' / 'colorization' / 'manga-light'
GENERATOR = MODEL_DIR / 'v6_generator.onnx'
SAM_ENCODER = MODEL_DIR / 'v6_sam_encoder.onnx'

IMAGE_EXTS = {'.jpg', '.jpeg', '.png', '.webp', '.bmp', '.tif', '.tiff'}
DEFAULT_TIMEOUT = 120.0
MIN_BASELINE = 10.0

_SESSION = None
_SAM = None


def load_sessions():
    global _SESSION, _SAM
    if not GENERATOR.is_file() or not SAM_ENCODER.is_file():
        raise FileNotFoundError(f'上色模型不存在: {MODEL_DIR}')
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    options.inter_op_num_threads = 1
    options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
    options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    _SESSION = ort.InferenceSession(str(GENERATOR), sess_options=options,
                                    providers=['CPUExecutionProvider'])
    _SAM = ort.InferenceSession(str(SAM_ENCODER), sess_options=options,
                                providers=['CPUExecutionProvider'])


def colorize_one(src, dst, infer_size):
    gray = cv2.imread(str(src), cv2.IMREAD_GRAYSCALE)
    if gray is None:
        raise ValueError(f'无法读取图片: {src}')
    height, width = gray.shape[:2]
    line = cv2.resize(gray, (infer_size, infer_size), interpolation=cv2.INTER_AREA)
    normalized = line.astype(np.float32) / 127.5 - 1.0

    sam_plane = cv2.resize((normalized + 1.0) / 2.0, (1024, 1024),
                           interpolation=cv2.INTER_LINEAR)
    sam_rgb = np.stack([sam_plane, sam_plane, sam_plane], axis=0)[None]
    sam_rgb = np.ascontiguousarray(sam_rgb, dtype=np.float32)
    sam_level0, sam_level1 = _SAM.run(None, {'rgb_input': sam_rgb})
    wd14 = np.zeros((1, 1024), dtype=np.float32)

    output = _SESSION.run(None, {
        'L_bw': normalized[None, None],
        'sam_level0': sam_level0,
        'sam_level1': sam_level1,
        'wd14_embedding': wd14,
    })[0][0]
    rgb = np.clip((output.transpose(1, 2, 0) + 1.0) * 127.5, 0, 255).astype(np.uint8)
    rgb = cv2.resize(rgb, (width, height), interpolation=cv2.INTER_LANCZOS4)
    if Path(dst).suffix.lower() in {'.jpg', '.jpeg'}:
        cv2.imwrite(str(dst), cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR),
                    [cv2.IMWRITE_JPEG_QUALITY, 95])
    else:
        cv2.imwrite(str(dst), cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR))


def _worker(conn, infer_size):
    try:
        load_sessions()
        conn.send(('ready', None))
    except Exception as exc:
        conn.send(('init_error', f'{type(exc).__name__}: {exc}'))
        return
    while True:
        try:
            task = conn.recv()
        except (EOFError, KeyboardInterrupt):
            break
        if task is None:
            break
        src, dst = task
        started = time.time()
        try:
            colorize_one(src, dst, infer_size)
            conn.send(('ok', time.time() - started))
        except Exception as exc:
            conn.send(('error', f'{type(exc).__name__}: {exc}'))


def _start_worker(ctx, infer_size):
    parent_conn, child_conn = ctx.Pipe()
    proc = ctx.Process(target=_worker, args=(child_conn, infer_size), daemon=True)
    proc.start()
    child_conn.close()
    if not parent_conn.poll(180):
        raise RuntimeError('上色工作进程启动超时')
    status, payload = parent_conn.recv()
    if status != 'ready':
        raise RuntimeError(f'上色工作进程启动失败: {payload}')
    return proc, parent_conn


def _stop_worker(proc, conn):
    if proc is not None and proc.is_alive():
        try:
            conn.send(None)
        except Exception:
            pass
        proc.join(timeout=5)
        if proc.is_alive():
            proc.terminate()
            proc.join()
    if conn is not None:
        conn.close()


def process_images(images, infer_size, fixed_timeout=0):
    ctx = mp.get_context('spawn')
    proc, conn = _start_worker(ctx, infer_size)
    timeout = float(fixed_timeout) if fixed_timeout else None
    ok_count = 0
    skipped = []
    started = time.time()

    try:
        for index, image in enumerate(images, 1):
            if not proc.is_alive():
                _stop_worker(proc, conn)
                proc, conn = _start_worker(ctx, infer_size)
                print(f'  工作进程重启，跳过 {image.name}', flush=True)
                skipped.append(image.name)
                continue

            limit = timeout or DEFAULT_TIMEOUT
            try:
                conn.send((str(image), str(image)))
            except Exception:
                _stop_worker(proc, conn)
                proc, conn = _start_worker(ctx, infer_size)
                print(f'  工作进程不可用，跳过 {image.name}', flush=True)
                skipped.append(image.name)
                continue

            if not conn.poll(limit):
                print(f'  超时 {limit:.0f}s，跳过 {image.name}', flush=True)
                skipped.append(image.name)
                _stop_worker(proc, conn)
                proc, conn = _start_worker(ctx, infer_size)
                continue

            try:
                status, payload = conn.recv()
            except EOFError:
                print(f'  工作进程异常退出，跳过 {image.name}', flush=True)
                skipped.append(image.name)
                _stop_worker(proc, conn)
                proc, conn = _start_worker(ctx, infer_size)
                continue

            if status == 'ok':
                ok_count += 1
                elapsed = float(payload)
                if timeout is None:
                    timeout = max(elapsed, MIN_BASELINE) * 2
                    print(f'  基准单张耗时 {elapsed:.1f}s，超时设为 {timeout:.1f}s',
                          flush=True)
                print(f'  [{index}/{len(images)}] {image.name} 耗时 {elapsed:.1f}s',
                      flush=True)
            else:
                print(f'  [{index}/{len(images)}] {image.name} 失败: {payload}',
                      flush=True)
    finally:
        _stop_worker(proc, conn)

    print(f'上色完成: {ok_count}/{len(images)} 张，跳过 {len(skipped)} 张，'
          f'总耗时 {time.time()-started:.0f}s')
    return ok_count


def process_zip(zip_path, infer_size, fixed_timeout):
    zip_path = Path(zip_path).resolve()
    if not zip_path.is_file():
        print(f'错误: 文件不存在: {zip_path}')
        sys.exit(1)
    out_zip = zip_path.with_name(f'{zip_path.stem}上色.zip')
    print(f'输入: {zip_path.name}')
    print(f'输出: {out_zip.name}')
    print(f'推理尺寸: {infer_size}x{infer_size}')

    tmp_dir = Path(tempfile.mkdtemp(prefix='colorize_zip_'))
    try:
        with zipfile.ZipFile(zip_path, 'r') as zf:
            zf.extractall(tmp_dir)
        images = sorted(p for p in tmp_dir.rglob('*')
                        if p.is_file() and p.suffix.lower() in IMAGE_EXTS)
        if not images:
            print('压缩包里没有图片!')
            return
        print(f'找到 {len(images)} 张图片，开始上色...')
        process_images(images, infer_size, fixed_timeout)

        print('重新打包...')
        with zipfile.ZipFile(out_zip, 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
            for path in tmp_dir.rglob('*'):
                if path.is_file():
                    zf.write(path, path.relative_to(tmp_dir))
        print(f'完成: {out_zip} ({out_zip.stat().st_size/1024/1024:.1f} MB)')
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)
        print('临时目录已清理')


def main():
    parser = argparse.ArgumentParser(description='一键压缩包漫画上色')
    parser.add_argument('zip_file', help='要处理的 zip 压缩包路径')
    parser.add_argument('--infer-size', type=int, default=1280,
                        help='上色推理边长，默认 1280（高精度）')
    parser.add_argument('--timeout', type=float, default=0,
                        help='固定单张超时秒数，0 表示自动按耗时设置')
    args = parser.parse_args()
    process_zip(args.zip_file, args.infer_size, args.timeout)


if __name__ == '__main__':
    main()
