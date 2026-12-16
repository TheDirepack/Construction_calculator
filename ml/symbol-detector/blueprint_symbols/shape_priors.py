"""Per-device shape rules for scoring box placement.

Some devices have a known ideal outline before any distortion: a 2x2 troffer
is square, a 2x4 is twice as long as it is wide, a linear trough runs ~4:1,
an exit sign or a dome camera is square. The human asked for exactly these
rules; where no rule is fixed, the ideal is the **mean aspect of the trusted
labels** for that class ("the boxes are all over the place, hopefully the
mean is good enough").

Three uses:

* **scoring** — matched detections are scored on how close the placed box is
  to the ideal shape (``shape_deviation``), next to the usual IoU metrics;
* **review** — the proposal review shows a flag when a drawn box is far from
  the ideal, so grading catches stretched boxes;
* **dimensionally fixed exports** — ``snap_box`` recentres a box onto the
  ideal aspect (centre and area preserved) for the Drive export.

Aspect is width / height, computed from the box in page pixels, before any
distortion or augmentation.
"""
from __future__ import annotations

import json
import math
from pathlib import Path

# Rules the human gave (Dec 14), by symbol family.variant. Values are the
# ideal width/height ratio. A missing entry means "use the learned mean".
# Values are orientation-independent ideals: a ratio of r also accepts 1/r
# (a box and its 90-degree rotation are the same shape), which is what
# ``shape_deviation`` and ``snap_box`` compare against.
FIXED_ASPECTS: dict[str, float] = {
    'luminaire.troffer_2x2': 1.0,      # two by two -> square
    'luminaire.troffer_2x4': 2.0,      # two by four -> 2x one dimension
    'luminaire.linear': 4.0,           # trough -> ~4:1 strip
    'luminaire.exit_sign_single_face': 1.0,
    # Data-corrected (aspect survey, 24 human boxes, IQR 0.81-0.85; the
    # learned mean 0.84 agrees): the double-arrow sign is 0.83, not square.
    'luminaire.exit_sign_single_face_double_arrow': 0.83,
    'luminaire.exit_sign_double_face': 1.0,
    'luminaire.recessed_downlight': 1.0,
    # Orientation-mixed in the labels (38 tall, 5 wide): the invariant is the
    # slenderness 3.76, so either orientation is on-shape.
    'luminaire.pendant': 3.76,
    'junction_box.junction_box': 1.0,
    'sensor.occupancy_sensor_dual_technology': 1.0,
    'security_device.glass_break_detector': 1.0,
    'cctv_device.camera_mini_dome': 1.0,
    'audio_visual_device.speaker': 1.0,
}

# A learned mean is only trusted once at least this many verified boxes
# of the class exist (below that the mean is noise, e.g. one drawing's
# one-off perspective).
LEARNED_MIN_COUNT = 4
# |log(observed / ideal)| beyond this is flagged as off-shape (about 25%).
FLAG_DEVIATION = 0.22


def class_name(family: str, variant: str | None) -> str:
    return f'{family}.{variant or "unspecified"}'


def load_priors(path: str | Path) -> dict:
    """A priors JSON as written by scripts_build_shape_priors.py."""
    data = json.loads(Path(path).read_text(encoding='utf-8'))
    return {'fixed': data.get('fixed') or FIXED_ASPECTS,
            'learned': data.get('learned') or {},
            'counts': data.get('counts') or {}}


def ideal_aspect(name: str, priors: dict | None = None) -> float | None:
    """The ideal width/height ratio for a class, or None when unknown."""
    if priors is None:
        return FIXED_ASPECTS.get(name)
    fixed = priors.get('fixed') or {}
    if name in fixed:
        return float(fixed[name])
    learned = priors.get('learned') or {}
    if name in learned:
        return float(learned[name])
    family = name.split('.')[0]
    if family in learned:                      # family-level fallback
        return float(learned[family])
    return None


def aspect_of(box) -> float | None:
    """Width / height of a box in any unit; None for degenerate boxes."""
    try:
        x0, y0, x1, y1 = (float(v) for v in box)
    except (TypeError, ValueError):
        return None
    w, h = x1 - x0, y1 - y0
    if w <= 0 or h <= 0:
        return None
    return w / h


def _rotation_folded(ratio: float) -> float:
    """max(ratio, 1/ratio): a box and its 90-degree rotation are the same
    shape, so an ideal of 3.76 accepts both 3.76:1 and 1:3.76 boxes."""
    return ratio if ratio >= 1.0 else 1.0 / ratio


def shape_deviation(box, ideal: float) -> float | None:
    """Signed log aspect deviation from the ideal, rotation-folded: 0 is
    on-shape, +0.69 is twice as elongated as the ideal, -0.69 half as
    elongated. None for degenerate boxes."""
    observed = aspect_of(box)
    if observed is None or ideal is None or ideal <= 0:
        return None
    return math.log(_rotation_folded(observed) / _rotation_folded(ideal))


def shape_score(box, ideal: float) -> float | None:
    """1.0 when the box has the ideal shape, falling smoothly to 0."""
    dev = shape_deviation(box, ideal)
    return None if dev is None else math.exp(-abs(dev))


def is_off_shape(box, ideal: float, *, threshold: float = FLAG_DEVIATION) -> bool:
    dev = shape_deviation(box, ideal)
    return dev is not None and abs(dev) > threshold


def snap_box(box, ideal: float) -> list[float]:
    """Recentre the box on the ideal aspect, preserving its centre, area and
    orientation: a wide box stays wide, a tall box stays tall (orientation-
    mixed classes such as pendants keep the way they were drawn).

    The human's mark stays the region of truth ("the box is what's there,
    the shape is a little variable"): snapping only normalises the outline.
    """
    x0, y0, x1, y1 = (float(v) for v in box)
    w, h = max(x1 - x0, 1e-6), max(y1 - y0, 1e-6)
    cx, cy = (x0 + x1) / 2, (y0 + y1) / 2
    folded = _rotation_folded(ideal)
    if w >= h:                                  # wide box: width is the long side
        nw = math.sqrt(w * h * folded)
        nh = nw / folded
    else:                                       # tall box: height is the long side
        nh = math.sqrt(w * h * folded)
        nw = nh / folded
    return [round(cx - nw / 2, 2), round(cy - nh / 2, 2),
            round(cx + nw / 2, 2), round(cy + nh / 2, 2)]


def snap_instance(instance: dict, priors: dict | None = None, *,
                  threshold: float = FLAG_DEVIATION) -> dict | None:
    """A dimensionally fixed copy of an instance, or None when its class has
    no trusted ideal or the box is already close to it."""
    name = class_name(str(instance.get('symbol_family')),
                      instance.get('symbol_variant'))
    ideal = ideal_aspect(name, priors)
    if ideal is None:
        return None
    box = instance.get('bbox_xyxy')
    if not box or not is_off_shape(box, ideal, threshold=threshold):
        return None
    snapped = dict(instance)
    snapped['bbox_xyxy'] = snap_box(box, ideal)
    snapped['shape_snapped_from'] = [round(float(v), 2) for v in box]
    snapped['shape_ideal_aspect'] = ideal
    return snapped
