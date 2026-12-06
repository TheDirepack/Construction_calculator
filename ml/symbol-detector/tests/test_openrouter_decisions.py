"""Offline tests for the OpenRouter Decisions API multimodal page screener."""
from __future__ import annotations

import io
import json
from pathlib import Path
from unittest import mock

import pytest
import requests

pytest.importorskip("PIL")
pymupdf = pytest.importorskip("pymupdf")
from PIL import Image, ImageDraw

from annotator import agent_cli, document_labels, label_store
from annotator.web import LabelingSession
from blueprint_symbols.label_schema import completeness, pending_instance
from blueprint_symbols.rendering import MAX_PAGE_PIXELS, page_render_scale
from blueprint_symbols.openrouter_decisions import (
    CATEGORY_SPECS,
    DEFAULT_MAX_SIDE,
    DEFAULT_MODEL,
    DEFAULT_RATE_LIMIT_WAIT_S,
    DecisionConfig,
    OpenRouterAPIError,
    OpenRouterDecisionsClient,
    TARGET_PAGE_MARKER,
    apply_decisions_to_label_store,
    build_decisions_payload,
    build_symbol_reference_sheet,
    default_openrouter_env_files,
    default_questions,
    discover_input_pdfs,
    export_page_presence_queue,
    extract_choice_answer,
    extract_noul_probability,
    is_page_tagged,
    iter_untagged_pages,
    load_tagged_pages_for_pdf,
    normalize_usage,
    pdf_sha256_fast,
    read_openrouter_env_file,
    render_clean_pdf_page,
    resolve_api_key,
    serialize_decisions_payload,
    summarize_page_decision,
    UntaggedPage,
)
from scripts_apply_openrouter_decisions import main as apply_cli_main
from scripts_decide_symbol_pages import main as cli_main


@pytest.fixture(autouse=True)
def _isolated_openrouter_env(tmp_path, monkeypatch):
    """Isolate HOME/XDG_CONFIG_HOME and env vars so tests never touch host credentials."""
    fake_home = tmp_path / "_home"
    fake_home.mkdir(exist_ok=True)
    monkeypatch.setenv("HOME", str(fake_home))
    monkeypatch.setenv("XDG_CONFIG_HOME", str(fake_home / ".config"))
    monkeypatch.delenv("OPENROUTER_API_KEY", raising=False)
    monkeypatch.delenv("OPENROUTER_DECISION_MODEL", raising=False)


def _make_pdf(path: Path, pages: list[str]) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    with pymupdf.open() as doc:
        for idx, kind in enumerate(pages):
            page = doc.new_page(width=612, height=792)
            if kind == "electrical":
                page.insert_text((40, 50), f"E2.{idx + 1} LIGHTING AND POWER")
                page.draw_circle((140 + idx * 10, 180), 12)
                page.draw_line((140, 168), (140, 192))
            elif kind == "notes":
                page.insert_text((40, 50), f"GENERAL NOTES PAGE {idx + 1}")
            elif kind == "duplicate_notes":
                page.insert_text((40, 50), "IDENTICAL STANDARD SHEET")
            elif kind != "blank":
                raise ValueError(kind)
        doc.save(path)
    return path


def _make_mock_symbol_library(root: Path) -> Path:
    crops_dir = root / "crops"
    crops_dir.mkdir(parents=True, exist_ok=True)
    crops = []
    for i, spec in enumerate(CATEGORY_SPECS):
        for j, dev in enumerate(spec.representative_devices[:2]):
            cid = f"syn_{dev.replace('.', '__')}__s00"
            im = Image.new("L", (48, 48), 255)
            d = ImageDraw.Draw(im)
            d.rectangle((8 + (i % 4), 8 + (j % 4), 40, 40), outline=10, width=2)
            d.ellipse((14, 14, 34, 34), outline=10, width=2)
            im.save(crops_dir / f"{cid}.png")
            crops.append({
                "id": cid,
                "method": "synthetic_cad",
                "device": dev,
                "style": "cad_primary",
            })
    (root / "crops.json").write_text(json.dumps({"format_version": 1, "crops": crops}), encoding="utf-8")
    return root


def _sample_answers(*, relevant: float = 0.92, page_type: str = "electrical_plan") -> dict:
    answers = {
        "has_relevant_symbols": {"type": "noul", "noul": relevant},
        "page_type": {
            "type": "choice",
            "selected": page_type,
            "probabilities": {
                "electrical_plan": 0.9 if page_type == "electrical_plan" else 0.05,
                "symbol_legend": 0.04,
                "other_discipline_plan": 0.06 if page_type == "electrical_plan" else 0.9,
            },
            "confidence": 0.9,
        },
        "symbol_density": {"type": "choice", "choice": "moderate" if relevant >= 0.5 else "none"},
    }
    for spec in CATEGORY_SPECS:
        val = 0.88 if (relevant >= 0.5 and spec.slug in ("receptacles", "lighting")) else 0.04
        answers[spec.question_key] = {"type": "noul", "noul": val}
    return answers


def test_is_page_tagged_variants():
    assert is_page_tagged(None) is False
    assert is_page_tagged({}) is False
    assert is_page_tagged({
        "verified_no_symbols": False,
        "annotation_completeness": "partial",
        "annotation_completeness_verified": False,
        "instances": [{"symbol_family": "receptacle", "symbol_variant": "duplex"}],
        "vlm_assessment": {"symbols_present": "yes"},
    }) is False
    assert is_page_tagged({"verified_no_symbols": True}) is True
    assert is_page_tagged({"annotation_completeness_verified": True}) is True
    assert is_page_tagged({"page_complete": True}) is True
    assert is_page_tagged({"annotation_completeness": "complete"}) is True
    assert is_page_tagged({"annotation_scope": "exhaustive_electrical"}) is True


def test_read_only_tag_loading_and_legacy_files_untouched(tmp_path):
    bp = tmp_path / "1_blueprints"
    pdf = _make_pdf(bp / "SET_A.pdf", ["notes", "electrical", "electrical", "blank"])
    sha = pdf_sha256_fast(pdf)
    folder = label_store.labels_folder_beside(pdf, sha)
    folder.mkdir(parents=True)
    prefix = label_store.json_prefix(pdf)

    # Page 1: verified_no_symbols (tagged -> skip)
    # Page 2: partial with boxes + vlm_assessment (NOT tagged -> screen!)
    # Page 3: legacy _p0003.json marked page_complete (tagged -> skip, must not be moved!)
    # Page 4: unsaved (NOT tagged -> screen!)
    labels_payload = {
        "format_version": 2,
        "kind": "document_labels",
        "json_prefix": prefix,
        "pages": {
            "1": {"verified_no_symbols": True, "annotation_completeness": "complete"},
            "2": {
                "verified_no_symbols": False,
                "annotation_completeness": "partial",
                "annotation_completeness_verified": False,
                "instances": [{"symbol_family": "receptacle", "symbol_variant": "duplex"}],
                "vlm_assessment": {"symbols_present": "yes", "note": "SECRET_TAGGED_NOTE"},
            },
        },
    }
    labels_file = folder / f"{prefix}_labels.json"
    labels_file.write_text(json.dumps(labels_payload), encoding="utf-8")
    before_bytes = labels_file.read_bytes()

    legacy_file = folder / f"{prefix}_p0003.json"
    legacy_file.write_text(json.dumps({"page_complete": True}), encoding="utf-8")

    tagged = load_tagged_pages_for_pdf(pdf, sha)
    assert tagged == {1: "verified_no_symbols", 3: "complete"}

    untagged = list(iter_untagged_pages([pdf]))
    assert [u.pdf_page for u in untagged] == [2, 4]

    # Ensure zero mutation of labels file or legacy page file
    assert labels_file.read_bytes() == before_bytes
    assert legacy_file.is_file()
    assert not (folder / document_labels.CONVERTED_DIR).exists()
    assert not (folder / document_labels.LOCK_FILE).exists()


