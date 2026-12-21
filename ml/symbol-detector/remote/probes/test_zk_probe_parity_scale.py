"""Characterise ONNX-vs-PyTorch parity error structure for the real checkpoint."""
from __future__ import annotations

from pathlib import Path

import numpy as np
import torch

CKPT = "/home/max/Projects/blueprint-symbols/work/phase2_v8_r11/runs/phase2_v8_r11/weights/best_real.pt"
ROOT = Path("/home/max/Projects/blueprint-symbols/data/blueprints_and_libraries")


def _real_tiles(n: int = 4):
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


def test_parity_structure():
    import cv2
    from ultralytics import YOLO
    import onnxruntime as ort
    from scripts_export_onnx_detector import export_onnx_detector

    ckpt = CKPT
    yolo = YOLO(ckpt)
    pt = yolo.model.float().eval().cpu()
    pt.fuse()
    pt.model[-1].export = True
    names = {int(k): str(v) for k, v in yolo.names.items()}

    pages = _real_tiles(4)
    raw, img, imgp = pages[0]
    h, w = img.shape[:2]
    boxes = [inst["bbox_xyxy"] for inst in raw["instances"]]
    cx = int(round(0.5 * (float(boxes[0][0]) + float(boxes[0][2]))))
    cy = int(round(0.5 * (float(boxes[0][1]) + float(boxes[0][3]))))
    offsets = []
    for dy in (0, 256, 512, 1024):
        for dx in (0, 256, 512):
            ox = max(0, min(max(0, w - 512), cx - 256 + dx))
            oy = max(0, min(max(0, h - 512), cy - 256 + dy))
            offsets.append((ox, oy))
    tiles = []
    for ox, oy in offsets[:4]:
        patch = img[oy:oy + 512, ox:ox + 512]
        if patch.shape[0] != 512 or patch.shape[1] != 512:
            pad = np.full((512, 512, 3), 255, np.uint8)
            pad[:patch.shape[0], :patch.shape[1]] = patch
            patch = pad
        tiles.append(patch)

    import tempfile
    with tempfile.TemporaryDirectory(dir="/home/max/Projects/blueprint-symbols/work") as td:
        tdp = Path(td)
        cv2.imwrite(str(tdp / "t.png"), tiles[0])
        try:
            report = export_onnx_detector(ckpt, output=tdp / "d.onnx", imgsz=512,
                                          verify_image=tdp / "t.png")
            print("export OK:", {k: report[k] for k in ("output_layout", "parity_max_abs_diff")})
        except RuntimeError as exc:
            print("export FAILED with the current gate:", exc)
            # export manually without the gate to measure the error structure
            yolo2 = YOLO(ckpt)
            m = yolo2.model.float().eval().cpu()
            m.fuse()
            m.model[-1].export = True

            class W(torch.nn.Module):
                def __init__(self, inner):
                    super().__init__()
                    self.inner = inner

                def forward(self, x):
                    out = self.inner(x)
                    return out[0] if isinstance(out, (tuple, list)) else out
            wrapper = W(m).eval().cpu()
            torch.onnx.export(wrapper, torch.zeros(1, 3, 512, 512), str(tdp / "raw.onnx"),
                              input_names=["images"], output_names=["output0"],
                              dynamic_axes={"images": {0: "batch"}, "output0": {0: "batch"}},
                              opset_version=17, dynamo=False)
            sess = ort.InferenceSession(str(tdp / "raw.onnx"), providers=["CPUExecutionProvider"])
            for bs in (1, 2, 4):
                batch_np = np.ascontiguousarray(np.stack(
                    [t[:, :, ::-1].astype(np.float32).transpose(2, 0, 1) / 255.0
                     for t in tiles[:bs]], axis=0), dtype=np.float32)
                with torch.no_grad():
                    raw_pt = wrapper(torch.from_numpy(batch_np)).numpy()
                raw_ort = sess.run(["output0"], {"images": batch_np})[0]
                d = np.abs(raw_pt - raw_ort)
                nc = raw_pt.shape[1] - 4
                print(f"batch={bs}: shape={raw_pt.shape} | max abs={d.max():.6g} "
                      f"| box rows max abs={d[:, :4].max():.6g} "
                      f"| cls rows max abs={d[:, 4:].max():.6g} "
                      f"| max |pt|={np.abs(raw_pt).max():.6g} "
                      f"| rel (box)={d[:, :4].max() / max(1e-9, np.abs(raw_pt[:, :4]).max()):.3g}")
                # elementwise pass rate for plausible tolerances
                for atol, rtol in ((1e-3, 0.0), (1e-3, 1e-4), (2e-3, 5e-4), (5e-3, 1e-3)):
                    ok = d <= atol + rtol * np.abs(raw_pt)
                    print(f"    atol={atol} rtol={rtol}: pass rate {ok.mean()*100:.6f}%"
                          f" worst ratio {float((d / (atol + rtol * np.abs(raw_pt))).max()):.4f}")
            return

        sess = ort.InferenceSession(str(tdp / "d.onnx"), providers=["CPUExecutionProvider"])
        print("sidecar:", json.loads((tdp / "d.onnx.json").read_text()).get("parity_max_abs_diff"))


import json  # noqa: E402