import cv2
import numpy as np

from blueprint_symbols import sam3_local as s3


class FakeWorker:
    """Returns one match in the page area, one inside the exemplar strip, one huge box."""

    def __init__(self):
        self.calls = []

    def run(self, path, threshold, boxes):
        self.calls.append(boxes)
        return [(0.9, 100, 100, 160, 140), (0.8, 10, 990, 70, 1005), (0.7, 0, 0, 900, 600)]


def _page(w=2200, h=1500):
    img = np.full((h, w, 3), 255, np.uint8)
    img[300:340, 400:460] = 0
    img[::60, :] = 0                          # ruled lines so no tile counts as blank
    img[100:140, 100:160] = 0                 # a second copy for the fake worker to find
    return img


def test_tile_origins_cover_length_with_overlap():
    for length in (500, 1008, 2200, 5100):
        starts = s3.tile_origins(length, 800)
        assert starts[0] == 0 and starts[-1] + 800 >= length
        assert all(b - a <= 800 - s3.TILE_OVERLAP for a, b in zip(starts, starts[1:]))


def test_strip_places_exemplars_and_labels():
    img = _page()
    strip, placed = s3.build_strip(img, [[400, 300, 460, 340]], [[800, 800, 860, 840]])
    assert strip.shape[1] == s3.CANVAS
    assert [lab for _, lab in placed] == [1, 0]
    x0, y0, x1, y1 = placed[0][0]
    assert abs((x1 - x0) - 60) < 1e-6 and abs((y1 - y0) - 40) < 1e-6
    assert strip[int(y0) + 5, int(x0) + 5].sum() == 0          # the dark exemplar pixels were pasted


def test_no_positive_means_no_search():
    strip, placed = s3.build_strip(_page(), [], [[800, 800, 860, 840]])
    assert strip is None and placed == []


def test_find_similar_drops_strip_hits_and_oversize_boxes():
    worker = FakeWorker()
    dets, stats = s3.find_similar(_page(), [[400, 300, 460, 340]], [], worker=worker, threshold=0.4)
    assert stats["tiles"] == len(worker.calls) > 1
    assert dets and all(d[3] - d[1] < 120 for d in dets)        # the 900 px box is gone
    assert all(d[2] < 1500 for d in dets)
    assert stats["raw"] > stats["verified"]
    # exemplar boxes were sent below the page content, labelled
    assert worker.calls[0][0][4] == 1 and worker.calls[0][0][1] > 600


def test_nms_keeps_best_overlapping():
    kept = s3.nms([(0.5, 0, 0, 10, 10), (0.9, 1, 1, 10, 10), (0.6, 50, 50, 60, 60)])
    assert [k[0] for k in kept] == [0.9, 0.6]


def test_part_detections_grow_to_whole_symbol_and_must_match_pixels():
    img = np.full((600, 800, 3), 255, np.uint8)
    for x, y in ((100, 100), (400, 300), (600, 450)):          # three rectangles with a dot in the middle
        cv2.rectangle(img, (x, y), (x + 110, y + 56), (0, 0, 0), 2)
        cv2.circle(img, (x + 55, y + 28), 11, (0, 0, 0), 2)
    cv2.circle(img, (300, 500), 11, (0, 0, 0), 2)               # a lone circle: same part, no symbol
    exemplar = [100, 100, 210, 156]
    dets = [(0.9, 144, 117, 166, 139),                          # the dot inside the exemplar (the anchor)
            (0.8, 444, 317, 466, 339), (0.8, 644, 467, 666, 489),
            (0.8, 289, 489, 311, 511)]
    grown = s3.part_candidates(dets, [exemplar])
    assert len(grown) == 4
    kept = s3.verify_by_template(img, grown, [exemplar], [exemplar])
    centres = sorted((round((k[1] + k[3]) / 2), round((k[2] + k[4]) / 2)) for k in kept)
    assert centres == [(455, 328), (655, 478)]                  # lone circle dropped, exemplar excluded


def test_blank_tiles_are_not_sent_to_the_model():
    worker = FakeWorker()
    img = np.full((2200, 2200, 3), 255, np.uint8)
    img[300:340, 400:460] = 0
    s3.find_similar(img, [[400, 300, 460, 340]], [], worker=worker)
    assert 0 < len(worker.calls) < 4