def test_start_page_limit_and_multi_pdf_iteration(tmp_path):
    bp = tmp_path / "1_blueprints"
    pdf_a = _make_pdf(bp / "A.pdf", ["notes", "electrical", "electrical"])
    pdf_b = _make_pdf(bp / "B.pdf", ["electrical", "blank"])

    # With start_page=2, max_pages_per_pdf=1 across two PDFs
    items = list(iter_untagged_pages([pdf_a, pdf_b], start_page=2, max_pages_per_pdf=1))
    assert [(i.pdf_path.name, i.pdf_page) for i in items] == [("A.pdf", 2), ("B.pdf", 2)]

    # Resume skipping skips specific completed keys
    sha_a = pdf_sha256_fast(pdf_a)
    items_resumed = list(iter_untagged_pages([pdf_a, pdf_b], completed_keys={(sha_a, 0), (sha_a, 1)}))
    assert [(i.pdf_path.name, i.pdf_page) for i in items_resumed] == [
        ("A.pdf", 3),
        ("B.pdf", 1),
        ("B.pdf", 2),
    ]


def test_start_at_begins_the_sorted_walk_at_a_document(tmp_path):
    folder = tmp_path / "pdfs"
    a = _make_pdf(folder / "A.pdf", ["notes"])
    b = _make_pdf(folder / "B.pdf", ["electrical"])
    c = _make_pdf(folder / "C.pdf", ["electrical"])

    assert discover_input_pdfs([folder]) == [a, b, c]
    assert discover_input_pdfs([folder], start_at=Path("B.pdf")) == [b, c]
    assert discover_input_pdfs([folder], start_at=b) == [b, c]
    with pytest.raises(ValueError, match="not among"):
        discover_input_pdfs([folder], start_at=Path("Z.pdf"))


def test_zero_context_leakage_and_strict_prefix_caching(tmp_path):
    bp = tmp_path / "1_blueprints"
    pdf_a = _make_pdf(bp / "CONFIDENTIAL_SECRET_JOB_123.pdf", ["electrical"])
    pdf_b = _make_pdf(bp / "OTHER_BUILDING_XYZ.pdf", ["notes"])
    sha_a = pdf_sha256_fast(pdf_a)
    folder = label_store.labels_folder_beside(pdf_a, sha_a)
    folder.mkdir(parents=True)
    prefix = label_store.json_prefix(pdf_a)
    (folder / f"{prefix}_labels.json").write_text(json.dumps({
        "format_version": 2,
        "kind": "document_labels",
        "json_prefix": prefix,
        "pages": {
            "1": {
                "verified_no_symbols": False,
                "annotation_completeness": "partial",
                "instances": [{"instance_id": "LEAK_SENTINEL_BOX", "symbol_family": "switch", "symbol_variant": "three_way"}],
                "vlm_assessment": {"note": "LEAK_SENTINEL_NOTE"},
            }
        },
    }))

    questions = default_questions()
    _, ref_raw, ref_mime, ref_b64 = build_symbol_reference_sheet(symbol_library=_make_mock_symbol_library(tmp_path / "sym"))
    examples = [{"mime": ref_mime, "b64": ref_b64}]

    for transport in ("state_image_url", "assets"):
        p1 = build_decisions_payload(
            model=DEFAULT_MODEL,
            questions=questions,
            example_images=examples,
            page_image_b64="AAAA_PAGE_ONE_BYTES_1111",
            page_mime="image/jpeg",
            image_transport=transport,
            session_id="bp-dec-fixed",
        )
        p2 = build_decisions_payload(
            model=DEFAULT_MODEL,
            questions=questions,
            example_images=examples,
            page_image_b64="BBBB_PAGE_TWO_BYTES_2222",
            page_mime="image/jpeg",
            image_transport=transport,
            session_id="bp-dec-fixed",
        )
        s1 = serialize_decisions_payload(p1)
        s2 = serialize_decisions_payload(p2)

        for sentinel in (
            "CONFIDENTIAL_SECRET_JOB_123",
            "OTHER_BUILDING_XYZ",
            "LEAK_SENTINEL_BOX",
            "LEAK_SENTINEL_NOTE",
            "pdf_page",
        ):
            assert sentinel not in s1
            assert sentinel not in s2

        # Verify variable page image bytes appear strictly at the end and the entire
        # serialized prefix before the target payload is byte-for-byte identical.
        assert p1["state"][-2] == TARGET_PAGE_MARKER
        marker_a = "AAAA_PAGE_ONE_BYTES_1111"
        marker_b = "BBBB_PAGE_TWO_BYTES_2222"
        idx_a = s1.index(marker_a)
        idx_b = s2.index(marker_b)
        assert idx_a == idx_b
        assert s1[:idx_a] == s2[:idx_b]
        assert len(s1) - idx_a < 100  # variable part is strictly at the very end


def test_reference_sheet_deterministic_with_and_without_library(tmp_path):
    lib = _make_mock_symbol_library(tmp_path / "sym_lib")
    img1, raw1, mime1, b64_1 = build_symbol_reference_sheet(symbol_library=lib)
    img2, raw2, mime2, b64_2 = build_symbol_reference_sheet(symbol_library=lib)
    assert mime1 == mime2 == "image/png"
    assert img1.size == img2.size
    assert img1.width == 1400
    assert raw1 == raw2
    assert b64_1 == b64_2

    # Fallback when library directory has no crops
    empty_lib = tmp_path / "empty_lib"
    empty_lib.mkdir()
    img_fb, raw_fb, mime_fb, _ = build_symbol_reference_sheet(symbol_library=empty_lib)
    assert mime_fb == "image/png"
    assert img_fb.width == 1400
    assert len(raw_fb) > 5000


def test_answer_and_usage_normalization():
    assert extract_noul_probability({"type": "noul", "noul": 0.87}) == pytest.approx(0.87)
    assert extract_noul_probability({"type": "noul", "yes": 0.25}) == pytest.approx(0.25)
    assert extract_noul_probability({"probabilities": {"true": 0.61, "false": 0.39}}) == pytest.approx(0.61)
    assert extract_noul_probability({"value": False, "probability": 0.9}) == pytest.approx(0.1)
    assert extract_noul_probability({"value": True, "probability": 0.9}) == pytest.approx(0.9)
    assert extract_noul_probability(0.42) == pytest.approx(0.42)
    assert extract_noul_probability(None) is None

    sel, probs, conf = extract_choice_answer({
        "type": "choice",
        "selected": "symbol_legend",
        "probabilities": {"symbol_legend": 0.81, "electrical_plan": 0.19},
        "confidence": 0.85,
    })
    assert sel == "symbol_legend"
    assert probs["symbol_legend"] == pytest.approx(0.81)
    assert conf == pytest.approx(0.85)

    sel2, _, conf2 = extract_choice_answer({
        "probabilities": {"other_discipline_plan": 0.77, "electrical_plan": 0.23},
    })
    assert sel2 == "other_discipline_plan"
    assert conf2 == pytest.approx(0.77)

    usage = normalize_usage({
        "prompt_tokens": 500,
        "completion_tokens": 0,
        "prompt_tokens_details": {"cached_tokens": 420},
        "cost": 0.00012,
    })
    assert usage == {"input_tokens": 500, "output_tokens": 0, "cached_tokens": 420, "cost": 0.00012}


