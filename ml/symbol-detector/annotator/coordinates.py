"""Page-relative annotation coordinates.

A label's position belongs to the drawing, not to the pixels of one render.
Every box is stored twice:

* ``bbox_xyxy`` (plus ``bbox_rotated``, ``anchors``, ``snap_vector`` and
  ``obb_corners``) in pixels of the raster named by the page's ``image_path``.
  That is what the annotator edits, what training crops, and what every
  existing reader expects.
* ``bbox_norm`` -- the same box as fractions of the page width and height,
  measured from the top-left corner, ``[x0/W, y0/H, x1/W, y1/H]``.

``bbox_norm`` is the canonical position. When a page is opened against a raster
of another size (another DPI, another pixel budget, a crop, another machine's
render) :func:`rescale_document` regenerates the pixel fields from it, scaling
x and y independently. No label position depends on the DPI it was drawn at,
and a page never has to be rejected because its render changed.
"""
from __future__ import annotations

import copy
import math

#: Page-level coordinate system of the pixel fields. Unchanged: readers of
#: ``bbox_xyxy`` keep working, they just get pixels of the current render.
PIXEL_COORDINATE_SYSTEM = "original_page_pixels_top_left_y_down"

#: Per-box field holding the canonical page-relative position.
NORM_FIELD = "bbox_norm"

_ROUND = 3
_NORM_ROUND = 6


def _finite(*values) -> bool:
    return all(type(v) in (int, float) and math.isfinite(float(v)) for v in values)


def page_size(data: dict) -> tuple[float, float] | None:
    """``(width, height)`` in pixels of the raster a page entry describes."""
    try:
        width = float(data.get("image_width"))
        height = float(data.get("image_height"))
    except (TypeError, ValueError):
        return None
    if not _finite(width, height) or width <= 0 or height <= 0:
        return None
    return width, height


def box_to_norm(box, width: float, height: float) -> list[float]:
    """Pixel box -> fractions of the page, top-left origin."""
    x0, y0, x1, y1 = (float(v) for v in box)
    return [round(x0 / width, _NORM_ROUND), round(y0 / height, _NORM_ROUND),
            round(x1 / width, _NORM_ROUND), round(y1 / height, _NORM_ROUND)]


def box_from_norm(norm, width: float, height: float) -> list[float]:
    """Fractions of the page -> pixel box, clamped to the raster."""
    x0, y0, x1, y1 = (float(v) for v in norm)
    px0 = min(max(x0 * width, 0.0), width)
    py0 = min(max(y0 * height, 0.0), height)
    px1 = min(max(x1 * width, 0.0), width)
    py1 = min(max(y1 * height, 0.0), height)
    return [round(px0, _ROUND), round(py0, _ROUND), round(px1, _ROUND), round(py1, _ROUND)]


def valid_norm(value) -> bool:
    """Whether ``value`` is a usable ``bbox_norm`` (ordered, inside the page)."""
    if not isinstance(value, (list, tuple)) or len(value) != 4:
        return False
    if not _finite(*value):
        return False
    x0, y0, x1, y1 = (float(v) for v in value)
    return 0.0 <= x0 < x1 <= 1.0 and 0.0 <= y0 < y1 <= 1.0


def _scale_point(x, y, sx: float, sy: float) -> list[float]:
    return [round(float(x) * sx, _ROUND), round(float(y) * sy, _ROUND)]


def _scale_corners(corners, sx: float, sy: float):
    out = []
    for point in corners:
        try:
            out.append(_scale_point(point[0], point[1], sx, sy))
        except (TypeError, ValueError, IndexError):
            return None
    return out


