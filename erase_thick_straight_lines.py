#!/usr/bin/env python3
"""检测并擦除图片中的“粗黑、较直”线段，细线和弯线保持不变。

用法:
    python3 erase_thick_straight_lines.py 图片.png [-o 输出.png] [--debug-mask 掩膜.png]

检测思路:
    1. 取暗像素 -> 形态学开运算，先去掉细线、文字笔画、网点等；
    2. 连通域筛选：面积、长度、宽度、长宽比；
    3. 沿拟合方向分段统计宽度，只保留宽度稳定、两侧边缘大体平行的带状线段；
    4. 再按中线和边缘直线度过滤弯线、尖细笔画和变宽发丝；
    5. 蒙版只沿线段自身方向拉长，调用 LaMa 漫画擦除模型擦掉蒙版区域。
"""
import argparse
import sys
from pathlib import Path

import cv2
import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parent


def locate_lama_model():
    """找到仓库自带的 LaMa 擦除模型和 ComiTrans 代码目录。"""
    candidates = [ROOT / '02_繁体转简体', ROOT / 'models' / 'zh_convert']
    for base in candidates:
        if (base / 'comic_translate_core').is_dir() and (base / 'comic-translate-ai').is_dir():
            core = base.resolve()
            ai = core / 'comic-translate-ai'
            for path in (str(core), str(ai / 'main')):
                if path not in sys.path:
                    sys.path.insert(0, path)
            model = ai / 'models' / 'manga-lama' / 'lama-manga-dynamic.onnx'
            if not model.is_file():
                raise FileNotFoundError(f'找不到 LaMa 擦除模型: {model}')
            return model
    raise RuntimeError('找不到 comic_translate_core / comic-translate-ai，请检查仓库目录结构')


def _normalize_angle(angle):
    """把角度归一到 [-90, 90]。"""
    while angle > 90:
        angle -= 180
    while angle < -90:
        angle += 180
    return angle