def test_defaults_and_openrouter_env_key_resolution(tmp_path, monkeypatch):
    assert DEFAULT_MODEL == "google/gemini-decision-1"
    assert DecisionConfig().model == "google/gemini-decision-1"
    assert DEFAULT_RATE_LIMIT_WAIT_S == 120.0
    assert DecisionConfig().rate_limit_wait_s == 120.0

    # Missing key raises clear error mentioning both env var and calibre-autonomous-tagger path
    with pytest.raises(RuntimeError, match="calibre-autonomous-tagger/openrouter.env"):
        resolve_api_key()

    # Fallback to legacy ~/.config/rga/openrouter.env when primary is absent
    xdg_dir = tmp_path / "xdg"
    home_dir = tmp_path / "home"
    monkeypatch.setenv("XDG_CONFIG_HOME", str(xdg_dir))
    monkeypatch.setenv("HOME", str(home_dir))
    legacy = home_dir / ".config" / "rga" / "openrouter.env"
    legacy.parent.mkdir(parents=True, exist_ok=True)
    legacy.write_text("# comment\nexport OPENROUTER_API_KEY='sk-or-legacy-key'\n", encoding="utf-8")
    assert default_openrouter_env_files()[0] == xdg_dir / "calibre-autonomous-tagger" / "openrouter.env"
    assert resolve_api_key() == "sk-or-legacy-key"

    # Primary ~/.config/calibre-autonomous-tagger/openrouter.env overrides legacy
    primary = xdg_dir / "calibre-autonomous-tagger" / "openrouter.env"
    primary.parent.mkdir(parents=True, exist_ok=True)
    primary.write_text(
        "export OPENROUTER_API_KEY='sk-or-primary-tagger-key'\n"
        "export RGA_EVALUATOR_MODEL='google/gemini-2.5-pro'\n",
        encoding="utf-8",
    )
    assert read_openrouter_env_file(primary) == "sk-or-primary-tagger-key"
    assert resolve_api_key() == "sk-or-primary-tagger-key"

    # Env var overrides XDG file; api_key_file overrides env var; explicit api_key overrides all
    monkeypatch.setenv("OPENROUTER_API_KEY", "sk-or-env-key")
    assert resolve_api_key() == "sk-or-env-key"

    raw_file = tmp_path / "raw_key.txt"
    raw_file.write_text("sk-or-raw-file-key\n", encoding="utf-8")
    assert resolve_api_key(api_key_file=raw_file) == "sk-or-raw-file-key"

    env_syntax_file = tmp_path / "custom.env"
    env_syntax_file.write_text("OPENROUTER_API_KEY=\"sk-or-custom-env-key\"\n", encoding="utf-8")
    assert resolve_api_key(api_key_file=env_syntax_file) == "sk-or-custom-env-key"
    assert resolve_api_key(api_key="sk-or-explicit", api_key_file=raw_file) == "sk-or-explicit"


def test_http_client_retries_rate_limit_two_minutes_and_redacts_key():
    class FakeResp:
        def __init__(self, status_code: int, payload: dict | None = None, text: str = "", headers: dict | None = None):
            self.status_code = status_code
            self._payload = payload
            self.text = text
            self.headers = headers or {}

        def json(self):
            if self._payload is None:
                raise ValueError("no json")
            return self._payload

    secret_key = "sk-or-v1-supersecret-token-xyz"
    mock_session = mock.MagicMock(spec=requests.Session)
    mock_session.post.side_effect = [
        FakeResp(429, text="rate limited", headers={"Retry-After": "5"}),
        FakeResp(429, text="rate limited", headers={"Retry-After": "180"}),
        FakeResp(200, payload={"error": {"code": 429, "message": "Too many requests / rate limit"}}),
        FakeResp(503, text="upstream busy"),
        FakeResp(200, payload={"id": "dec_1", "model": DEFAULT_MODEL, "answers": _sample_answers(), "usage": {"input_tokens": 100, "cached_tokens": 80}}),
    ]

    rate_limit_events: list[tuple[float, int, int, str]] = []
    with mock.patch("blueprint_symbols.openrouter_decisions.time.sleep") as sleep_mock:
        client = OpenRouterDecisionsClient(
            api_key=secret_key,
            response_cache=True,
            max_retries=3,
            session=mock_session,
            on_rate_limit=lambda w, a, m, r: rate_limit_events.append((w, a, m, r)),
        )
        res, latency = client.decide({"model": DEFAULT_MODEL, "questions": {}, "state": []})

    assert res["id"] == "dec_1"
    assert latency >= 0.0
    assert mock_session.post.call_count == 5
    sleep_calls = [c.args[0] for c in sleep_mock.call_args_list]
    # First 429 (Retry-After: 5) waits full 120s; second (Retry-After: 180) waits 180s;
    # third (HTTP 200 rate limit error) waits 120s; fourth (503) uses fast exponential backoff 0.75s.
    assert sleep_calls == [120.0, 180.0, 120.0, 0.75]
    assert [e[0] for e in rate_limit_events] == [120.0, 180.0, 120.0]
    assert [e[1] for e in rate_limit_events] == [1, 2, 3]
    sent_headers = mock_session.post.call_args.kwargs["headers"]
    assert sent_headers["Authorization"] == f"Bearer {secret_key}"
    assert sent_headers["X-OpenRouter-Cache"] == "true"

    # rate_limit_max_retries=0 allows >3 consecutive 429 waits without stopping
    mock_session.post.reset_mock()
    mock_session.post.side_effect = [
        FakeResp(429, text="rate limit"),
        FakeResp(429, text="rate limit"),
        FakeResp(429, text="rate limit"),
        FakeResp(429, text="rate limit"),
        FakeResp(200, payload={"id": "dec_unlimited", "model": DEFAULT_MODEL, "answers": _sample_answers()}),
    ]
    with mock.patch("blueprint_symbols.openrouter_decisions.time.sleep") as sleep_mock:
        unlimited_client = OpenRouterDecisionsClient(
            api_key=secret_key,
            rate_limit_max_retries=0,
            session=mock_session,
        )
        res_unlim, _ = unlimited_client.decide({"model": DEFAULT_MODEL, "questions": {}, "state": []})
    assert res_unlim["id"] == "dec_unlimited"
    assert [c.args[0] for c in sleep_mock.call_args_list] == [120.0, 120.0, 120.0, 120.0]

    # Exhausting rate_limit_max_retries raises OpenRouterAPIError
    mock_session.post.reset_mock()
    mock_session.post.side_effect = [
        FakeResp(429, text="rate limit 1"),
        FakeResp(429, text="rate limit 2"),
    ]
    with mock.patch("blueprint_symbols.openrouter_decisions.time.sleep") as sleep_mock:
        capped_client = OpenRouterDecisionsClient(
            api_key=secret_key,
            rate_limit_max_retries=1,
            session=mock_session,
        )
        with pytest.raises(OpenRouterAPIError, match="rate limit exceeded after 1 waits") as exc_info:
            capped_client.decide({"model": DEFAULT_MODEL, "questions": {}, "state": []})
    assert exc_info.value.status_code == 429
    assert [c.args[0] for c in sleep_mock.call_args_list] == [120.0]

    # Fail-fast without sleeping on 401 and 402; redact key if echoed back
    for status_code in (401, 402):
        mock_session.post.reset_mock()
        mock_session.post.side_effect = [
            FakeResp(status_code, text=f"rejected for {secret_key}"),
        ]
        with mock.patch("blueprint_symbols.openrouter_decisions.time.sleep") as sleep_mock:
            with pytest.raises(OpenRouterAPIError) as exc_info:
                client.decide({"model": DEFAULT_MODEL, "questions": {}, "state": []})
        assert exc_info.value.status_code == status_code
        assert secret_key not in str(exc_info.value)
        assert mock_session.post.call_count == 1
        sleep_mock.assert_not_called()


