"""One rule for how many pixels a PDF page becomes.

A page raster is a coordinate system: a label's ``bbox_xyxy`` means nothing
without the exact image that produced it. The browser annotator, the model
pre-labeler and the VLM page screener therefore have to rasterize a page the
same way, or a reviewer ends up looking at a sharper drawing than the model
ever saw.

``page_render_scale`` is that single rule: pixels per PDF point at a target
DPI, clamped so a large sheet cannot exceed the pixel budget. It is the rule of
``annotator.web.render_pdf_page`` and of every PDF proposal scanner.
"""
from __future__ import annotations

import math

DEFAULT_PAGE_DPI = 150.0
"""DPI the browser annotator renders at; existing labels are pinned to it."""

MAX_PAGE_PIXELS = 30_000_000
"""Upper bound on a rendered page, applied by clamping the scale, not the DPI."""


def page_render_scale(width_pt: float, height_pt: float,
                      dpi: float = DEFAULT_PAGE_DPI,
                      max_pixels: int = MAX_PAGE_PIXELS) -> float:
    """Pixels per PDF point for a page at ``dpi`` under a pixel-count cap."""
    factor = float(dpi) / 72.0
    if width_pt * factor * height_pt * factor > max_pixels:
        factor = math.sqrt(max_pixels / max(1.0, float(width_pt) * float(height_pt)))
    return factor
