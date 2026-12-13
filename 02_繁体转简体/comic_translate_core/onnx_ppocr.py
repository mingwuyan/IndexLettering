from __future__ import annotations

import math
from pathlib import Path

import cv2
import numpy as np
from comic_translate_core.inference_control import run_inference
from comic_translate_core.onnx_session import create_onnx_session
from PIL import Image


class OnnxPPOcr:
    """PP-OCRv5 line recognition with RapidOCR's embedded character dictionary.

    Input: BGR, NCHW, height 48, [-1, 1], zero padding; output: NTC CTC.
    Models and the reference format are linked in docs/MULTILINGUAL_OCR.md.
    """

    def __init__(self, model_path: str, device: str = "cpu"):
        if not Path(model_path).is_file():
            raise FileNotFoundError(f"PP-OCR 模型不存在: {model_path}，请运行 scripts/download_ocr_models.py")
        self.session = create_onnx_session(model_path, device)
        self.input = self.session.get_inputs()[0]
        if len(self.input.shape) != 4:
            raise ValueError("PP-OCR 模型输入必须为 NCHW。")
        metadata = self.session.get_modelmeta().custom_metadata_map
        characters = metadata.get("character", "").splitlines()
        if not characters:
            dict_path = Path(model_path).with_name(Path(model_path).stem + "_dict.txt")
            if dict_path.is_file():
                characters = dict_path.read_text(encoding="utf-8").splitlines()
        if not characters:
            raise ValueError(
                "PP-OCR 模型缺少 character 字典：需内置 metadata 或同目录的 <模型名>_dict.txt。"
            )
        self.characters = [""] + characters + [" "]
        self.height = self.input.shape[2] if isinstance(self.input.shape[2], int) else 48
        self.last_scale = 1.0
        self.last_width = 0

    def preprocess(self, image: Image.Image) -> np.ndarray:
        bgr = cv2.cvtColor(np.asarray(image.convert("RGB")), cv2.COLOR_RGB2BGR)
        width = max(1, math.ceil(self.height * bgr.shape[1] / bgr.shape[0]))
        fixed_width = self.input.shape[3]
        padded_width = fixed_width if isinstance(fixed_width, int) else max(320, min(4096, width))
        width = min(width, padded_width)
        pixels = cv2.resize(bgr, (width, self.height)).astype(np.float32) / 127.5 - 1.0
        batch = np.zeros((1, 3, self.height, padded_width), dtype=np.float32)
        batch[0, :, :, :width] = pixels.transpose(2, 0, 1)
        self.last_scale = width / max(1, bgr.shape[1])
        self.last_width = width
        return batch

    def recognize(self, image: Image.Image) -> tuple[str, float]:
        text, confidence, _ = self.recognize_with_boxes(image)
        return text, confidence

    def recognize_with_boxes(
        self, image: Image.Image
    ) -> tuple[str, float, list[tuple[str, float, float, float]]]:
        """识别文本行，并给出 CTC 对齐得到的字级 x 位置（输入图像坐标系）。

        返回 (text, confidence, boxes)，boxes 中每项为 (字符, x1, x2, 置信度)。
        CTC 时间步近似均匀覆盖图片宽度，因此每个字符的 x 区间由它占用的时间步换算而来。
        """
        scores = run_inference(self.session, None, {self.input.name: self.preprocess(image)})[0]
        if scores.ndim != 3 or scores.shape[2] != len(self.characters):
            raise ValueError("PP-OCR 输出与字符字典不匹配。")
        probs = scores[0]
        steps = probs.shape[0]
        ids = probs.argmax(axis=1)
        keep = np.r_[True, ids[1:] != ids[:-1]] & (ids != 0)
        indices = np.flatnonzero(keep)
        chars = [self.characters[i] for i in ids[indices]]
        confidences = [float(probs[t].max()) for t in indices]
        width = self.last_width / max(self.last_scale, 1e-6)
        gaps = np.diff(indices)
        median_gap = int(np.median(gaps)) if gaps.size else 1
        boxes = []
        for idx, (ch, conf) in enumerate(zip(chars, confidences)):
            t_start = int(indices[idx])
            # 末字容易被 CTC 尾部 blank 拉宽，用正常字距收窄边界。
            t_end = int(indices[idx + 1]) if idx + 1 < len(indices) else min(steps, t_start + median_gap + 1)
            x1 = t_start / steps * width
            x2 = t_end / steps * width
            boxes.append((ch, x1, x2, conf))
        confidence = float(np.mean(confidences)) if confidences else 0.0
        return "".join(chars).strip(), confidence, boxes