def test_cli_end_to_end_resume_dedupe_dry_run_and_annotator_export(tmp_path, monkeypatch, capsys):
    bp = tmp_path / "1_blueprints"
    pdf1 = _make_pdf(bp / "01_plan.pdf", ["notes", "electrical", "duplicate_notes"])
    pdf2 = _make_pdf(bp / "02_standard.pdf", ["duplicate_notes"])
    sha1 = pdf_sha256_fast(pdf1)

    # Tag page 1 of pdf1 as verified_no_symbols so it is skipped immediately.
    folder1 = label_store.labels_folder_beside(pdf1, sha1)
    folder1.mkdir(parents=True)
    prefix1 = label_store.json_prefix(pdf1)
    labels1 = folder1 / f"{prefix1}_labels.json"
    labels1.write_text(json.dumps({
        "format_version": 2,
        "kind": "document_labels",
        "json_prefix": prefix1,
        "pages": {"1": {"verified_no_symbols": True, "annotation_completeness": "complete"}},
    }), encoding="utf-8")
    labels1_before = labels1.read_bytes()

    sym_lib = _make_mock_symbol_library(tmp_path / "sym")
    out_jsonl = tmp_path / "decisions.jsonl"
    presence_json = tmp_path / "page_presence.json"
    # Configure key via calibre-autonomous-tagger XDG openrouter.env (not env var)
    tagger_env = tmp_path / "_home" / ".config" / "calibre-autonomous-tagger" / "openrouter.env"
    tagger_env.parent.mkdir(parents=True, exist_ok=True)
    tagger_env.write_text("export OPENROUTER_API_KEY='sk-or-test-key'\n", encoding="utf-8")

    # 1) Dry run must make zero HTTP requests and write no JSONL.
    with mock.patch("requests.Session.post") as post_mock:
        rc = cli_main([
            str(bp),
            "--symbol-library", str(sym_lib),
            "--output", str(out_jsonl),
            "--dry-run",
            "--quiet",
        ])
    assert rc == 0
    post_mock.assert_not_called()
    assert not out_jsonl.exists()
    dry_summary = json.loads(capsys.readouterr().out)
    assert dry_summary["model"] == "google/gemini-decision-1"
    assert dry_summary["pages_selected"] == 3  # pdf1 p2, pdf1 p3, pdf2 p1

    # 2) Run first 2 pages with mocked OpenRouter API (returning dated model alias!)
    responses_iter = iter([
        {
            "id": "dec_p2",
            "model": f"{DEFAULT_MODEL}-20261111",
            "answers": _sample_answers(relevant=0.94, page_type="electrical_plan"),
            "usage": {"input_tokens": 800, "output_tokens": 0, "cached_tokens": 0, "cost": 0.0001},
        },
        {
            "id": "dec_p3",
            "model": f"{DEFAULT_MODEL}-20261111",
            "answers": _sample_answers(relevant=0.07, page_type="text_notes_or_cover"),
            "usage": {"input_tokens": 800, "output_tokens": 0, "cached_tokens": 700, "cost": 0.00005},
        },
    ])

    posted_bodies: list[bytes] = []

    def fake_post(self, url, data=None, headers=None, timeout=None):
        posted_bodies.append(data)
        resp = mock.MagicMock()
        resp.status_code = 200
        resp.headers = {}
        resp.json.return_value = next(responses_iter)
        return resp

    with mock.patch("requests.Session.post", new=fake_post):
        rc1 = cli_main([
            str(bp),
            "--symbol-library", str(sym_lib),
            "--output", str(out_jsonl),
            "--limit", "2",
            "--quiet",
        ])
    assert rc1 == 0
    assert len(posted_bodies) == 2
    b1 = posted_bodies[0].decode("utf-8")
    b2 = posted_bodies[1].decode("utf-8")
    assert "01_plan" not in b1 and "01_plan" not in b2
    assert "verified_no_symbols" not in b1
    # Identical static prefix right up to the final base64 page URL at the end of state
    prefix_end = b1.index("data:image/jpeg;base64,", b1.index(TARGET_PAGE_MARKER))
    assert b1[:prefix_end] == b2[:prefix_end]
    s1 = json.loads(capsys.readouterr().out)
    assert s1["pages_processed"] == 2
    assert s1["pages_positive"] == 1
    assert s1["pages_negative_or_uncertain"] == 1
    assert s1["total_cached_tokens"] == 700

    # 3) Resume with --dedupe-identical-pages: 02_standard.pdf p1 matches 01_plan.pdf p3 bytes,
    #    so zero additional HTTP calls are needed and page_presence exports cleanly!
    with mock.patch("requests.Session.post") as post_mock:
        rc2 = cli_main([
            str(bp),
            "--symbol-library", str(sym_lib),
            "--output", str(out_jsonl),
            "--dedupe-identical-pages",
            "--export-page-presence", str(presence_json),
            "--quiet",
        ])
    assert rc2 == 0
    post_mock.assert_not_called()
    s2 = json.loads(capsys.readouterr().out)
    assert s2["pages_selected"] == 1
    assert s2["pages_deduped"] == 1
    assert s2["exported_documents"] == 2

    # Labels file on disk was NEVER modified
    assert labels1.read_bytes() == labels1_before

    # Validate exported page_presence directly against annotator.web.LabelingSession!
    session1 = LabelingSession(pdf=pdf1, out_dir=tmp_path / "sess1", page_presence=presence_json)
    state_p2 = session1.page_state(1)
    assert state_p2["page_presence_suggestion"]["suggestion"] == "possible_symbols"
    assert "receptacles" in state_p2["page_presence_suggestion"]["risk_terms"]
    assert state_p2["document"]["verified_no_symbols"] is False

    state_p3 = session1.page_state(2)
    assert state_p3["page_presence_suggestion"]["suggestion"] == "review_required"
    assert state_p3["document"]["verified_no_symbols"] is False

    session2 = LabelingSession(pdf=pdf2, out_dir=tmp_path / "sess2", page_presence=presence_json)
    assert session2.page_state(0)["page_presence_suggestion"]["suggestion"] == "review_required"
    assert session2.page_state(0)["document"]["verified_no_symbols"] is False


