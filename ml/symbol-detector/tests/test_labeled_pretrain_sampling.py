"""Pretraining samples labelled pages and labelled areas more often, with the
labelled device at a uniformly random place in the crop."""
from __future__ import annotations

import json

import numpy as np
import pytest

fitz = pytest.importorskip("fitz")
pytest.importorskip("torch")

import scripts_pretrain_ssl
from blueprint_symbols.pdf_crop import PdfCropSampler
from blueprint_symbols.ssl_pretrain import BlueprintSSLDataset
from scripts_pretrain_ssl import build_pretrain_manifests

WIDTH, HEIGHT = 2592, 1728


def make_pdf(path, pages=3):
    path.parent.mkdir(parents=True, exist_ok=True)
    doc = fitz.open()
    for i in range(pages):
        page = doc.new_page(width=WIDTH, height=HEIGHT)
        page.draw_rect(fitz.Rect(40, 40, WIDTH - 40, HEIGHT - 40), width=2)
        page.insert_text((100, 100 + i), f"{path.stem} sheet {i}")
    doc.save(path)


def label(folder, name, page, *, scale=2.0, box=(1000, 800, 1012, 812), **instance):
    folder.mkdir(exist_ok=True)
    path = folder / f"{name}_{page}.json"
    path.write_text(json.dumps({
        "source_group_verified": True, "project_family_id": "label_group", "document_id": f"{name}.pdf",
        "page_index": page, "image_path": "not_needed.png",
        "image_width": int(WIDTH * scale), "image_height": int(HEIGHT * scale),
        "instances": [{"bbox_xyxy": [v * scale for v in box], **instance}],
    }))
    return path


def test_unreviewed_boxes_on_a_training_pdf_make_a_labelled_page(tmp_path):
    for i in range(12):
        make_pdf(tmp_path / "1_blueprints" / f"job{i}.pdf")
    make_pdf(tmp_path / "1_blueprints" / "evaluation" / "held.pdf")
    labels = [label(tmp_path / "labels", f"job{i}", 1, uncertain=True, review_status="unreviewed")
              for i in range(12)]
    labels.append(label(tmp_path / "labels", "held", 1))
    labels.append(label(tmp_path / "labels", "gone", 1))
    train, val, audit = build_pretrain_manifests(tmp_path, tmp_path / "work", labeled_annotations=labels)
    used = [(gid, e) for m in (train, val) for gid, es in
            m["buckets"].get("labeled_devices", {"groups": {}})["groups"].items() for e in es]
    assert len(used) == 12
    for gid, entry in used:
        assert entry["pdf_page_index"] == 1 and entry["project_family_id"] == gid
        assert entry["boxes_pt"] == [[1000, 800, 1012, 812]]         # image pixels -> page points
    assert audit["excluded_counts"]["labeled_evaluation_source"] == 1
    assert audit["excluded_counts"]["labeled_not_a_training_drawing"] == 1


def test_human_labels_win_and_held_out_test_pages_stay_out(tmp_path, monkeypatch):
    from types import SimpleNamespace
    from annotator import label_store
    for i in range(3):
        make_pdf(tmp_path / "1_blueprints" / f"job{i}.pdf")
    human = label(tmp_path / "human", "job0", 1, box=(500, 500, 520, 520))
    monkeypatch.setattr(label_store, "labeled_pages",
                        lambda store, data_root=None: {"train": [human], "holdout": ["ref"], "evaluation": []})
    monkeypatch.setattr(label_store, "page_source", lambda ref: (SimpleNamespace(source="x/job1.pdf"), 2))
    model = [label(tmp_path / "model", f"job{i}", 1) for i in range(3)]
    train, val, audit = build_pretrain_manifests(
        tmp_path, tmp_path / "work", labeled_annotations=model, label_stores=[tmp_path])
    boxes = {e["source_pdf"].rsplit("/")[-1]: e["boxes_pt"] for m in (train, val)
             for es in m["buckets"].get("labeled_devices", {"groups": {}})["groups"].values() for e in es}
    assert boxes == {"job0.pdf": [[500, 500, 520, 520]], "job2.pdf": [[1000, 800, 1012, 812]]}
    assert audit["excluded_counts"]["labeled_page_repeated"] == 1
    assert audit["excluded_counts"]["labeled_held_out_test_page"] == 1


def test_labels_that_are_all_rejected_stop_the_run(tmp_path):
    make_pdf(tmp_path / "1_blueprints" / "job.pdf")
    with pytest.raises(ValueError, match="none of the 1 labelled pages is usable"):
        build_pretrain_manifests(tmp_path, tmp_path / "work",
                                 labeled_annotations=[label(tmp_path / "labels", "gone", 1)])