def scale_item(item: dict, sx: float, sy: float) -> dict:
    """A box's pixel geometry scaled by ``sx`` horizontally and ``sy``
    vertically. Everything else in the item is preserved.

    A rotated box keeps its angle when the two scales are equal (a DPI change
    is uniform). Under a non-uniform scale the rectangle is no longer a
    rectangle, so the item falls back to the axis-aligned hull of its scaled
    corners.
    """
    out = copy.deepcopy(item)
    out.pop(NORM_FIELD, None)
    if sx == 1.0 and sy == 1.0:
        return out

    box_scaled = False
    rotated = out.get("bbox_rotated")
    if isinstance(rotated, dict) and _finite(rotated.get("cx"), rotated.get("cy"),
                                            rotated.get("w"), rotated.get("h")):
        cx = float(rotated["cx"]) * sx
        cy = float(rotated["cy"]) * sy
        w = float(rotated["w"]) * sx
        h = float(rotated["h"]) * sy
        angle = float(rotated.get("angle_deg") or 0.0)
        if abs(sx - sy) > 1e-9 * max(abs(sx), abs(sy), 1.0):
            from annotator.model import RotatedBox
            corners = RotatedBox(float(rotated["cx"]), float(rotated["cy"]),
                                 float(rotated["w"]), float(rotated["h"]), angle).corners()
            scaled = [(px * sx, py * sy) for px, py in corners]
            xs = [p[0] for p in scaled]
            ys = [p[1] for p in scaled]
            out["bbox_rotated"] = {
                "cx": round((min(xs) + max(xs)) / 2.0, _ROUND),
                "cy": round((min(ys) + max(ys)) / 2.0, _ROUND),
                "w": round(max(xs) - min(xs), _ROUND),
                "h": round(max(ys) - min(ys), _ROUND),
                "angle_deg": 0.0,
            }
            out["bbox_xyxy"] = [round(min(xs), _ROUND), round(min(ys), _ROUND),
                                round(max(xs), _ROUND), round(max(ys), _ROUND)]
            box_scaled = True
        else:
            # Uniform scale: the oriented box scales as a whole, and its
            # axis-aligned hull (bbox_xyxy, scaled below) stays the hull.
            out["bbox_rotated"] = {"cx": round(cx, _ROUND), "cy": round(cy, _ROUND),
                                   "w": round(w, _ROUND), "h": round(h, _ROUND),
                                   "angle_deg": round(angle, _ROUND)}

    box = out.get("bbox_xyxy")
    if not box_scaled and isinstance(box, (list, tuple)) and len(box) == 4 and _finite(*box):
        out["bbox_xyxy"] = [round(float(box[0]) * sx, _ROUND), round(float(box[1]) * sy, _ROUND),
                            round(float(box[2]) * sx, _ROUND), round(float(box[3]) * sy, _ROUND)]

    for key in ("obb_corners", "oriented_corners"):
        corners = out.get(key)
        if isinstance(corners, list):
            scaled = _scale_corners(corners, sx, sy)
            if scaled is None:
                out.pop(key, None)
            else:
                out[key] = scaled

    anchors = out.get("anchors")
    if isinstance(anchors, dict):
        for anchor in anchors.values():
            if isinstance(anchor, dict) and isinstance(anchor.get("xy"), (list, tuple)) \
                    and len(anchor["xy"]) == 2 and _finite(*anchor["xy"]):
                anchor["xy"] = _scale_point(anchor["xy"][0], anchor["xy"][1], sx, sy)

    snap = out.get("snap_vector")
    if isinstance(snap, dict):
        origin = snap.get("origin")
        if isinstance(origin, (list, tuple)) and len(origin) == 2 and _finite(*origin):
            snap["origin"] = _scale_point(origin[0], origin[1], sx, sy)
        direction = snap.get("direction")
        if isinstance(direction, (list, tuple)) and len(direction) == 2 and _finite(*direction):
            dx = float(direction[0]) * sx
            dy = float(direction[1]) * sy
            norm = math.hypot(dx, dy)
            if norm > 1e-9:
                snap["direction"] = [round(dx / norm, 4), round(dy / norm, 4)]
    return out


def with_page_relative(item: dict, width: float, height: float) -> dict:
    """The item with ``bbox_norm`` recomputed from its pixel box.

    The pixel box stays the editing surface: whatever a person or an agent
    saved is what the fractions describe. Applied at the single write path so
    every writer (annotator, agent, model, import) stores the same fields.
    """
    out = copy.deepcopy(item)
    box = out.get("bbox_xyxy")
    if isinstance(box, (list, tuple)) and len(box) == 4 and _finite(*box) \
            and width > 0 and height > 0:
        out[NORM_FIELD] = box_to_norm(box, width, height)
    else:
        out.pop(NORM_FIELD, None)
    return out


def with_page_relative_document(data: dict) -> dict:
    """Attach ``bbox_norm`` to every box of a page entry, in place and returned."""
    size = page_size(data)
    if size is None:
        return data
    width, height = size
    for key in ("instances", "rejected_proposals"):
        items = data.get(key)
        if not isinstance(items, list):
            continue
        data[key] = [with_page_relative(item, width, height)
                     if isinstance(item, dict) else item for item in items]
    return data


def rescale_document(data: dict, width: int, height: int) -> dict:
    """The page entry re-expressed in pixels of a ``width`` x ``height`` raster.

    Positions come from ``bbox_norm`` when present (exact across repeated
    re-renders) and from the stored pixel box scaled by ``sx``/``sy`` otherwise
    (files written before page-relative coordinates existed). Both axes scale
    independently. ``image_width``/``image_height`` become the new size; the
    image path and hashes are left for the caller, which knows the new raster.
    """
    out = copy.deepcopy(data)
    source = page_size(out)
    if source is None:
        out["image_width"] = int(width)
        out["image_height"] = int(height)
        return with_page_relative_document(out)
    src_w, src_h = source
    sx, sy = float(width) / src_w, float(height) / src_h
    for key in ("instances", "rejected_proposals"):
        items = out.get(key)
        if not isinstance(items, list):
            continue
        scaled_items = []
        for item in items:
            if not isinstance(item, dict):
                scaled_items.append(item)
                continue
            scaled = scale_item(item, sx, sy)
            norm = item.get(NORM_FIELD)
            if valid_norm(norm):
                scaled["bbox_xyxy"] = box_from_norm(norm, width, height)
                if isinstance(scaled.get("bbox_rotated"), dict):
                    # Keep the oriented box around the exact relative centre.
                    rb = scaled["bbox_rotated"]
                    cx = (norm[0] + norm[2]) / 2.0 * width
                    cy = (norm[1] + norm[3]) / 2.0 * height
                    if abs(sx - sy) <= 1e-9 * max(abs(sx), abs(sy), 1.0):
                        rb["cx"], rb["cy"] = round(cx, _ROUND), round(cy, _ROUND)
            scaled_items.append(scaled)
        out[key] = scaled_items
    out["image_width"] = int(width)
    out["image_height"] = int(height)
    return with_page_relative_document(out)
