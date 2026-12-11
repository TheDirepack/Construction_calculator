"""Class-agnostic SAM 2 candidates for Inkling to review on a blueprint page."""
from __future__ import annotations

import math

import numpy as np
from PIL import Image, ImageDraw, ImageFont

from blueprint_symbols.label_schema import iou
from blueprint_symbols.multiscale import plan_pyramid_tiles, touches_inner_edge

MODEL = "facebook/sam2.1-hiera-small"
MIN_SIDE = 6
MAX_SIDE = 280
REVIEW_BATCH = 12


class Segmenter:
    model = MODEL

    def __init__(self, device=0):
        from transformers import pipeline

        self.generate = pipeline("mask-generation", model=self.model, device=device)

    def masks(self, image: Image.Image):
        result = self.generate(image, points_per_crop=32, points_per_batch=32,
                               pred_iou_thresh=0.68, stability_score_thresh=0.76)
        return result["masks"]


def proposals(image: Image.Image, segmenter: Segmenter, tile_size: int):
    """Discover boxes from automatic masks and move them into native page coordinates."""
    found = []
    for tile in plan_pyramid_tiles(*image.size, tile_size=tile_size, overlap=tile_size // 5):
        crop = image.crop(tile.source_box)
        ink = np.asarray(crop.convert("L")) < 235
        if not ink.any():
            continue
        for candidate in segmenter.masks(crop):
            mask = np.asarray(candidate, dtype=bool)
            if mask.shape != ink.shape:
                raise ValueError("SAM 2 returned a mask at the wrong page-tile size")
            ys, xs = np.nonzero(mask)
            if not len(xs):
                continue
            box = (int(xs.min()), int(ys.min()), int(xs.max()) + 1, int(ys.max()) + 1)
            x0, y0, x1, y1 = box
            width, height = x1 - x0, y1 - y0
            if (min(width, height) < MIN_SIDE or max(width, height) > MAX_SIDE
                    or max(width, height) > 7 * min(width, height)
                    or touches_inner_edge(tile, box)):
                continue
            # Remove smooth fills and most blank-paper regions before paying for a review.
            if ink[y0:y1, x0:x1].sum() < 6:
                continue
            page_box = tile.to_page_box(box)
            if not any(iou(page_box, previous) >= 0.6 for previous in found):
                found.append(page_box)
    return found


def review_sheet(image: Image.Image, boxes: list) -> Image.Image:
    """Make a contact sheet with a numbered, boxed candidate and nearby linework."""
    width, height = 200, 170
    cols = min(4, len(boxes))
    sheet = Image.new("RGB", (cols * width, math.ceil(len(boxes) / cols) * height), "white")
    draw = ImageDraw.Draw(sheet)
    font = ImageFont.load_default(size=16)
    for i, (x0, y0, x1, y1) in enumerate(boxes):
        pad = max(6, round(max(x1 - x0, y1 - y0) / 4))
        left, top = max(0, int(x0) - pad), max(0, int(y0) - pad)
        crop = image.crop((left, top, min(image.width, math.ceil(x1) + pad),
                           min(image.height, math.ceil(y1) + pad)))
        old_w, old_h = crop.size
        scale = min((width - 10) / old_w, (height - 28) / old_h)
        crop = crop.resize((max(1, round(old_w * scale)), max(1, round(old_h * scale))),
                           Image.Resampling.BICUBIC)
        ox, oy = (i % cols) * width + 5, (i // cols) * height
        sheet.paste(crop, (ox, oy + 24))
        draw.text((ox, oy + 2), str(i + 1), fill="black", font=font)
        sx, sy = crop.width / old_w, crop.height / old_h
        draw.rectangle((ox + (x0 - left) * sx, oy + 24 + (y0 - top) * sy,
                        ox + (x1 - left) * sx, oy + 24 + (y1 - top) * sy),
                       outline=(210, 40, 40), width=2)
    return sheet
