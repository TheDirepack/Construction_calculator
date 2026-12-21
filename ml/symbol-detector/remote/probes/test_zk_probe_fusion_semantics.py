"""Compare eval-time fusion (decode at the sweep floor) with production fusion."""
from __future__ import annotations

from pathlib import Path

import numpy as np
import torch

CKPT = "/home/max/Projects/blueprint-symbols/work/phase2_v8_r11/runs/phase2_v8_r11/weights/best_real.pt"
ROOT = Path("/home/max/Projects/blueprint-symbols/data/blueprints_and_libraries")


def _holdout_complete_pages():
    import cv2
    from annotator import label_store
    from blueprint_symbols import label_schema
    pages = label_store.labeled_pages(ROOT / "1_blueprints", data_root=ROOT)
    out = []
    for ref in pages["holdout"]:
        raw = label_schema.read_page(ref)
        if raw.get("annotation_completeness_verified") is not True or not raw.get("instances"):
            continue
        ip = Path(str(raw.get("image_path", "")))
        parsed = label_schema.parse_page_ref(ref)
        imgp = ip if ip.is_absolute() else (parsed[0].parent / ip)
        if not imgp.is_file():
            continue
        img = cv2.imread(str(imgp), cv2.IMREAD_COLOR)
        if img is None:
            continue
        out.append((raw, img, imgp))
    return out


def test_fusion_threshold_semantics():
    import cv2
    from ultralytics import YOLO
    from blueprint_symbols import real_page_eval
    from blueprint_symbols.page_detector import LocalPageDetector
    from scripts_export_onnx_detector import export_onnx_detector

    ckpt = CKPT
    yolo = YOLO(ckpt)
    names = {int(k): str(v) for k, v in yolo.names.items()}
    pt = yolo.model.float().eval().cpu()
    pt.fuse()
    pt.model[-1].export = True

    raw, img, imgp = _holdout_complete_pages()[0]
    h, w = img.shape[:2]
    print("page:", imgp.name, (w, h))
    gt = [inst for inst in raw["instances"] if inst.get("symbol_family") != "__unmapped__"]
    print("labelled instances:", len(gt))

    import tempfile
    with tempfile.TemporaryDirectory(dir="/home/max/Projects/blueprint-symbols/work") as td:
        tdp = Path(td)
        cv2.imwrite(str(tdp / "t.png"), img[:512, :512])
        export_onnx_detector(ckpt, output=tdp / "d.onnx", imgsz=512,
                             verify_image=tdp / "t.png")
        det = LocalPageDetector(tdp / "d.onnx")

        # (A) production: decode and merge at the chosen cutoff
        prod, info_a = det.detect_page(img, confidence=0.45, overlap=192)
        # (B) proposed: decode at the sweep floor, drop below the cutoff after fusion
        floor, info_b = det.detect_page(img, confidence=0.10, overlap=192,
                                        min_output_confidence=0.45)
        print("A production decode@0.45:  n =", len(prod), " raw =", info_a["raw_detections"])
        print("B decode@0.10 cut@0.45:    n =", len(floor), " raw =", info_b["raw_detections"])

        def key(d):
            return (d["symbol_family"], tuple(round(v, 1) for v in d["bbox_xyxy"]))
        keys_a = {key(d) for d in prod}
        keys_b = {key(d) for d in floor}
        print("detection sets identical:", keys_a == keys_b)
        print("only in A:", len(keys_a - keys_b), "only in B:", len(keys_b - keys_a))
        by_a = {key(d): d for d in prod}
        by_b = {key(d): d for d in floor}
        diffs_box = diffs_conf = 0.0
        for k in keys_a & keys_b:
            diffs_box = max(diffs_box, float(np.abs(
                np.array(by_a[k]["bbox_xyxy"]) - np.array(by_b[k]["bbox_xyxy"])).max()))
            diffs_conf = max(diffs_conf, abs(by_a[k]["confidence"] - by_b[k]["confidence"]))
        print("max box diff:", diffs_box, "max conf diff:", diffs_conf)
        sup_a = sum(d["supporting_detections"] for d in prod)
        sup_b = sum(d["supporting_detections"] for d in floor)
        print("total supporting detections A:", sup_a, "B:", sup_b)

        # (C) what real_page_eval does: decode + merge at the sweep floor, sweep after
        eval_dets, n_tiles = real_page_eval.predict_full_page_torch(
            pt, img, names=names, imgsz=512, overlap=192, confidence=0.10,
            batch_size=4, device=torch.device("cpu"), max_raw=None)
        print("C real_page_eval @0.10 merged: n =", len(eval_dets))
        print("C after filtering score>=0.45:", sum(1 for d in eval_dets if d["confidence"] >= 0.45))