def test_corrupt_pdf_and_per_page_errors_skip_lazily_while_auth_fails_fast(tmp_path, capsys):
    bp = tmp_path / "1_blueprints"
    pdf_good = _make_pdf(bp / "01_good.pdf", ["notes", "electrical"])
    corrupt_pdf = bp / "02_corrupt.pdf"
    corrupt_pdf.write_bytes(b"not-a-valid-pdf")
    pdf_after = _make_pdf(bp / "03_after.pdf", ["electrical"])

    tagger_env = tmp_path / "_home" / ".config" / "calibre-autonomous-tagger" / "openrouter.env"
    tagger_env.parent.mkdir(parents=True, exist_ok=True)
    tagger_env.write_text("export OPENROUTER_API_KEY='sk-or-test-key'\n", encoding="utf-8")

    sym_lib = _make_mock_symbol_library(tmp_path / "sym")
    out_jsonl = tmp_path / "out.jsonl"

    # First page succeeds (200), second page returns 400 (skipped), 02_corrupt.pdf skipped, 03_after.pdf succeeds!
    class FakeResp:
        def __init__(self, status_code: int, payload: dict | None = None, text: str = ""):
            self.status_code = status_code
            self._payload = payload
            self.text = text
            self.headers = {}

        def json(self):
            return self._payload

    side_effects = iter([
        FakeResp(200, payload={"id": "ok1", "model": f"{DEFAULT_MODEL}-20261111", "answers": _sample_answers(relevant=0.1)}),
        FakeResp(400, payload={"error": {"code": 400, "message": "bad page"}}, text="bad page"),
        FakeResp(200, payload={"id": "ok3", "model": f"{DEFAULT_MODEL}-20261111", "answers": _sample_answers(relevant=0.95)}),
    ])
    with mock.patch("requests.Session.post", side_effect=lambda *a, **kw: next(side_effects)):
        rc = cli_main([
            str(bp),
            "--symbol-library", str(sym_lib),
            "--output", str(out_jsonl),
            "--quiet",
        ])
    assert rc == 0
    summary = json.loads(capsys.readouterr().out)
    assert summary["pages_selected"] == 3
    assert summary["pages_processed"] == 2
    assert summary["pages_failed"] == 1
    assert summary["pages_positive"] == 1

    # On 401/402 auth/billing error, screening aborts immediately with exit code 2
    out_jsonl2 = tmp_path / "out2.jsonl"
    with mock.patch(
        "requests.Session.post",
        return_value=FakeResp(402, payload={"error": {"code": 402, "message": "insufficient credits"}}, text="insufficient credits"),
    ):
        rc_fail = cli_main([
            str(pdf_good),
            "--symbol-library", str(sym_lib),
            "--output", str(out_jsonl2),
            "--quiet",
        ])
    assert rc_fail == 2
    capsys.readouterr()


def test_content_filter_403_retries_reencoded_image_or_skips_while_auth_403_aborts(tmp_path, capsys):
    bp = tmp_path / "1_blueprints"
    pdf = _make_pdf(bp / "01_pages.pdf", ["notes", "electrical"])

    tagger_env = tmp_path / "_home" / ".config" / "calibre-autonomous-tagger" / "openrouter.env"
    tagger_env.parent.mkdir(parents=True, exist_ok=True)
    tagger_env.write_text("export OPENROUTER_API_KEY='sk-or-test-key'\n", encoding="utf-8")

    sym_lib = _make_mock_symbol_library(tmp_path / "sym")

    class FakeResp:
        def __init__(self, status_code: int, payload: dict | None = None, text: str = ""):
            self.status_code = status_code
            self._payload = payload
            self.text = text
            self.headers = {}

        def json(self):
            return self._payload

    # 1) Page 1 hits content-filter 403 on first encoding, retries with altered encoding and succeeds!
    bodies: list[bytes] = []
    responses_1 = iter([
        FakeResp(
            403,
            payload={"error": {"message": "Request blocked by content filter: [SECRET:bitcoin-wif-compressed]", "code": 403}},
            text='{"error":{"message":"Request blocked by content filter: [SECRET:bitcoin-wif-compressed]","code":403}}',
        ),
        FakeResp(200, payload={"id": "p1_retry_ok", "model": f"{DEFAULT_MODEL}-20261111", "answers": _sample_answers(relevant=0.1)}),
        FakeResp(200, payload={"id": "p2_ok", "model": f"{DEFAULT_MODEL}-20261111", "answers": _sample_answers(relevant=0.9)}),
    ])

    def post_retry(self, url, data=None, headers=None, timeout=None):
        bodies.append(data)
        return next(responses_1)

    out_jsonl = tmp_path / "recovered.jsonl"
    with mock.patch("requests.Session.post", new=post_retry):
        rc = cli_main([
            str(pdf),
            "--symbol-library", str(sym_lib),
            "--output", str(out_jsonl),
            "--quiet",
        ])
    assert rc == 0
    s = json.loads(capsys.readouterr().out)
    assert s["pages_processed"] == 2
    assert s["pages_failed"] == 0
    assert len(bodies) == 3
    # Retry used different re-encoded target page bytes
    assert bodies[0] != bodies[1]

    # 2) If all 3 encodings of page 1 hit content-filter 403, skip page 1 and continue to page 2!
    responses_2 = iter([
        FakeResp(403, payload={"error": {"message": "Request blocked by content filter: [SECRET:x]", "code": 403}}, text="Request blocked by content filter: [SECRET:x]"),
        FakeResp(403, payload={"error": {"message": "Request blocked by content filter: [SECRET:x]", "code": 403}}, text="Request blocked by content filter: [SECRET:x]"),
        FakeResp(403, payload={"error": {"message": "Request blocked by content filter: [SECRET:x]", "code": 403}}, text="Request blocked by content filter: [SECRET:x]"),
        FakeResp(200, payload={"id": "p2_ok", "model": f"{DEFAULT_MODEL}-20261111", "answers": _sample_answers(relevant=0.92)}),
    ])
    out_jsonl2 = tmp_path / "skip_one.jsonl"
    with mock.patch("requests.Session.post", side_effect=lambda *a, **kw: next(responses_2)):
        rc2 = cli_main([
            str(pdf),
            "--symbol-library", str(sym_lib),
            "--output", str(out_jsonl2),
            "--quiet",
        ])
    assert rc2 == 0
    s2 = json.loads(capsys.readouterr().out)
    assert s2["pages_processed"] == 1
    assert s2["pages_failed"] == 1
    assert s2["pages_positive"] == 1

    # 3) Non-filter auth 403 still aborts immediately (exit code 2)
    out_jsonl3 = tmp_path / "auth_403.jsonl"
    with mock.patch(
        "requests.Session.post",
        return_value=FakeResp(403, payload={"error": {"message": "API key disabled", "code": 403}}, text="API key disabled"),
    ) as post_auth:
        rc3 = cli_main([
            str(pdf),
            "--symbol-library", str(sym_lib),
            "--output", str(out_jsonl3),
            "--quiet",
        ])
    assert rc3 == 2
    assert post_auth.call_count == 1
    capsys.readouterr()


def _decision_record(
    pdf: Path,
    sha: str,
    pdf_page: int,
    *,
    prob: float,
    page_type: str = "other_discipline_plan",
    density: str = "none",
    cats: list[str] | None = None,
    page_count: int = 3,
    decided_at: str = "2026-11-28T00:10:00Z",
) -> dict:
    return {
        "format_version": 1,
        "source_pdf": str(pdf),
        "source_pdf_sha256": sha,
        "page_index": pdf_page - 1,
        "pdf_page": pdf_page,
        "page_count": page_count,
        "requested_model": DEFAULT_MODEL,
        "model": f"{DEFAULT_MODEL}-20261111",
        "has_relevant_symbols_prob": prob,
        "has_relevant_symbols": prob >= 0.5,
        "page_type": page_type,
        "symbol_density": density,
        "detected_categories": list(cats or []),
        "detected_families": [],
        "decided_at": decided_at,
        "response_id": f"gen-test-p{pdf_page}",
    }


