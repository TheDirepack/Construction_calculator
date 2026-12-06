"""Shared test setup."""
from __future__ import annotations

import os
from pathlib import Path

import pytest


@pytest.fixture(autouse=True)
def _isolated_label_store(tmp_path, monkeypatch):
    """The annotator defaults to the real label store (work/labels); tests get
    a throwaway one so they never write into labeling data."""
    monkeypatch.setenv("BPS_LABELS_DIR", str(tmp_path / "label_store"))


def pytest_addoption(parser: pytest.Parser) -> None:
    """Register optional hardware and real-data test CLI flags."""
    parser.addoption(
        "--run-gpu",
        action="store_true",
        default=False,
        help="Run CUDA / GPU hardware tests (also honored when BPS_RUN_GPU=1).",
    )
    parser.addoption(
        "--real-data-root",
        action="store",
        default=None,
        help="Directory containing real blueprints/libraries (falls back to BPS_TEST_DATA_ROOT).",
    )
    parser.addoption(
        "--real-work-root",
        action="store",
        default=None,
        help="Directory containing real checkpoints/work outputs (falls back to BPS_TEST_WORK_ROOT).",
    )


def _gpu_skip_reason(config: pytest.Config) -> str | None:
    """Return a skip reason if GPU tests cannot run in this session, else None."""
    run_gpu = bool(config.getoption("--run-gpu")) or os.environ.get("BPS_RUN_GPU") == "1"
    if not run_gpu:
        return "GPU tests require --run-gpu or BPS_RUN_GPU=1"
    try:
        import torch
    except ImportError:
        return "GPU tests require PyTorch"
    if not torch.cuda.is_available():
        return "GPU tests require an available CUDA device"
    return None


def _real_data_skip_reason(config: pytest.Config) -> str | None:
    """Return a skip reason if real_data tests lack an existing data directory, else None."""
    raw = (config.getoption("--real-data-root") or os.environ.get("BPS_TEST_DATA_ROOT") or "").strip()
    if not raw:
        return "real_data tests require --real-data-root or BPS_TEST_DATA_ROOT"
    if not Path(raw).expanduser().is_dir():
        return f"real_data root is not an existing directory: {raw}"
    return None


def pytest_collection_modifyitems(config: pytest.Config, items: list[pytest.Item]) -> None:
    """Auto-skip gpu and real_data tests unless their runtime prerequisites exist."""
    gpu_skip = None
    if any(item.get_closest_marker("gpu") is not None for item in items):
        reason = _gpu_skip_reason(config)
        if reason is not None:
            gpu_skip = pytest.mark.skip(reason=reason)

    real_data_skip = None
    if any(item.get_closest_marker("real_data") is not None for item in items):
        reason = _real_data_skip_reason(config)
        if reason is not None:
            real_data_skip = pytest.mark.skip(reason=reason)

    for item in items:
        if gpu_skip is not None and item.get_closest_marker("gpu") is not None:
            item.add_marker(gpu_skip)
        if real_data_skip is not None and item.get_closest_marker("real_data") is not None:
            item.add_marker(real_data_skip)


@pytest.fixture(scope="session")
def real_data_root(request: pytest.FixtureRequest) -> Path:
    """Resolved path to real collected data, skipping if unset or missing."""
    raw = (
        request.config.getoption("--real-data-root")
        or os.environ.get("BPS_TEST_DATA_ROOT")
        or ""
    ).strip()
    if not raw:
        pytest.skip("real_data_root requires --real-data-root or BPS_TEST_DATA_ROOT")
    path = Path(raw).expanduser().resolve()
    if not path.is_dir():
        pytest.skip(f"real_data_root is not an existing directory: {path}")
    return path


@pytest.fixture(scope="session")
def real_work_root(request: pytest.FixtureRequest) -> Path | None:
    """Resolved path to real ML work directory if configured, else None (skips if set but missing)."""
    raw = (
        request.config.getoption("--real-work-root")
        or os.environ.get("BPS_TEST_WORK_ROOT")
        or ""
    ).strip()
    if not raw:
        return None
    path = Path(raw).expanduser().resolve()
    if not path.is_dir():
        pytest.skip(f"real_work_root is not an existing directory: {path}")
    return path
