"""Model-drawn Drive boxes train as positives only, and never score the model."""
from __future__ import annotations

from collections import Counter
import hashlib
import json

import numpy as np

import scripts_import_drive_reviews as drive
from blueprint_symbols.dataset_manifest import MODEL_REVIEW, training_target, trusted_training_instance
from blueprint_symbols.label_schema import PageFingerprints, page_fingerprint, pending_instance


def _snapshot(tmp_path, files: dict[str, tuple[str, list[dict]]]):
    listing = []
    for name, (day, devices) in files.items():
        raw = json.dumps({"source_file": "inputs/1_blueprints/a.pdf", "source_pdf_sha256": "f" * 64,
                          "render_dpi": 150, "devices": devices}).encode()
        md5 = hashlib.md5(raw).hexdigest()
        path = tmp_path / "review" / md5 / "review" / name
        path.parent.mkdir(parents=True)
        path.write_bytes(raw)
        listing.append({"Path": f"review/{name}", "ModTime": f"{day}T10:00:00Z", "Hashes": {"md5": md5}})
    (tmp_path / "drive-listing.json").write_text(json.dumps(listing))
    return tmp_path


def test_only_chosen_days_and_known_devices_are_collected(tmp_path):
    duplex = {"device_type": "receptacle", "subtype": "duplex", "pdf_page": 2, "box_px_tl": [1, 2, 30, 40]}
    panel = {**duplex, "device_type": "panelboard", "subtype": "panelboard"}
    unknown = {**duplex, "device_type": "zzz", "subtype": "qqq"}
    stats = Counter()
    found = drive.collect(_snapshot(tmp_path, {
        "good.json": ("2026-12-06", [duplex, panel, unknown]), "bad.json": ("2026-12-03", [duplex])}),
        ["2026-12-01", "2026-12-05:2026-12-10"], stats)
    (pages,) = found.values()
    assert [b[0] for b in pages[2]] == [("receptacle", "duplex")]
    assert stats["boxes_other_days"] == stats["boxes_panelboard"] == stats["boxes_unknown_device"] == 1


def test_boxes_on_empty_paper_repeats_and_outside_boxes_are_dropped():
    image = np.full((400, 400, 3), 255, np.uint8)
    image[100:130, 100:130] = 0
    image[300:400, 300:400] = 90            # flat grey shading is not a symbol either
    box = lambda *c: (("receptacle", "duplex"), list(c), 72, 10**9, "m")
    stats = Counter()
    kept = drive.page_instances(image, 1.0, (400, 400), [
        box(95, 95, 135, 135), box(96, 96, 136, 136), box(200, 200, 240, 240),
        box(320, 320, 360, 360), box(380, 10, 420, 50)], stats)
    assert [k["bbox_xyxy"] for k in kept] == [[95, 95, 135, 135]]
    assert stats == {"boxes_repeated": 1, "boxes_on_empty_paper": 2, "boxes_outside_page": 1}


def test_model_boxes_are_training_targets_but_never_trusted_truth():
    box = pending_instance("a", "receptacle", "duplex", [1, 2, 3, 4], review_source="model",
                           source={"kind": MODEL_REVIEW, "not_ground_truth": True})
    assert training_target(box) and not trusted_training_instance(box)
    other = pending_instance("b", "receptacle", "duplex", [1, 2, 3, 4], review_source="sam3")
    assert not training_target(other)       # ordinary proposals still never train
    assert not training_target({**box, "review_status": "rejected"})


def test_fingerprint_lookup_does_not_remember_the_probe():
    rng = np.random.default_rng(0)
    page, other = (rng.integers(0, 255, (300, 300, 3), np.uint8) for _ in range(2))
    seen = PageFingerprints()
    assert seen.match(page_fingerprint(page)) is None
    seen.name_last("page")
    assert seen.contains(page_fingerprint(page))
    assert not seen.contains(page_fingerprint(other))
    assert not seen.contains(page_fingerprint(other))