def test_apply_decisions_to_label_store_web_ui_and_vlm_agent_interop(tmp_path, capsys):
    bp = tmp_path / "1_blueprints"
    pdf = _make_pdf(bp / "SET_UI.pdf", ["notes", "electrical", "blank"])
    sha = pdf_sha256_fast(pdf)

    # Create DEVICES.json with a false proposal on negative p1 AND a real proposal on positive p2.
    devices_dir = bp / "devices"
    devices_dir.mkdir(parents=True)
    (devices_dir / "SET_UI_DEVICES.json").write_text(json.dumps({
        "source_file": pdf.name,
        "source_pdf_sha256": sha,
        "devices": [
            {
                "pdf_page": 1,
                "device_type": "duplex_receptacle",
                "symbol_bbox": [100.0, 100.0, 120.0, 120.0],
            },
            {
                "pdf_page": 2,
                "device_type": "duplex_receptacle",
                "symbol_bbox": [140.0, 160.0, 160.0, 180.0],
            },
        ],
    }), encoding="utf-8")

    records = [
        _decision_record(pdf, sha, 1, prob=0.06, page_type="other_discipline_plan", density="none"),
        _decision_record(
            pdf, sha, 2, prob=0.92, page_type="electrical_plan", density="moderate",
            cats=["receptacles", "lighting"],
        ),
        _decision_record(pdf, sha, 3, prob=0.08, page_type="text_notes_or_cover", density="none"),
    ]
    jsonl = tmp_path / "decisions.jsonl"
    jsonl.write_text("\n".join(json.dumps(r) for r in records) + "\n", encoding="utf-8")

    # Apply via helper (also exercise store=bp)
    summary = apply_decisions_to_label_store(jsonl, store=bp, threshold=0.5, write_negatives=True, negative_threshold=0.5, clear_unverified_proposals=True)
    assert summary["documents_updated"] == 1
    assert summary["negatives_written"] == 2
    assert summary["positives_queued"] == 1
    assert summary["skipped_already_tagged"] == 0

    # Verify idempotent re-run writes nothing
    rerun = apply_decisions_to_label_store(jsonl, store=bp, threshold=0.5, write_negatives=True, negative_threshold=0.5, clear_unverified_proposals=True)
    assert rerun["documents_updated"] == 0
    assert rerun["negatives_written"] == 0
    assert rerun["positives_queued"] == 0
    assert rerun["skipped_already_tagged"] == 2
    assert rerun["skipped_unchanged"] == 1

    # 1) Verify Web UI (LabelingSession) reads both negative and positive pages cleanly
    doc_folder = label_store.labels_folder_beside(pdf, sha)
    session = LabelingSession(pdf=pdf, out_dir=doc_folder, page=0, source_sha256=sha, auto_proposals=True)
    try:
        st0 = session.page_state(0)
        d0 = st0["document"]
        assert d0["verified_no_symbols"] is True
        assert d0["instances"] == []  # DEVICES.json proposal on p1 was NOT injected!
        assert d0["annotation_completeness"] == "complete"
        assert d0["annotation_completeness_verified"] is True
        assert d0["annotation_scope"] == "verified_no_symbols"
        assert d0["vlm_assessment"]["symbols_present"] == "no"
        assert d0["vlm_assessment"]["labeling_complete"] is True
        assert d0["vlm_assessment"]["page_kind"] == "other_discipline_plan"
        assert d0["vlm_assessment"]["advisory"] is True
        assert d0["vlm_assessment"]["agent"] == f"openrouter:{DEFAULT_MODEL}"
        assert d0["openrouter_decision"]["has_relevant_symbols"] is False

        st1 = session.page_state(1)
        d1 = st1["document"]
        assert d1["verified_no_symbols"] is False
        assert len(d1["instances"]) == 1  # positive page still receives DEVICES.json proposals!

        overview = {row["page"]: row for row in session.page_overview()["pages"]}
        assert overview[0]["no_symbols"] is True and overview[0]["pending"] == 0
        assert overview[1]["saved"] is False and overview[1]["pending"] == 1 and overview[1]["no_symbols"] is False
        assert overview[2]["no_symbols"] is True and overview[2]["pending"] == 0
    finally:
        session._close_fitz_doc()

    # 2) Verify VLM agent CLI (next / doc / context / status)
    batch = bp / "devices" / "batches" / "batch_01.txt"
    batch.parent.mkdir(parents=True, exist_ok=True)
    batch.write_text(doc_folder.name + "\n", encoding="utf-8")
    loaded_doc = label_store.load_document(doc_folder)

    assert agent_cli.main(["next", str(batch)]) == 0
    nxt = json.loads(capsys.readouterr().out)
    assert nxt["pdf_page"] == 2
    assert nxt["next"] == str(loaded_doc.page_json(2))
    assert "openrouter_decisions:symbols=true" in nxt["triage"]
    assert "receptacles,lighting" in nxt["triage"]
    assert nxt["doc_pages_total"] == 1
    assert nxt["doc_pages_done"] == 0

    assert agent_cli.main(["doc", str(batch), "--doc", "1"]) == 0
    doc_out = json.loads(capsys.readouterr().out)
    pages_by_num = {row["pdf_page"]: row for row in doc_out["pages"]}
    assert pages_by_num[1]["assessed"] is True
    assert pages_by_num[1]["to_label"] is False
    assert pages_by_num[2]["to_label"] is True
    assert "assessed" not in pages_by_num[2]
    assert "receptacles,lighting" in pages_by_num[2]["triage"]
    assert pages_by_num[3]["assessed"] is True

    assert agent_cli.main(["context", str(loaded_doc.page_json(1))]) == 0
    ctx1 = json.loads(capsys.readouterr().out)
    assert ctx1["page_flags"]["verified_no_symbols"] is True
    assert ctx1["page_flags"]["annotation_completeness"] == "complete"
    assert ctx1["page_flags"]["vlm_assessment"]["symbols_present"] == "no"


