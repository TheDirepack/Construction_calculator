"""Ground-truth probe: architecture, head layout, ONNX graph, decode semantics."""
from __future__ import annotations

import numpy as np
import torch


def test_probe_synthetic_arch(tmp_path):
    from blueprint_symbols.partial_yolo import PartialDetectionModel
    torch.manual_seed(0)
    model = PartialDetectionModel("yolo26n-p2.yaml", nc=3, verbose=False)
    detect = model.model[-1]
    print("=== synthetic yolo26n-p2.yaml nc=3 ===")
    print("model.end2end:", getattr(model, "end2end", "<absent>"))
    print("detect.end2end:", getattr(detect, "end2end", "<absent>"))
    print("detect type:", type(detect).__name__)
    print("detect.nl:", detect.nl, "nc:", detect.nc, "reg_max:", detect.reg_max)
    print("one2one_cv2 present:", getattr(detect, "one2one_cv2", None) is not None)
    print("one2one_cv3 present:", getattr(detect, "one2one_cv3", None) is not None)
    print("cv2 modules:", len(detect.cv2), "cv3 modules:", len(detect.cv3))
    print("stride:", model.stride.tolist())
    print("head attrs:", [a for a in dir(detect) if not a.startswith('_') and 'one2one' in a])
    print("has dynamic_heads:", getattr(detect, "dynamic_heads", "<absent>"))
    print("max_det:", getattr(detect, "max_det", "<absent>"))
    model.eval()
    with torch.no_grad():
        out = model(torch.zeros(1, 3, 512, 512))
    if isinstance(out, (tuple, list)):
        out = out[0]
    print("eval out shape:", tuple(out.shape), "dtype:", out.dtype)
    per = out[0]
    print("rows (4+nc=?):", per.shape[0], "cols (anchors):", per.shape[1])
    print("box rows min/max:", per[:4].min().item(), per[:4].max().item())
    print("cls row sample (first 8):", per[4:, 0][:8].tolist())


def test_probe_real_checkpoint():
    from ultralytics import YOLO
    ckpt = "/home/max/Projects/blueprint-symbols/work/phase2_v8_r11/runs/phase2_v8_r11/weights/best_real.pt"
    yolo = YOLO(ckpt)
    model = yolo.model
    detect = model.model[-1]
    print("=== real best_real.pt ===")
    print("model.end2end:", getattr(model, "end2end", "<absent>"))
    print("detect.end2end:", getattr(detect, "end2end", "<absent>"))
    print("nc:", detect.nc, "reg_max:", detect.reg_max, "nl:", detect.nl)
    print("one2one_cv2:", getattr(detect, "one2one_cv2", None) is not None,
          "one2one_cv3:", getattr(detect, "one2one_cv3", None) is not None)
    print("stride:", model.stride.tolist())
    print("names count:", len(yolo.names), "first 3:", list(yolo.names.items())[:3])
    print("model.args:", getattr(model, "args", None))
    model.eval()
    with torch.no_grad():
        out = model(torch.zeros(1, 3, 512, 512))
    if isinstance(out, (tuple, list)):
        out = out[0]
    print("eval out shape:", tuple(out.shape))
    model.fuse()
    detect.export = True
    with torch.no_grad():
        out2 = model(torch.zeros(1, 3, 512, 512))
    if isinstance(out2, (tuple, list)):
        out2 = out2[0]
    print("fused+export out shape:", tuple(out2.shape))
    same = torch.equal(out, out2)
    diff = float((out - out2).abs().max())
    print("fused+export identical to eval:", same, "max abs diff:", diff)


def test_probe_onnx_graph(tmp_path):
    import sys
    sys.path.insert(0, "/home/max/Projects/blueprint-symbols")
    from scripts_export_onnx_detector import export_onnx_detector
    ckpt = "/home/max/Projects/blueprint-symbols/work/phase2_v8_r11/runs/phase2_v8_r11/weights/best_real.pt"
    from PIL import Image
    rng = np.random.default_rng(1)
    arr = np.full((512, 512, 3), 248, np.uint8)
    arr[100:400:8] = 40
    arr[:, 100:400:8] = 40
    Image.fromarray(arr).save(str(tmp_path / "tile.png"))
    out = export_onnx_detector(
        ckpt, output=tmp_path / "probe.onnx", imgsz=512,
        verify_image=tmp_path / "tile.png")
    import json
    print("=== export report ===")
    print(json.dumps(out, indent=2))
    import onnx
    from onnx import numpy_helper
    m = onnx.load(str(tmp_path / "probe.onnx"))
    print("onnx ir:", m.ir_version, "opset:", [(o.domain, o.version) for o in m.opset_import])
    print("inputs:", [(i.name, [d.dim_value or d.dim_param for d in i.type.tensor_type.shape.dim]) for i in m.graph.input])
    print("outputs:", [(o.name, [d.dim_value or d.dim_param for d in o.type.tensor_type.shape.dim]) for o in m.graph.output])
    ops = {}
    for n in m.graph.node:
        ops[n.op_type] = ops.get(n.op_type, 0) + 1
    print("op counts:", dict(sorted(ops.items())))
    print("node count:", len(m.graph.node))
    # tail nodes
    print("last 15 nodes:")
    for n in m.graph.node[-15:]:
        print("  ", n.op_type, list(n.input), "->", list(n.output))