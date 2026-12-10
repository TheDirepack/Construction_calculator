"""Free a cached model once nobody has used it for a while.

The labeler loads its detector and the SAM 3 worker on first use. Without
this they would stay in memory for as long as the server runs.
"""
from __future__ import annotations

import threading
import time
from collections.abc import Callable

MODEL_IDLE_SECONDS = 300.0


class IdleRelease:
    """Calls ``release`` once ``seconds`` have passed since the last ``touch``."""

    def __init__(self, release: Callable[[], None], seconds: float = MODEL_IDLE_SECONDS):
        self._release = release
        self._seconds = float(seconds)
        self._lock = threading.Lock()
        self._last = 0.0
        self._timer: threading.Timer | None = None

    def touch(self) -> None:
        with self._lock:
            self._last = time.monotonic()
            if self._timer is None:
                self._schedule(self._seconds)

    def _schedule(self, delay: float) -> None:
        self._timer = threading.Timer(delay, self._fire)
        self._timer.daemon = True
        self._timer.start()

    def _fire(self) -> None:
        with self._lock:
            remaining = self._last + self._seconds - time.monotonic()
            if remaining > 0:
                self._schedule(remaining)
                return
            self._timer = None
        self._release()