def test_every_labelled_device_is_spread_evenly_over_the_crop(tmp_path, monkeypatch):
    """Not only the picked device: its neighbours in a cluster, and devices at
    the page edge, are as likely in any cell of the crop as in any other."""
    pdf = tmp_path / "job.pdf"
    make_pdf(pdf)
    rng = np.random.default_rng(4)
    starts = np.concatenate([
        rng.uniform((1000, 800), (1200, 1000), (25, 2)),          # a dense cluster
        rng.uniform((0, 0), (40, HEIGHT - 20), (10, 2)),          # along the left page edge
        rng.uniform((0, 0), (WIDTH - 20, HEIGHT - 20), (15, 2)),  # scattered
    ])
    entry = {"image_path": str(pdf), "source_pdf": str(pdf), "pdf_page_index": 1,
             "boxes_pt": [[x, y, x + 12, y + 12] for x, y in starts.tolist()]}
    monkeypatch.setattr(PdfCropSampler, "_render_square",
                        lambda self, *a: np.full((a[-1], a[-1], 3), 255, np.uint8))
    sampler, heat = PdfCropSampler(), np.zeros((512, 512))
    edge = np.zeros((512, 512))                                   # one device on the page edge by itself
    for seed in range(12000):
        _, meta = sampler.sample_device(entry, 512, np.random.default_rng(seed))
        assert meta["device_boxes_px"]
        x, y = meta["clip_rect_pt"][:2]
        scale = meta["effective_dpi"] / 72
        for x0, y0, x1, y1 in np.clip(np.round(meta["device_boxes_px"]), 0, 512).astype(int):
            heat[y0:y1, x0:x1] += 1
        x0, y0 = np.clip(np.round((starts[25:35] - (x, y)) * scale), 0, 512).astype(int).T
        x1, y1 = np.clip(np.round((starts[25:35] + 12 - (x, y)) * scale), 0, 512).astype(int).T
        for box in zip(y0, y1, x0, x1):
            edge[box[0]:box[1], box[2]:box[3]] += 1
    for counts, tolerance in ((heat, .12), (edge, .20)):
        cells = counts.reshape(4, 128, 4, 128).sum(axis=(1, 3))
        assert np.abs(cells / cells.mean() - 1).max() < tolerance, (cells / cells.mean()).round(2)
    rim = np.ones((512, 512), bool)
    rim[16:-16, 16:-16] = False
    assert heat[rim].mean() == pytest.approx(heat.mean(), rel=.12)          # right up to the border


@pytest.mark.parametrize("corner", [(3, 3), (WIDTH - 15, 3), (3, HEIGHT - 15), (WIDTH - 15, HEIGHT - 15)])
def test_reported_position_matches_the_pixels_at_the_page_edge(tmp_path, corner):
    pdf, (x, y) = tmp_path / "job.pdf", corner
    doc = fitz.open()
    doc.new_page(width=WIDTH, height=HEIGHT).draw_rect(fitz.Rect(x, y, x + 12, y + 12), fill=(0, 0, 0), width=0)
    doc.save(pdf)
    entry = {"image_path": str(pdf), "source_pdf": str(pdf), "pdf_page_index": 0,
             "boxes_pt": [[x, y, x + 12, y + 12]]}
    sampler, checked = PdfCropSampler(), 0
    for seed in range(40):
        crop, meta = sampler.sample_device(entry, 256, np.random.default_rng(seed))
        assert crop.shape == (256, 256, 3)
        x0, y0, x1, y1 = meta["device_boxes_px"][0]
        cx, cy, half = (x0 + x1) / 2, (y0 + y1) / 2, (x1 - x0) / 2
        if min(cx, cy) > half + 2 and max(cx, cy) < 254 - half:        # whole device visible
            ys, xs = np.nonzero(crop[..., 0] < 128)
            assert abs(xs.mean() - cx) < 2 and abs(ys.mean() - cy) < 2
            checked += 1
    assert checked > 5


def test_views_of_one_page_never_repeat_a_device_position(tmp_path):
    pdf = tmp_path / "job.pdf"
    make_pdf(pdf)
    page = {"image_path": str(pdf), "source_pdf": str(pdf), "pdf_page_index": 0}
    manifest = {"buckets": {
        "labeled_devices": {"weight": .3, "groups": {"job": [{**page, "boxes_pt": [[1000, 800, 1012, 812]]}]}},
        "real_pdf_pages": {"weight": .7, "groups": {"job": [{**page, "pdf_page_index": i} for i in range(3)]}},
    }}
    dataset = BlueprintSSLDataset(manifest, size=96, items_per_epoch=400, max_symbols=0, clean_fraction=1.,
                                  crop_bank_size=1, fresh_crop_probability=0., labeled_focus_probability=.65,
                                  return_metadata=True)
    metas = []
    for epoch in (0, 1):
        dataset.set_epoch(epoch)
        metas += [dataset[i][3] for i in range(len(dataset))]
    labeled = [m["pdf_crop"] for m in metas if m["bucket"] == "labeled_devices"]
    focused = [tuple(m["device_boxes_px"][0]) for m in labeled if m["placement"] == "labeled_device"]
    assert .2 < len(labeled) / len(metas) < .4
    assert .5 < len(focused) / len(labeled) < .8
    assert len(set(focused)) == len(focused)


def test_labelled_share_is_the_declared_thirty_percent():
    others = .80 + .12 + .08 + .15 + .18 + .12 + .10 + .06
    weight = scripts_pretrain_ssl.LABELED_WEIGHT
    assert weight / (weight + others) == pytest.approx(.30, abs=.002)


def test_every_page_is_used_before_any_repeats_across_epochs():
    def dataset():
        return BlueprintSSLDataset(
            {"buckets": {"pdf": {"weight": 1., "page_share": .5, "groups": {
                f"job{n}": [f"{n}/{i}.png" for i in range(n)] for n in (5, 40, 200)}}}},
            items_per_epoch=60, crop_reuse_views=1)
    running, order = dataset(), {}
    for epoch in range(12):
        running.set_epoch(epoch)
        for _, group, page, _ in running._source_plan.tolist():
            order.setdefault(group, []).append(page)
    for group, pages in order.items():
        size = len(running.bucket_groups["pdf"][group])
        for start in range(0, len(pages), size):
            part = pages[start:start + size]
            assert len(set(part)) == len(part)
    resumed = dataset()                       # a recycled worker or resumed run joins at the same place
    resumed.set_epoch(11)
    assert np.array_equal(resumed._source_plan, running._source_plan)
