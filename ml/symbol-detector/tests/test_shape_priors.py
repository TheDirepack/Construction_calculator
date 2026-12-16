"""Shape-prior math: rotation-independent deviation and orientation-preserving snap."""
from __future__ import annotations

import math

from blueprint_symbols.shape_priors import (
    aspect_of, ideal_aspect, shape_deviation, shape_score, snap_box,
)


def test_deviation_is_rotation_independent():
    # a 2x4 drawn either way up costs nothing; a square on a 2x4 costs log(.5)^2
    assert shape_deviation([0, 0, 200, 100], 2.0) == 0.0
    assert shape_deviation([0, 0, 100, 200], 2.0) == 0.0
    assert math.isclose(shape_deviation([0, 0, 100, 100], 2.0), math.log(0.5))
    assert math.isclose(shape_deviation([0, 0, 130, 100], 2.0), math.log(1.3 / 2.0))
    # the pendant ideal is a slenderness: tall and wide pendants cost the same
    assert shape_deviation([0, 0, 100, 50], 3.76) == shape_deviation([0, 0, 50, 100], 3.76)
    assert shape_deviation([0, 0, 100, 100], 3.76) < shape_deviation([0, 0, 100, 50], 3.76)
    assert shape_score([0, 0, 200, 100], 2.0) == 1.0


def test_snap_keeps_orientation_centre_and_area():
    for box, ideal in (([0, 0, 50, 100], 3.76), ([0, 0, 100, 50], 3.76),
                       ([0, 0, 100, 100], 2.0), ([0, 0, 130, 100], 2.0),
                       ([0, 0, 300, 200], 2.0), ([0, 0, 200, 300], 2.0)):
        snapped = snap_box(box, ideal)
        assert aspect_of(snapped) is not None
        assert math.isclose(snapped[0] + snapped[2], box[0] + box[2], abs_tol=0.05)
        assert math.isclose(snapped[1] + snapped[3], box[1] + box[3], abs_tol=0.05)
        area_before = (box[2] - box[0]) * (box[3] - box[1])
        area_after = (snapped[2] - snapped[0]) * (snapped[3] - snapped[1])
        assert math.isclose(area_after, area_before, rel_tol=0.02)
        # the folded aspect matches the folded ideal either way up
        folded = max(aspect_of(snapped), 1 / aspect_of(snapped))
        assert math.isclose(folded, max(ideal, 1 / ideal), rel_tol=0.02)


def test_data_corrected_rules_survive_the_survey():
    assert ideal_aspect('luminaire.troffer_2x2') == 1.0
    assert ideal_aspect('luminaire.troffer_2x4') == 2.0
    # 24 human boxes, IQR 0.81-0.85: the double-arrow sign is 0.83, not square
    assert ideal_aspect('luminaire.exit_sign_single_face_double_arrow') == 0.83
    assert ideal_aspect('luminaire.pendant') == 3.76