def _analyze_strip(pts):
    """分析连通域是否像“带状线段”。

    返回长度、中线偏移、跨度、方向角、宽度统计和两侧边缘的平行度。
    """
    vx, vy, x0, y0 = cv2.fitLine(pts, cv2.DIST_L2, 0, 0.01, 0.01).flatten()
    angle = _normalize_angle(float(np.degrees(np.arctan2(vy, vx))))
    dx, dy = pts[:, 0] - x0, pts[:, 1] - y0
    u = dx * vx + dy * vy
    v = dx * (-vy) + dy * vx

    length = float(u.max() - u.min())
    n_bins = max(8, min(24, int(length // 4)))
    edges = np.linspace(u.min(), u.max(), n_bins + 1)
    bins = np.clip(np.digitize(u, edges[1:-1]), 0, n_bins - 1)

    centers, widths, left_pts, right_pts = [], [], [], []
    for b in range(n_bins):
        group = bins == b
        if group.sum() < 4:
            continue
        uu, vv = u[group], v[group]
        lo, hi = np.percentile(vv, 2), np.percentile(vv, 98)
        centers.append((float(uu.mean()), float((lo + hi) / 2)))
        widths.append(float(hi - lo))

        tol = max(1.0, (hi - lo) * 0.15)
        left = vv <= lo + tol
        right = vv >= hi - tol
        if left.sum() >= 2:
            left_pts.append(np.column_stack([uu[left], vv[left]]))
        if right.sum() >= 2:
            right_pts.append(np.column_stack([uu[right], vv[right]]))

    if len(centers) < 5 or len(widths) < 5:
        return (length, float('inf'), float('inf'), angle,
                float('inf'), float('inf'), float('inf'),
                float('inf'), float('inf'))

    centers = np.asarray(centers)
    widths = np.asarray(widths)
    center_span = float(centers[:, 1].max() - centers[:, 1].min())

    # 中线相对首尾连线的最大偏移
    first, last = centers[0], centers[-1]
    du = last[0] - first[0]
    if abs(du) < 1e-6:
        center_dev = float('inf')
    else:
        slope = (last[1] - first[1]) / du
        predicted = first[1] + slope * (centers[:, 0] - first[0])
        center_dev = float(np.abs(centers[:, 1] - predicted).max())

    width_mean = float(widths.mean())
    width_cv = float(widths.std() / max(width_mean, 1.0))
    width_ratio = float(widths.min() / max(widths.max(), 1.0))

    edge_rms = float('inf')
    edge_diff = float('inf')
    if len(left_pts) >= 3 and len(right_pts) >= 3:
        lp = np.vstack(left_pts).astype(np.float32)
        rp = np.vstack(right_pts).astype(np.float32)
        if len(lp) >= 3 and len(rp) >= 3:
            lvx, lvy, lx0, ly0 = cv2.fitLine(lp, cv2.DIST_L2, 0, 0.01, 0.01).flatten()
            rvx, rvy, rx0, ry0 = cv2.fitLine(rp, cv2.DIST_L2, 0, 0.01, 0.01).flatten()
            la = _normalize_angle(float(np.degrees(np.arctan2(lvy, lvx))))
            ra = _normalize_angle(float(np.degrees(np.arctan2(rvy, rvx))))
            edge_diff = abs(la - ra)
            ld = np.abs((lp[:, 0] - lx0) * (-lvy) + (lp[:, 1] - ly0) * lvx)
            rd = np.abs((rp[:, 0] - rx0) * (-rvy) + (rp[:, 1] - ry0) * rvx)
            edge_rms = float(max(np.sqrt(np.mean(ld ** 2)), np.sqrt(np.mean(rd ** 2))))

    return length, center_dev, center_span, angle, width_mean, width_cv, width_ratio, edge_diff, edge_rms


def detect_thick_straight_lines(bgr, *, dark_threshold, open_size, min_area,
                                min_length, min_width, max_width, min_aspect,
                                max_deviation, deviation_ratio, max_span, span_ratio,
                                max_angle, max_color_std, min_width_ratio,
                                max_width_cv, max_edge_angle_diff, max_edge_rms):
    gray = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY)
    dark = (gray < dark_threshold).astype(np.uint8) * 255

    kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (open_size, open_size))
    core = cv2.morphologyEx(dark, cv2.MORPH_OPEN, kernel)

    count, labels, stats, _ = cv2.connectedComponentsWithStats(core, 8)
    accepted, details = [], []
    for i in range(1, count):
        area = int(stats[i, cv2.CC_STAT_AREA])
        if area < min_area:
            continue

        ys, xs = np.where(labels == i)
        pts = np.column_stack([xs, ys]).astype(np.float32)
        (length, deviation, span, angle, width, width_cv, width_ratio,
         edge_diff, edge_rms) = _analyze_strip(pts)

        if length < min_length:
            continue
        if not (min_width <= width <= max_width):
            continue
        if length / width < min_aspect:
            continue
        if deviation > max(max_deviation, deviation_ratio * length):
            continue
        if span > max(max_span, span_ratio * length):
            continue
        if max_angle < 180 and abs(angle) > max_angle:
            continue
        if width_ratio < min_width_ratio or width_cv > max_width_cv:
            continue
        if edge_diff > max_edge_angle_diff:
            continue
        if edge_rms > max(max_edge_rms, 0.15 * width):
            continue

        colors = gray[ys, xs].astype(np.float32)
        if colors.mean() > dark_threshold or colors.std() > max_color_std:
            continue

        accepted.append(i)
        x, y, w, h = [int(v) for v in stats[i, :4]]
        details.append((x, y, w, h, length, width, deviation))

    mask = np.isin(labels, accepted).astype(np.uint8) * 255 if accepted else np.zeros_like(gray)
    return mask, details


def build_oriented_mask(core, kernel_length, kernel_width, min_area):
    """把每条线段的蒙版沿自身方向拉长，垂直方向只留很窄的余量。"""
    count, labels, stats, _ = cv2.connectedComponentsWithStats(core, 8)
    mask = np.zeros_like(core)
    for i in range(1, count):
        if stats[i, cv2.CC_STAT_AREA] < min_area:
            continue
        component = (labels == i).astype(np.uint8) * 255
        ys, xs = np.where(component > 0)
        pts = np.column_stack([xs, ys]).astype(np.float32)
        vx, vy, _, _ = cv2.fitLine(pts, cv2.DIST_L2, 0, 0.01, 0.01).flatten()
        angle = float(np.degrees(np.arctan2(vy, vx)))

        kernel = np.ones((kernel_width, kernel_length), dtype=np.uint8) * 255
        center = ((kernel_length - 1) / 2.0, (kernel_width - 1) / 2.0)
        matrix = cv2.getRotationMatrix2D(center, angle, 1)
        kernel = cv2.warpAffine(
            kernel, matrix, (kernel_length, kernel_width),
            flags=cv2.INTER_NEAREST, borderValue=0)
        mask = np.maximum(mask, cv2.dilate(component, kernel))
    return mask


def save_image(image, path):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.suffix.lower() in {'.jpg', '.jpeg'}:
        image.convert('RGB').save(path, quality=95)
    else:
        image.save(path)


def main():
    parser = argparse.ArgumentParser(description='擦除图片里的粗黑直线段（弯线不擦）')
    parser.add_argument('image', help='输入图片路径')
    parser.add_argument('-o', '--output', help='输出图片路径，默认 <原名>_擦直线.<扩展名>')
    parser.add_argument('--debug-mask', help='可选：保存检测到的粗线蒙版，便于检查')
    parser.add_argument('--dark-threshold', type=int, default=50, help='暗像素灰度阈值，默认 50')
    parser.add_argument('--open-size', type=int, default=9, help='开运算核大小，越大越只保留粗线，默认 9')
    parser.add_argument('--min-area', type=int, default=80, help='连通域最小面积，默认 80')
    parser.add_argument('--min-length', type=float, default=20, help='线段最小长度，默认 20')
    parser.add_argument('--min-width', type=float, default=6, help='线段最小宽度，默认 6')
    parser.add_argument('--max-width', type=float, default=100, help='线段最大宽度，默认 100')
    parser.add_argument('--min-aspect', type=float, default=1.4, help='最小长宽比，默认 1.4')
    parser.add_argument('--max-deviation', type=float, default=20,
                        help='中线偏移绝对上限（px），默认 20')
    parser.add_argument('--deviation-ratio', type=float, default=0.15,
                        help='中线偏移相对长度上限，默认 0.15')
    parser.add_argument('--max-span', type=float, default=30, help='中线跨度绝对上限（px），默认 30')
    parser.add_argument('--span-ratio', type=float, default=0.20, help='中线跨度相对长度上限，默认 0.20')
    parser.add_argument('--max-angle', type=float, default=180,
                        help='与水平方向的最大夹角（度），180 表示不限方向')
    parser.add_argument('--max-color-std', type=float, default=25,
                        help='线段灰度标准差上限，越小越要求颜色一致，默认 25')
    parser.add_argument('--min-width-ratio', type=float, default=0.60,
                        help='最窄处/最宽处下限，过滤尖细和变宽的笔画，默认 0.60')
    parser.add_argument('--max-width-cv', type=float, default=0.35,
                        help='宽度变异系数上限，越小越要求宽度稳定，默认 0.35')
    parser.add_argument('--max-edge-angle-diff', type=float, default=12,
                        help='两侧边缘夹角差上限（度），默认 12')
    parser.add_argument('--max-edge-rms', type=float, default=4,
                        help='两侧边缘直线拟合残差上限（px），默认 4')
    parser.add_argument('--mask-length', type=int, default=15,
                        help='蒙版沿横线方向的长度，默认 15')
    parser.add_argument('--mask-width', type=int, default=9,
                        help='蒙版垂直横线的宽度，越小越不碰纵向笔画，默认 9')
    args = parser.parse_args()

    src = Path(args.image).resolve()
    if not src.is_file():
        parser.error(f'图片不存在: {src}')
    suffix = src.suffix if src.suffix.lower() in {'.png', '.jpg', '.jpeg', '.webp', '.bmp'} else '.png'
    out = Path(args.output).resolve() if args.output else src.with_name(f'{src.stem}_擦直线{suffix}')

    bgr = cv2.imread(str(src), cv2.IMREAD_COLOR)
    if bgr is None:
        raise RuntimeError(f'无法读取图片: {src}')

    mask, details = detect_thick_straight_lines(
        bgr,
        dark_threshold=args.dark_threshold,
        open_size=args.open_size,
        min_area=args.min_area,
        min_length=args.min_length,
        min_width=args.min_width,
        max_width=args.max_width,
        min_aspect=args.min_aspect,
        max_deviation=args.max_deviation,
        deviation_ratio=args.deviation_ratio,
        max_span=args.max_span,
        span_ratio=args.span_ratio,
        max_angle=args.max_angle,
        max_color_std=args.max_color_std,
        min_width_ratio=args.min_width_ratio,
        max_width_cv=args.max_width_cv,
        max_edge_angle_diff=args.max_edge_angle_diff,
        max_edge_rms=args.max_edge_rms,
    )

    print(f'检测到 {len(details)} 条粗黑直线段:')
    for x, y, w, h, length, width, deviation in details:
        print(f'  bbox=({x},{y},{w},{h}) 长度={length:.1f} 宽度={width:.1f} '
              f'中线偏移={deviation:.2f}px')

    erase_mask = build_oriented_mask(mask, args.mask_length, args.mask_width, args.min_area)

    if args.debug_mask:
        debug_path = Path(args.debug_mask).resolve()
        debug_path.parent.mkdir(parents=True, exist_ok=True)
        cv2.imwrite(str(debug_path), erase_mask)
        print(f'蒙版已保存: {debug_path}')

    rgb = Image.fromarray(cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB))
    if erase_mask.any():
        model = locate_lama_model()
        from manga_lama import MangaLama

        inpainter = MangaLama(str(model), device='cpu')
        rgb = inpainter(rgb, Image.fromarray(erase_mask))
    else:
        print('未检测到符合条件的粗直线段，输出原图。')

    save_image(rgb, out)
    print(f'完成: {out}')


if __name__ == '__main__':
    main()
