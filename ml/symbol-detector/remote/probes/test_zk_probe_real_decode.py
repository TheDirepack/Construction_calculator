"""Real-page decode sanity + ONNX/PyTorch parity for the real Phase-2 checkpoint."""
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


def test_real_page_tile_decode_and_parity():
    import cv2
    from ultralytics import YOLO
    from ultralytics.utils.nms import non_max_suppression
    from blueprint_symbols import real_page_eval
    from blueprint_symbols.page_detector import (
        LocalPageDetector, decode_onnx_tile_outputs, is_blank_tile,
    )
    from scripts_export_onnx_detector import export_onnx_detector

    ckpt = CKPT
    yolo = YOLO(ckpt)
    names = {int(k): str(v) for k, v in yolo.names.items()}
    pt = yolo.model.float().eval().cpu()
    pt.fuse()
    pt.model[-1].export = True

    candidates = _holdout_complete_pages()
    print("complete holdout pages:", len(candidates))
    assert candidates
    raw, img, img_path = candidates[0]
    h, w = img.shape[:2]
    print("page:", img_path.name, "size:", (w, h),
          "instances:", len(raw.get("instances") or []))
    boxes = [inst["bbox_xyxy"] for inst in raw["instances"]
             if inst.get("symbol_family") != "__unmapped__"]
    print("first instance box:", [round(float(v), 1) for v in boxes[0]],
          "class:", raw["instances"][0].get("symbol_family"))

    cx = int(round(0.5 * (float(boxes[0][0]) + float(boxes[0][2]))))
    cy = int(round(0.5 * (float(boxes[0][1]) + float(boxes[0][3]))))
    x0 = max(0, min(max(0, w - 512), cx - 256))
    y0 = max(0, min(max(0, h - 512), cy - 256))
    tile = img[y0:y0 + 512, x0:x0 + 512]
    if tile.shape[0] != 512 or tile.shape[1] != 512:
        pad = np.full((512, 512, 3), 255, np.uint8)
        pad[:tile.shape[0], :tile.shape[1]] = tile
        tile = pad
    arr = np.ascontiguousarray(
        tile[:, :, ::-1].astype(np.float32).transpose(2, 0, 1)[None] / 255.0)
    with torch.inference_mode():
        out = pt(torch.from_numpy(arr))
    pred = out[0] if isinstance(out, (tuple, list)) else out
    print("pt eval out:", tuple(pred.shape), "(batch, 4+nc, anchors)")
    dets = decode_onnx_tile_outputs(pred[0].numpy(), confidence=0.05,
                                    output_layout="xywh_cls_probs")
    print("decoded @0.05:", len(dets))
    for box, cls, score in dets[:8]:
        print("   ", [round(float(v), 1) for v in box], names[int(cls)], round(float(score), 4))
    for box, cls, score in dets:
        assert np.isfinite(box).all()
        assert -32.0 <= box[0] < box[2] <= 545.0, box
        assert -32.0 <= box[1] < box[3] <= 545.0, box
        assert box[2] - box[0] > 0.0 and box[3] - box[1] > 0.0, box
    print("all decoded boxes finite, near-tile, positive size: yes")
    # IoU of the strongest detection with the labelled instance in this tile
    if dets:
        b = dets[0][0]
        gt = [float(boxes[0][0]) - x0, float(boxes[0][1]) - y0,
              float(boxes[0][2]) - x0, float(boxes[0][3]) - y0]
        ix0, iy0 = max(b[0], gt[0]), max(b[1], gt[1])
        ix1, iy1 = min(b[2], gt[2]), min(b[3], gt[3])
        inter = max(0.0, ix1 - ix0) * max(0.0, iy1 - iy0)
        a1 = (b[2] - b[0]) * (b[3] - b[1])
        a2 = (gt[2] - gt[0]) * (gt[3] - gt[1])
        print("IoU(top det, first labelled instance):", inter / max(1e-9, a1 + a2 - inter))

    ref = non_max_suppression(pred, conf_thres=0.05, iou_thres=0.70, max_det=300)[0]
    print("ultralytics non_max_suppression @0.05/iou0.70:", len(ref))
    if len(ref):
        print("   ultralytics top-3 (xyxy, conf, cls):")
        for row in ref[:3]:
            print("   ", [round(float(v), 1) for v in row[:4]],
                  round(float(row[4]), 4), names.get(int(row[5]), str(int(row[5]))))

    # candidate counts before NMS in both implementations
    cand_mask = pred[0].numpy()[4:].max(0) > 0.05
    print("anchors over 0.05 (max-class prob):", int(cand_mask.sum()), "of", pred.shape[2])
    dets_big = decode_onnx_tile_outputs(pred[0].numpy(), confidence=0.05,
                                        output_layout="xywh_cls_probs", max_det=10 ** 9)
    print("our decode count (max_det=inf):", len(dets_big))
    ref_big = non_max_suppression(pred, conf_thres=0.05, iou_thres=0.70,
                                  max_det=10 ** 9)[0]
    print("ultralytics NMS count (max_det=inf):", len(ref_big))
    from collections import Counter
    print("our per-class counts:", Counter(names[int(c)] for _, c, _ in dets_big).most_common(6))
    print("ult  per-class counts:", Counter(names.get(int(r[5]), str(int(r[5]))) for r in ref_big).most_common(6))
    ours_top = {(round(float(b[0]), 1), round(float(b[1]), 1), round(float(b[2]), 1),
                 round(float(b[3]), 1), int(c)) for b, c, _ in dets_big}
    ult_top = {(round(float(r[0]), 1), round(float(r[1]), 1), round(float(r[2]), 1),
                round(float(r[3]), 1), int(r[5])) for r in ref_big}
    print("our∩ultralytics boxes:", len(ours_top & ult_top), "| ours only:",
          len(ours_top - ult_top), "| ult only:", len(ult_top - ours_top))
    for box, c, s in dets_big[:3]:
        pass
    print("ours top-3 scores:", [round(float(s), 4) for _, _, s in dets_big[:3]])
    print("ult  top-3 scores:", [round(float(r[4]), 4) for r in ref_big[:3]])

    with torch.inference_mode():
        batch = np.ascontiguousarray(np.stack([arr[0], arr[0]], axis=0), dtype=np.float32)
        out2 = pt(torch.from_numpy(batch))
    pred2 = out2[0] if isinstance(out2, (tuple, list)) else out2
    print("batch=2 vs 1 pt diff:", float((pred2[1] - pred[0]).abs().max()))

    import tempfile
    with tempfile.TemporaryDirectory(dir="/home/max/Projects/blueprint-symbols/work") as td:
        tdp = Path(td)
        vimg = tdp / "tile.png"
        cv2.imwrite(str(vimg), tile)
        report = export_onnx_detector(ckpt, output=tdp / "d.onnx", imgsz=512,
                                      verify_image=vimg)
        print("export report:", {k: report[k] for k in
                                 ("output_layout", "output_shape", "parity_max_abs_diff",
                                  "recommended_confidence", "epoch")})
        import onnxruntime as ort
        sess = ort.InferenceSession(str(tdp / "d.onnx"), providers=["CPUExecutionProvider"])
        ort_b1 = sess.run(["output0"], {"images": arr})[0]
        ort_b2 = sess.run(["output0"], {"images": batch})[0]
        print("onnx batch=1 vs pt max abs diff:", float(np.abs(ort_b1 - pred[0].numpy()).max()))
        print("onnx batch=2 vs pt max abs diff:", float(np.abs(ort_b2 - pred2.numpy()).max()))
        print("onnx batch=2 elem0 vs batch=1 diff:", float(np.abs(ort_b2[0] - ort_b1[0]).max()))
        print("onnx outputs finite:", bool(np.isfinite(ort_b1).all()), "(batch 1)")

        detector = LocalPageDetector(tdp / "d.onnx")
        onnx_dets, info = detector.detect_page(img, confidence=0.25, overlap=192)
        print("LocalPageDetector @0.25:", len(onnx_dets), "tiles:", info["tiles"],
              "raw:", info["raw_detections"], "skipped blank:", info["skipped_blank_tiles"])
        for d in onnx_dets[:6]:
            print("   ", [round(float(v), 1) for v in d["bbox_xyxy"]], d["symbol_family"],
                  round(float(d["confidence"]), 4), "tiles:", d["supporting_detections"])

        pt_dets, n_tiles = real_page_eval.predict_full_page_torch(
            pt, img, names=names, imgsz=512, overlap=192, confidence=0.25,
            batch_size=4, device=torch.device("cpu"), max_raw=None)
        print("predict_full_page_torch @0.25:", len(pt_dets), "tiles:", n_tiles)
        for d in pt_dets[:6]:
            print("   ", [round(float(v), 1) for v in d["bbox_xyxy"]], d["symbol_family"],
                  round(float(d["confidence"]), 4), "tiles:", d["supporting_detections"])
        names_same = [d["symbol_family"] for d in onnx_dets] == [d["symbol_family"] for d in pt_dets]
        print("same class sequence:", names_same)
        max_box = max((float(np.abs(np.array(o["bbox_xyxy"]) - np.array(p["bbox_xyxy"])).max())
                       for o, p in zip(onnx_dets, pt_dets)), default=0.0)
        max_conf = max((abs(float(o["confidence"]) - float(p["confidence"]))
                        for o, p in zip(onnx_dets, pt_dets)), default=0.0)
        print("full-page parity: max box diff", max_box, "max conf diff", max_conf)