def test_apply_decisions_safety_guards_dry_run_evaluation_and_uncertain_band(tmp_path, capsys):
    bp = tmp_path / "1_blueprints"
    pdf = _make_pdf(
        bp / "SAFE.pdf",
        ["electrical", "electrical", "electrical", "notes", "notes", "notes", "notes"],
    )
    eval_pdf = _make_pdf(bp / "evaluation" / "EVAL_SET.pdf", ["notes", "electrical"])
    fresh_pdf = _make_pdf(bp / "FRESH_DRY.pdf", ["notes", "electrical"])
    sha = pdf_sha256_fast(pdf)
    eval_sha = pdf_sha256_fast(eval_pdf)
    fresh_sha = pdf_sha256_fast(fresh_pdf)

    # Pre-populate SAFE.pdf store folder with protected scenarios on p1..p5
    doc = label_store.create_document(bp, pdf, sha256=sha, targets={6: "text:electrical"}, meta={"origin": "test"})
    session = LabelingSession(pdf=pdf, out_dir=doc.folder, page=0, source_sha256=sha, auto_proposals=False)
    try:
        # p1: already page_complete=True with a verified box -> never overwritten by negative
        st = session.page_state(0)
        session.save(
            0,
            revision=st["revision"],
            instances=[{
                "instance_id": "h_p1_1",
                "symbol_family": "receptacle",
                "symbol_variant": "duplex",
                "bbox_xyxy": [100.0, 100.0, 130.0, 130.0],
                "verified_ground_truth": True,
                "review_status": "accepted",
                "review_source": "human",
                "uncertain": False,
            }],
            rejected=[],
            metadata={"page_complete": True},
        )
        # p2: human-verified box (incomplete page) -> never marked verified_no_symbols
        st = session.page_state(1)
        session.save(
            1,
            revision=st["revision"],
            instances=[{
                "instance_id": "manual_p2_1",
                "symbol_family": "switch",
                "symbol_variant": "single_pole",
                "bbox_xyxy": [100.0, 100.0, 130.0, 130.0],
                "verified_ground_truth": True,
                "review_status": "accepted",
                "review_source": "human",
                "uncertain": False,
            }],
            rejected=[],
        )
        # p3: vlm_agent box -> protected
        st = session.page_state(2)
        session.save(
            2,
            revision=st["revision"],
            instances=[pending_instance("a2_1", "luminaire", "downlight", [90.0, 90.0, 120.0, 120.0], review_source="vlm_agent")],
            rejected=[],
        )
        # p4: non-OpenRouter vlm_assessment -> protected unless overwrite_vlm_assessments=True
        st = session.page_state(3)
        session.save(
            3,
            revision=st["revision"],
            instances=[],
            rejected=[],
            metadata={
                "vlm_assessment": {
                    "page_kind": "title_or_text_sheet",
                    "symbols_present": "no",
                    "labeling_complete": True,
                    "note": "existing vlm assessment",
                    "agent": "nemotron-3.5-super-vl",
                    "advisory": True,
                }
            },
        )
        # p5: rank-0 provisional machine proposals ONLY -> keep vs clear
        st = session.page_state(4)
        session.save(
            4,
            revision=st["revision"],
            instances=[pending_instance(
                "proposal_p5_0", "receptacle", "duplex", [50.0, 50.0, 70.0, 70.0],
                review_source="provisional_sam3_neca",
            )],
            rejected=[],
        )
    finally:
        session._close_fitz_doc()

    # Verify dry-run against fresh_pdf makes ZERO folders/files
    dry_jsonl = tmp_path / "dry.jsonl"
    dry_jsonl.write_text(
        json.dumps(_decision_record(fresh_pdf, fresh_sha, 1, prob=0.05, page_count=2)) + "\n"
        + json.dumps(_decision_record(fresh_pdf, fresh_sha, 2, prob=0.95, page_type="electrical_plan", page_count=2)) + "\n",
        encoding="utf-8",
    )
    assert apply_cli_main(["--input", str(dry_jsonl), "--store", str(bp), "--dry-run",
                           "--write-negatives", "--negative-threshold", "0.2", "--clear-machine-proposals"]) == 0
    dry_summary = json.loads(capsys.readouterr().out)
    assert dry_summary["negatives_written"] == 1
    assert dry_summary["positives_queued"] == 1
    assert not label_store.labels_folder_beside(fresh_pdf, fresh_sha).exists()

    # Now apply SAFE.pdf + EVAL_SET.pdf with --keep-machine-proposals first
    safe_records = [
        _decision_record(pdf, sha, 1, prob=0.04, page_count=7),
        _decision_record(pdf, sha, 2, prob=0.12, page_count=7),
        _decision_record(pdf, sha, 3, prob=0.11, page_count=7),
        _decision_record(pdf, sha, 4, prob=0.09, page_type="text_notes_or_cover", page_count=7),
        _decision_record(pdf, sha, 5, prob=0.07, page_type="text_notes_or_cover", page_count=7),
        _decision_record(pdf, sha, 6, prob=0.38, page_type="electrical_diagram_or_schedule", cats=["power_distribution"], page_count=7),
        _decision_record(pdf, sha, 7, prob=0.05, page_type="text_notes_or_cover", page_count=7),
        _decision_record(eval_pdf, eval_sha, 1, prob=0.04, page_type="text_notes_or_cover", page_count=2),
        _decision_record(eval_pdf, eval_sha, 2, prob=0.91, page_type="electrical_plan", cats=["switches"], page_count=2),
    ]
    safe_jsonl = tmp_path / "safe.jsonl"
    safe_jsonl.write_text("\n".join(json.dumps(r) for r in safe_records) + "\n", encoding="utf-8")

    s_keep = apply_decisions_to_label_store(
        safe_jsonl,
        store=bp,
        threshold=0.5,
        negative_threshold=0.25,
        clear_unverified_proposals=False,
        write_negatives=True,
    )
    assert s_keep["skipped_already_tagged"] == 1          # p1
    assert s_keep["skipped_has_human_or_agent_boxes"] == 2  # p2 + p3
    assert s_keep["skipped_has_vlm_assessment"] == 1        # p4
    assert s_keep["skipped_has_machine_proposals"] == 1     # p5
    assert s_keep["uncertain_queued"] == 1                  # p6 (in [0.25, 0.5))
    assert s_keep["negatives_written"] == 2                 # SAFE p7 + EVAL p1
    assert s_keep["positives_queued"] == 1                  # EVAL p2

    # Confirm p5 kept its machine proposal, and p6 preserved existing 'text:electrical' + uncertain clause
    doc_reloaded = label_store.load_document(doc.folder)
    assert len(doc_reloaded.read_page(5)["instances"]) == 1
    assert doc_reloaded.targets[6].startswith("text:electrical | openrouter_decisions:symbols=uncertain;")
    assert doc_reloaded.read_page(6) is None

    # Now re-run with clear_unverified_proposals=True via CLI -> p5 is cleared & marked verified_no_symbols!
    assert apply_cli_main(["--input", str(safe_jsonl), "--store", str(bp), "--threshold", "0.5",
                           "--negative-threshold", "0.25", "--write-negatives", "--clear-machine-proposals"]) == 0
    s_clear = json.loads(capsys.readouterr().out)
    assert s_clear["negatives_cleared_machine_proposals"] == 1
    assert s_clear["negatives_written"] == 1
    p5_saved = label_store.load_document(doc.folder).read_page(5)
    assert p5_saved["verified_no_symbols"] is True
    assert p5_saved["instances"] == []

    # Protected pages p1..p4 stayed untouched
    doc_check = label_store.load_document(doc.folder)
    assert doc_check.read_page(1)["page_complete"] is True
    assert len(doc_check.read_page(2)["instances"]) == 1
    assert len(doc_check.read_page(3)["instances"]) == 1
    assert doc_check.read_page(4)["vlm_assessment"]["agent"] == "nemotron-3.5-super-vl"

    # Evaluation PDF went to 1_blueprints/evaluation/devices/...
    eval_folder = label_store.labels_folder_beside(eval_pdf, eval_sha)
    assert eval_folder.parent == bp / "evaluation" / "devices"
    eval_doc = label_store.load_document(eval_folder)
    assert eval_doc.read_page(1)["verified_no_symbols"] is True
    assert eval_doc.targets[2].startswith("openrouter_decisions:symbols=true;")

    # Reapply OpenRouter: update SAFE p7 from negative to positive -> reopens p7 cleanly!
    updated_p7 = _decision_record(pdf, sha, 7, prob=0.84, page_type="electrical_plan", cats=["fire_alarm"], page_count=7)
    with safe_jsonl.open("a", encoding="utf-8") as handle:
        handle.write(json.dumps(updated_p7) + "\n")
    s_reapply = apply_decisions_to_label_store(safe_jsonl, store=bp, threshold=0.5, reapply_openrouter=True)
    assert s_reapply["reopened_openrouter_negatives"] == 1
    assert s_reapply["positives_queued"] == 1
    p7_after = label_store.load_document(doc.folder).read_page(7)
    assert p7_after["verified_no_symbols"] is False
    assert "vlm_assessment" not in p7_after
    assert "fire_alarm" in label_store.load_document(doc.folder).targets[7]


