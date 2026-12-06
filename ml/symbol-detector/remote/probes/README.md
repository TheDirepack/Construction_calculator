# Manual diagnostics (not part of the test suite)

These files are the diagnostic probes written while establishing the ONNX export
and full-page parity contract for the YOLO26n-P2 detector. They are **not**
collected by pytest (`pytest.ini` sets `testpaths = tests`, and these live
outside it) and they are **not** run in CI: each one imports `torch` at module
scope and several hard-code paths that only exist on the remote GPU host
(`max@192.168.1.30`, project root `/home/max/Projects/blueprint-symbols`).

The conclusions they produced are now asserted as real tests:

| Probe | What it established | Now covered by |
|---|---|---|
| `test_zk_probe_ground_truth.py` | YOLO26 here evaluates the one-to-many head (`end2end=False`), output `(B, 4+nc, anchors)` pixel xywh + sigmoid probs; ONNX graph shape/ops | `tests/test_export_and_parity.py`, docstring of `scripts_export_onnx_detector.py` |
| `test_zk_probe_real_decode.py` | Real `best_real.pt` decodes sane boxes on a real holdout page (top-detection IoU 0.88 with its label); our decode matches Ultralytics' `non_max_suppression` box-for-box; ONNX batch 1/2 parity; `LocalPageDetector` == `predict_full_page_torch` exactly | `tests/test_real_data_gpu_acceptance.py::test_real_phase2_checkpoint_onnx_export_and_full_page_parity` |
| `test_zk_probe_parity_scale.py` | ONNX/PyTorch raw-tensor differences are fp32 accumulation ordering (~2e-3), which is why the export gate is scale-aware and detection-based | `PARITY_LIMITS` + `_parity_report` in `scripts_export_onnx_detector.py` |
| `test_zk_probe_mismatch.py`, `test_zk_probe_rawdiff.py` | Per-tile raw decode is identical between runtimes; residual full-page differences come from weighted-fusion cluster membership, not decode | `_assert_page_parity` in `tests/test_export_and_parity.py` |
| `test_zk_probe_fusion_semantics.py` | Deployment fusion at the chosen cutoff vs evaluation fusion at the sweep floor | audit finding §4D (eval/deployment fusion non-equivalence) |
| `test_zk_probe_trained_fixture.py`, `test_zk_probe_fixture*.py`, `test_zk_probe_divergence.py`, `test_zk_probe_decode.py`, `test_zk_probe_musgd.py`, `test_zk_probe_lr_sweep.py` | How to build a deterministic detecting-head fixture, and how the partial-label loss / MuSGD behave over a few hundred steps | `_build_synthetic_best_real_checkpoint` in `tests/test_export_and_parity.py`, `tests/test_phase2_training_system.py` |

Run one manually on the remote host with the sandbox on `PYTHONPATH`, e.g.

```
ssh max@192.168.1.30 'cd ~/Projects/blueprint-symbols/work/_sb_zk &&
  PYTHONPATH=. .venv/bin/python -m pytest -q -s remote/probes/test_zk_probe_real_decode.py'
```

Several probes `sys.path.insert` a sandbox directory that must exist; adjust the
path before running them.