import threading
import time

from blueprint_symbols import page_detector
from blueprint_symbols.idle_release import IdleRelease


def test_release_waits_for_idle_time_after_last_touch():
    released = threading.Event()
    idle = IdleRelease(released.set, seconds=0.2)
    idle.touch()
    time.sleep(0.12)
    idle.touch()                                  # still in use: the clock restarts
    time.sleep(0.12)
    assert not released.is_set()
    assert released.wait(1.0)


def test_release_happens_again_after_reuse():
    count = []
    idle = IdleRelease(lambda: count.append(1), seconds=0.05)
    idle.touch()
    time.sleep(0.2)
    idle.touch()
    time.sleep(0.2)
    assert count == [1, 1]


def test_labeler_detector_is_dropped_when_idle(tmp_path, monkeypatch):
    weights = tmp_path / "best.pt"
    weights.write_bytes(b"x")

    class FakeDetector:
        def __init__(self, path):
            self.path = path

    monkeypatch.setattr(page_detector, "LocalPageDetector", FakeDetector)
    monkeypatch.setattr(page_detector, "_DETECTOR_IDLE",
                        IdleRelease(page_detector._release_detector, seconds=0.05))
    first = page_detector.get_cached_detector(weights)
    assert page_detector.get_cached_detector(weights) is first
    time.sleep(0.3)
    assert page_detector._DETECTOR_CACHE == {}
    assert page_detector.get_cached_detector(weights) is not first