def test_decide_cli_apply_to_label_store_flag(tmp_path, capsys):
    bp = tmp_path / "1_blueprints"
    pdf = _make_pdf(bp / "CLI_APPLY.pdf", ["notes", "electrical"])
    sha = pdf_sha256_fast(pdf)

    tagger_env = tmp_path / "_home" / ".config" / "calibre-autonomous-tagger" / "openrouter.env"
    tagger_env.parent.mkdir(parents=True, exist_ok=True)
    tagger_env.write_text("export OPENROUTER_API_KEY='sk-or-test-key'\n", encoding="utf-8")

    sym_lib = _make_mock_symbol_library(tmp_path / "sym")
    out_jsonl = tmp_path / "cli_apply.jsonl"

    resps = iter([
        {"id": "c1", "model": DEFAULT_MODEL, "answers": _sample_answers(relevant=0.05, page_type="other_discipline_plan")},
        {"id": "c2", "model": DEFAULT_MODEL, "answers": _sample_answers(relevant=0.91, page_type="electrical_plan")},
    ])

    def fake_post(self, url, data=None, headers=None, timeout=None):
        resp = mock.MagicMock()
        resp.status_code = 200
        resp.headers = {}
        resp.json.return_value = next(resps)
        return resp

    with mock.patch("requests.Session.post", new=fake_post):
        rc = cli_main([
            str(bp),
            "--store", str(bp),
            "--symbol-library", str(sym_lib),
            "--output", str(out_jsonl),
            "--apply-to-label-store",
            "--write-negatives",
            "--negative-threshold", "0.2",
            "--clear-machine-proposals",
            "--quiet",
        ])
    assert rc == 0
    out = json.loads(capsys.readouterr().out)
    assert out["label_store_apply"]["negatives_written"] == 1
    assert out["label_store_apply"]["positives_queued"] == 1
    assert Path(out["label_store_apply"]["store"]) == bp.resolve()
    doc = label_store.load_document(label_store.labels_folder_beside(pdf, sha))
    assert doc.read_page(1)["verified_no_symbols"] is True
    assert 2 in doc.targets

    # Also verify BPS_LABELS_DIR from conftest is honored when --store is omitted
    assert apply_cli_main(["--input", str(out_jsonl), "--write-negatives", "--negative-threshold", "0.2",
                           "--clear-machine-proposals"]) == 0
    env_out = json.loads(capsys.readouterr().out)
    env_store = label_store.default_store()
    assert Path(env_out["store"]) == env_store
    env_doc = label_store.load_document(label_store.document_folder(env_store, pdf, sha))
    assert env_doc.read_page(1)["verified_no_symbols"] is True
    assert 2 in env_doc.targets



def test_apply_defaults_never_mark_model_negatives_verified(tmp_path):
    """Model negatives must not become verified_no_symbols unless asked for with a cutoff:
    training and the real-page holdout read that flag as human-verified background."""
    bp = tmp_path / "1_blueprints"
    pdf = _make_pdf(bp / "DEFAULTS.pdf", ["notes", "electrical", "notes"])
    sha = pdf_sha256_fast(pdf)
    records = [
        _decision_record(pdf, sha, 1, prob=0.03, page_type="text_notes_or_cover", page_count=3),
        _decision_record(pdf, sha, 2, prob=0.31, page_type="electrical_plan", cats=["lighting"], page_count=3),
        _decision_record(pdf, sha, 3, prob=0.12, page_type="other_discipline_plan", page_count=3),
    ]
    summary = apply_decisions_to_label_store(records, store=bp)
    assert summary["negatives_written"] == 0
    assert summary["positives_queued"] == 1          # 0.31 >= default threshold 0.2
    doc = label_store.load_document(label_store.labels_folder_beside(pdf, sha))
    assert doc.read_page(1) is None and doc.read_page(3) is None
    assert set(doc.targets) == {2}

    with pytest.raises(ValueError, match="negative_threshold"):
        apply_decisions_to_label_store(records, store=bp, write_negatives=True)


def test_screened_page_is_the_browser_annotator_raster(tmp_path):
    """The model must see the same page raster the human labeler sees.

    A 1400 px wide image of a 34-inch sheet is ~41 dpi: symbols are 2-3 px and
    the screener cannot judge them. The renderer therefore rasterizes at the
    annotator's own scale and only downscales the copy sent over the wire.
    """
    pdf = _make_pdf(tmp_path / "LETTER.pdf", ["electrical"])
    rendered = render_clean_pdf_page(pdf, 0)

    assert (rendered.width, rendered.height) == (1275, 1650)   # 612x792 pt at 150 dpi
    assert (rendered.native_width, rendered.native_height) == (1275, 1650)
    assert rendered.render_dpi == pytest.approx(150.0)
    assert Image.open(io.BytesIO(rendered.raw_bytes)).size == (1275, 1650)

    session = LabelingSession(pdf=pdf, out_dir=tmp_path / "labels")
    assert session.page_pixel_size(0) == (rendered.native_width, rendered.native_height)


def test_transport_downscale_keeps_the_source_raster_and_reports_it(tmp_path):
    pdf = _make_pdf(tmp_path / "LETTER.pdf", ["electrical"])
    rendered = render_clean_pdf_page(pdf, 0, max_side=200)

    assert max(rendered.width, rendered.height) == 200
    assert (rendered.native_width, rendered.native_height) == (1275, 1650)
    assert rendered.render_dpi == pytest.approx(150.0)
    assert Image.open(io.BytesIO(rendered.raw_bytes)).size == (rendered.width, rendered.height)


def test_decision_record_states_the_dpi_that_was_actually_sent(tmp_path):
    pdf = _make_pdf(tmp_path / "LETTER.pdf", ["electrical"])
    rendered = render_clean_pdf_page(pdf, 0, max_side=400)
    page = UntaggedPage(pdf_path=pdf.resolve(), pdf_sha256="0" * 64, page_index=0,
                        pdf_page=1, page_count=1)
    record = summarize_page_decision(page=page, rendered=rendered, response={},
                                     model=DEFAULT_MODEL, prompt_prefix_fp="fp")
    assert record["image_dpi"] == pytest.approx(150.0)
    assert (record["image_native_width"], record["image_native_height"]) == (1275, 1650)
    assert (record["image_width"], record["image_height"]) == (309, 400)


def test_screening_defaults_to_native_resolution_and_rejects_negative_max_side():
    assert DEFAULT_MAX_SIDE == 0
    assert DecisionConfig().max_side == 0
    with pytest.raises(SystemExit):
        cli_main(["--max-side", "-1"])


def test_page_render_scale_clamps_only_the_largest_sheets():
    letter = page_render_scale(612, 792, 150)
    assert letter == pytest.approx(150 / 72.0)
    huge = page_render_scale(48 * 72, 36 * 72, 150, 20_000_000)
    assert huge < 150 / 72.0
    assert (48 * 72 * huge) * (36 * 72 * huge) == pytest.approx(20_000_000, rel=1e-9)
    assert MAX_PAGE_PIXELS >= 20_000_000
