"""OpenRouter Decisions API multimodal page screener for blueprint symbols.

Walks blueprint PDFs page-by-page starting at page 1, skipping pages that already
have a completion tag (``verified_no_symbols`` or complete annotation flags) in the
read-only label store, and queries a configured multimodal decision model at
``POST /api/alpha/decisions``.

Design invariants:
* **Zero tagged-symbol or filename leakage:** Only static instructions, static
  visual symbol reference sheet(s), and the single unlabelled target page image
  are sent to the model. Filenames, page numbers, existing boxes, and prior
  assessments are never placed in the request payload.
* **Prefix-cache friendly request layout:** Every static field (``model``,
  ``questions``, optional ``session_id``/``provider``, static instructions, and
  reference symbol images) is placed identically at the front of the JSON
  payload and ``state`` array, with the variable target page image strictly last.
* **Read-only screening, explicit label-store conversion:** ``run_screening``
  never mutates ``*_labels.json`` or ``document.json``. Converting JSONL
  decisions into the shared Web UI / VLM agent label-store format is performed
  explicitly by ``apply_decisions_to_label_store`` under file locks with
  protection for existing human/VLM work.
"""
from __future__ import annotations

import base64
from collections import defaultdict
from dataclasses import dataclass
import hashlib
import io
import json
import math
import os
import re
import shlex
import tempfile
import threading
import time
from pathlib import Path
from typing import Any, Callable, Iterable, Iterator

from PIL import Image, ImageDraw, ImageFont
import requests

try:
    import pymupdf  # type: ignore
except ImportError:  # pragma: no cover
    import fitz as pymupdf  # type: ignore

from annotator import agent_api, document_labels, label_store
from annotator.web import (
    LabelingSession,
    _find_rendered,
    _machine_pending,
    _normalize_loaded_document,
    sha256_file,
)
from blueprint_symbols.blueprint_sets import blueprint_sets
from blueprint_symbols.rendering import DEFAULT_PAGE_DPI, page_render_scale
from blueprint_symbols.label_schema import completeness, group_fields, page_header


DEFAULT_ENDPOINT = "https://openrouter.ai/api/alpha/decisions"
DEFAULT_MODEL = "google/gemini-decision-1"
DEFAULT_API_KEY_ENV = "OPENROUTER_API_KEY"
DEFAULT_MAX_SIDE = 0
"""Longest edge of the page image sent to the model; 0 = the annotator's native
page raster (no downscale). A downscaled sheet is what makes symbols unreadable:
a 1400 px wide image of a 34-inch sheet is only ~41 dpi."""
DEFAULT_IMAGE_FORMAT = "jpeg"
DEFAULT_JPEG_QUALITY = 88
# has_relevant_symbols cutoff. Calibrated 2026-11-27 against 175 human-settled
# pages (scripts_calibrate_openrouter_decisions.py, work/openrouter_calibration_report_v3.json):
# at 0.2 recall 0.92 with 15% of verified blanks kept; at 0.5 recall was only 0.62.
DEFAULT_THRESHOLD = 0.2
DEFAULT_CATEGORY_THRESHOLD = 0.5
DEFAULT_IMAGE_TRANSPORT = "state_image_url"
DEFAULT_RATE_LIMIT_WAIT_S = 120.0
DEFAULT_RATE_LIMIT_MAX_RETRIES = 10
SUPPORTED_IMAGE_TRANSPORTS = ("state_image_url", "assets")

STATIC_INSTRUCTIONS = (
    "You are screening a single construction blueprint or drawing sheet for target "
    "electrical and low-voltage symbols. First inspect the visual reference sheet(s) "
    "of target symbol categories (receptacles, switches, luminaires/lighting, "
    "emergency lighting & exit signs, lighting controls/sensors, power distribution "
    "panels/disconnects/transformers/junction boxes, fire alarm devices, telecom/data "
    "outlets, security/CCTV devices, and audio/visual devices). "
    "Evaluate ONLY the final target blueprint page shown at the end. "
    "Target symbols count on ANY sheet, whatever its discipline or title block: "
    "exit signs, emergency egress lights and fire alarm devices drawn on architectural "
    "life-safety/egress plans; luminaires (troffers, downlights, strips) drawn on "
    "architectural reflected ceiling plans; device glyphs defined in a symbol legend. "
    "Riser, one-line, control-wiring and installation detail diagrams, schedules and "
    "notes are NOT target pages unless placed device symbols also appear on a plan. "
    "Look closely for small target glyphs on every plan before deciding none are present. "
    "Treat architectural walls, doors, windows, furniture, structural grid bubbles, "
    "room tags, dimension strings, keynote hexagons, plumbing fixtures, general HVAC "
    "ductwork/diffusers, title blocks, and plain specification text without target "
    "device graphics as NOT target electrical/low-voltage symbols."
)

TARGET_PAGE_MARKER = "Target blueprint page to evaluate:"


@dataclass(frozen=True)
class CategorySpec:
    """One grouped decision category mapped back to catalog device families."""

    question_key: str
    slug: str
    label: str
    families: tuple[str, ...]
    representative_devices: tuple[str, ...]
    description: str


CATEGORY_SPECS: tuple[CategorySpec, ...] = (
    CategorySpec(
        question_key="has_receptacles",
        slug="receptacles",
        label="Receptacles & Outlets",
        families=("receptacle",),
        representative_devices=(
            "receptacle.duplex",
            "receptacle.duplex_gfci",
            "receptacle.quad",
            "receptacle.duplex_weatherproof",
            "receptacle.floor_mounted",
            "receptacle.special_purpose",
        ),
        description="duplex, quad, GFCI, weatherproof, floor-mounted, or special-purpose receptacles",
    ),
    CategorySpec(
        question_key="has_switches",
        slug="switches",
        label="Wall Switches",
        families=("switch",),
        representative_devices=(
            "switch.single_pole",
            "switch.three_way",
            "switch.dimmer",
            "switch.occupancy_sensor",
            "switch.key_operated",
            "switch.low_voltage",
        ),
        description="single-pole, three-way, dimmer, key, low-voltage, or wall-box sensor switches",
    ),
    CategorySpec(
        question_key="has_lighting",
        slug="lighting",
        label="Lighting Fixtures",
        families=("luminaire",),
        representative_devices=(
            "luminaire.recessed_downlight",
            "luminaire.troffer_2x4",
            "luminaire.troffer_2x2",
            "luminaire.strip_luminaire",
            "luminaire.wall_sconce",
            "luminaire.pendant",
        ),
        description="troffers, downlights, strip luminaires, sconces, pendants, and non-emergency lighting fixtures",
    ),
    CategorySpec(
        question_key="has_emergency_lighting",
        slug="emergency_lighting",
        label="Emergency & Exit",
        families=("luminaire",),
        representative_devices=(
            "luminaire.exit_sign",
            "luminaire.exit_sign_single_face_single_arrow",
            "luminaire.emergency_battery_light",
            "luminaire.troffer_2x4_emergency",
            "luminaire.recessed_downlight_emergency",
            "luminaire.wallpack_emergency",
        ),
        description="exit signs, twin-head emergency battery units, and shaded/EM emergency luminaires",
    ),
    CategorySpec(
        question_key="has_lighting_controls_sensors",
        slug="lighting_controls_sensors",
        label="Controls & Sensors",
        families=("control_relay", "sensor"),
        representative_devices=(
            "control_relay.power_pack",
            "control_relay.room_controller",
            "sensor.occupancy_sensor_ceiling",
            "sensor.occupancy_sensor_wall",
            "sensor.daylight_photosensor",
            "sensor.thermostat",
        ),
        description="occupancy/vacancy sensors, daylight photosensors, power packs, room controllers, and thermostats",
    ),
    CategorySpec(
        question_key="has_power_distribution",
        slug="power_distribution",
        label="Power Distribution",
        families=("panelboard", "disconnect", "transformer", "motor_control", "junction_box"),
        representative_devices=(
            "panelboard.panelboard",
            "panelboard.switchboard_switchgear",
            "disconnect.disconnect_switch",
            "transformer.transformer",
            "motor_control.vfd",
            "junction_box.junction_box",
        ),
        description="panelboards, switchgear, disconnects, transformers, motor starters/VFDs, and junction boxes",
    ),
    CategorySpec(
        question_key="has_fire_alarm",
        slug="fire_alarm",
        label="Fire Alarm",
        families=("fire_alarm_device",),
        representative_devices=(
            "fire_alarm_device.smoke_detector",
            "fire_alarm_device.manual_pull_station",
            "fire_alarm_device.horn_and_strobe",
            "fire_alarm_device.fire_alarm_strobe",
            "fire_alarm_device.fire_alarm_control_panel",
            "fire_alarm_device.duct_smoke_detector",
        ),
        description="smoke/heat detectors, manual pull stations, horn/strobes, speakers/strobes, and FACP panels",
    ),
    CategorySpec(
        question_key="has_data_telecom",
        slug="data_telecom",
        label="Data & Telecom",
        families=("data_outlet",),
        representative_devices=(
            "data_outlet.data",
            "data_outlet.wap",
            "data_outlet.telephone_outlet",
            "data_outlet.voice_data_combo",
            "data_outlet.catv_outlet",
            "data_outlet.data_floor",
        ),
        description="data/network jacks, wireless access points (WAP), telephone, voice/data, and CATV outlets",
    ),
    CategorySpec(
        question_key="has_security_cctv",
        slug="security_cctv",
        label="Security & CCTV",
        families=("security_device", "cctv_device"),
        representative_devices=(
            "security_device.card_reader",
            "security_device.door_contact_switch",
            "security_device.request_to_exit",
            "security_device.panic_duress_button",
            "cctv_device.security_camera",
            "cctv_device.camera_mini_dome",
        ),
        description="card readers, door contacts, REX sensors, duress buttons, and CCTV security cameras",
    ),
    CategorySpec(
        question_key="has_audio_visual",
        slug="audio_visual",
        label="Audio / Visual",
        families=("audio_visual_device",),
        representative_devices=(
            "audio_visual_device.speaker",
            "audio_visual_device.intercom",
            "audio_visual_device.intercom_master_station",
            "audio_visual_device.clock_outlet",
        ),
        description="paging/AV speakers, intercom stations, and clock outlets",
    ),
)

CATEGORY_BY_KEY: dict[str, CategorySpec] = {spec.question_key: spec for spec in CATEGORY_SPECS}


@dataclass(frozen=True)
class DecisionConfig:
    """Runtime configuration for OpenRouter Decisions API screening."""

    model: str = DEFAULT_MODEL
    endpoint: str = DEFAULT_ENDPOINT
    api_key_env: str = DEFAULT_API_KEY_ENV
    image_transport: str = DEFAULT_IMAGE_TRANSPORT
    max_side: int = DEFAULT_MAX_SIDE
    """Longest edge of the page image sent to the model; 0 = native page raster."""
    image_format: str = DEFAULT_IMAGE_FORMAT
    jpeg_quality: int = DEFAULT_JPEG_QUALITY
    threshold: float = DEFAULT_THRESHOLD
    category_threshold: float = DEFAULT_CATEGORY_THRESHOLD
    timeout_s: float = 45.0
    max_retries: int = 3
    rate_limit_wait_s: float = DEFAULT_RATE_LIMIT_WAIT_S
    rate_limit_max_retries: int = DEFAULT_RATE_LIMIT_MAX_RETRIES
    response_cache: bool = False
    http_referer: str | None = None
    app_title: str | None = "Construction Calculator Blueprint Screener"
    provider: dict[str, Any] | None = None
    session_id: str | None = None


@dataclass(frozen=True)
class UntaggedPage:
    """One untagged PDF page yielded during ordered traversal."""

    pdf_path: Path
    pdf_sha256: str
    page_index: int  # 0-based
    pdf_page: int    # 1-based
    page_count: int


@dataclass(frozen=True)
class RenderedPage:
    """Bounded deterministic raster rendering of a single PDF page."""

    raw_bytes: bytes
    mime: str
    b64: str
    width: int
    height: int
    sha256: str
    render_dpi: float = 0.0
    """DPI of the raster before any transport downscale."""
    native_width: int = 0
    native_height: int = 0
    """Size of that native raster; ``width``/``height`` are what was sent."""


class OpenRouterAPIError(RuntimeError):
    """HTTP or transport failure returned by OpenRouter Decisions API."""

    def __init__(self, message: str, *, status_code: int | None = None, response_body: str = "") -> None:
        super().__init__(message)
        self.status_code = status_code
        self.response_body = response_body


def load_config_file(path: Path) -> dict[str, Any]:
    """Load a JSON config file mapping configuration option names to values."""
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    if not isinstance(data, dict):
        raise ValueError(f"config file must contain a JSON object: {path}")
    return data


def default_openrouter_env_files() -> tuple[Path, ...]:
    """Return canonical XDG/legacy OpenRouter env files used by the library tagging project."""
    xdg = Path(os.environ.get("XDG_CONFIG_HOME") or (Path.home() / ".config")).expanduser()
    return (
        xdg / "calibre-autonomous-tagger" / "openrouter.env",
        Path.home() / ".config" / "rga" / "openrouter.env",
    )


def read_openrouter_env_file(
    path: Path,
    *,
    key_name: str = DEFAULT_API_KEY_ENV,
    allow_raw_token: bool = False,
) -> str | None:
    """Safely parse ``export OPENROUTER_API_KEY=...`` from an env file without shell eval."""
    location = Path(path).expanduser()
    try:
        if location.is_symlink() and not location.exists():
            return None
        if not location.is_file():
            return None
        lines = location.read_text(encoding="utf-8").splitlines()
    except OSError:
        return None

    non_empty_lines: list[str] = []
    for line_no, line in enumerate(lines, 1):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        non_empty_lines.append(stripped)
        try:
            words = shlex.split(stripped, comments=True, posix=True)
        except ValueError as exc:
            raise RuntimeError(
                f"Invalid syntax in OpenRouter env file {location} on line {line_no}"
            ) from exc
        if not words:
            continue
        if words[0] == "export":
            words = words[1:]
        if len(words) != 1 or "=" not in words[0]:
            continue
        name, value = words[0].split("=", 1)
        if name.strip() == key_name and value.strip():
            return value.strip()

    if allow_raw_token and len(non_empty_lines) == 1 and "=" not in non_empty_lines[0]:
        return non_empty_lines[0].strip()
    return None


def resolve_api_key(
    *,
    api_key: str | None = None,
    api_key_env: str = DEFAULT_API_KEY_ENV,
    api_key_file: Path | None = None,
    default_env_files: Iterable[Path] | None = None,
) -> str:
    """Resolve an OpenRouter API key without ever logging or storing it in outputs."""
    if api_key and api_key.strip():
        return api_key.strip()
    if api_key_file is not None:
        key_path = Path(api_key_file).expanduser()
        if not key_path.is_file():
            raise RuntimeError(f"OpenRouter API key file not found: {api_key_file}")
        val = read_openrouter_env_file(key_path, key_name=api_key_env, allow_raw_token=True)
        if val:
            return val
        raise RuntimeError(f"OpenRouter API key file is empty or missing {api_key_env}: {api_key_file}")
    env_val = os.environ.get(api_key_env, "").strip()
    if env_val:
        return env_val
    candidates = tuple(default_env_files) if default_env_files is not None else default_openrouter_env_files()
    for candidate in candidates:
        val = read_openrouter_env_file(candidate, key_name=api_key_env, allow_raw_token=False)
        if val:
            return val
    raise RuntimeError(
        f"OpenRouter API key not found. Set {api_key_env}, configure "
        "~/.config/calibre-autonomous-tagger/openrouter.env, or pass --api-key-file."
    )


def default_questions(*, minimal: bool = False) -> dict[str, dict[str, Any]]:
    """Build deterministic typed questions for page relevance and symbol classification."""
    questions: dict[str, dict[str, Any]] = {
        "has_relevant_symbols": {
            "type": "noul",
            "instructions": (
                "Does the target blueprint page contain any target electrical, lighting, "
                "emergency/exit, controls/sensor, power distribution, fire alarm, "
                "telecom/data, security/CCTV, or audio/visual symbols (either on a floor/site "
                "plan or inside an electrical symbol legend)?"
            ),
            "criteria": {
                "true": (
                    "One or more electrical or low-voltage device symbols shown in the "
                    "reference sheet appear on the target page."
                ),
                "false": (
                    "No target electrical or low-voltage device symbols appear anywhere on the "
                    "page (for example: blank pages, cover sheets, general notes, panel "
                    "schedules without symbols, or architectural/structural/plumbing/civil/HVAC "
                    "sheets that show none). An architectural life-safety plan with exit signs "
                    "or a reflected ceiling plan with luminaires is true, not false."
                ),
            },
        },
        "page_type": {
            "type": "choice",
            "instructions": "Classify the primary kind of sheet shown on the target blueprint page.",
            "criteria": {
                "electrical_plan": "Floor plan, reflected ceiling plan, roof/site plan, or enlarged plan showing placed electrical or low-voltage device symbols.",
                "symbol_legend": "Electrical, lighting, or fire alarm symbol legend/key sheet defining symbol glyphs and labels.",
                "electrical_diagram_or_schedule": "Single-line riser diagram, panelboard schedule, luminaire schedule, or detail sheet without floor-plan symbol placement.",
                "other_discipline_plan": "Architectural, structural, civil, plumbing, or HVAC mechanical drawing without electrical/low-voltage symbols (a sheet of another discipline that does show target symbols, such as a life-safety plan with exit signs or a reflected ceiling plan with luminaires, is electrical_plan).",
                "text_notes_or_cover": "Cover sheet, drawing index, general notes, specifications, or code compliance text.",
                "blank_or_unreadable": "Blank page, placeholder sheet, or unreadable scan.",
            },
        },
    }
    if minimal:
        return questions

    questions["symbol_density"] = {
        "type": "choice",
        "instructions": "Estimate how densely target electrical/low-voltage symbols appear on the target page.",
        "criteria": {
            "none": "No target electrical or low-voltage symbols are present.",
            "sparse": "Only a few isolated target symbols (roughly 1 to 10).",
            "moderate": "A moderate number of target symbols (roughly 11 to 45).",
            "dense": "Many target symbols across the drawing or symbol legend (more than 45).",
        },
    }
    for spec in CATEGORY_SPECS:
        questions[spec.question_key] = {
            "type": "noul",
            "instructions": (
                f"Does the target blueprint page show any {spec.label.lower()} symbols "
                f"({spec.description})?"
            ),
            "criteria": {
                "true": f"At least one {spec.label.lower()} symbol appears on the target page.",
                "false": f"No {spec.label.lower()} symbols appear on the target page.",
            },
        }
    return questions


def load_questions_file(path: Path) -> dict[str, dict[str, Any]]:
    """Load and lightly validate custom Decisions API questions from a JSON file."""
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    if not isinstance(data, dict) or not data:
        raise ValueError(f"questions file must be a nonempty JSON object: {path}")
    for key, spec in data.items():
        if not isinstance(spec, dict) or spec.get("type") not in ("noul", "choice", "score", "box"):
            raise ValueError(f"invalid question spec for {key!r} in {path}")
        if not isinstance(spec.get("instructions"), str) or not spec["instructions"].strip():
            raise ValueError(f"question {key!r} requires non-empty instructions")
    return data


# ---------------------------------------------------------------------------
# Deterministic symbol reference sheet generation
# ---------------------------------------------------------------------------

_FONT_CANDIDATES = (
    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
    "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
    "/usr/share/fonts/dejavu/DejaVuSans.ttf",
)


def _load_font(size: int, *, bold: bool = False) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    candidates = _FONT_CANDIDATES if bold else _FONT_CANDIDATES[1:] + _FONT_CANDIDATES[:1]
    for path in candidates:
        if os.path.isfile(path):
            try:
                return ImageFont.truetype(path, size=size)
            except OSError:
                continue
    return ImageFont.load_default()


def _find_default_symbol_library() -> Path | None:
    here = Path(__file__).resolve()
    for parent in here.parents:
        candidate = (
            parent
            / "blueprints_and_libraries"
            / "2_component_libraries"
            / "synthetic_catalog_symbols"
        )
        if (candidate / "crops.json").is_file() and (candidate / "crops").is_dir():
            return candidate
    return None


def _short_device_label(device: str) -> str:
    _, variant = device.split(".", 1)
    replacements = (
        ("exit_sign_single_face_single_arrow", "exit 1-arrow"),
        ("emergency_battery_light", "EM battery"),
        ("recessed_downlight_emergency", "EM downlight"),
        ("troffer_2x4_emergency", "EM 2x4 troffer"),
        ("wallpack_emergency", "EM wallpack"),
        ("recessed_downlight", "downlight"),
        ("strip_luminaire", "strip light"),
        ("duplex_weatherproof", "duplex WP"),
        ("duplex_gfci", "duplex GFCI"),
        ("floor_mounted", "floor recept"),
        ("special_purpose", "special recept"),
        ("occupancy_sensor_ceiling", "occ ceil"),
        ("occupancy_sensor_wall", "occ wall"),
        ("occupancy_sensor", "occ switch"),
        ("daylight_photosensor", "daylight"),
        ("switchboard_switchgear", "switchgear"),
        ("disconnect_switch", "disconnect"),
        ("manual_pull_station", "pull station"),
        ("fire_alarm_control_panel", "FACP"),
        ("duct_smoke_detector", "duct smoke"),
        ("fire_alarm_strobe", "strobe"),
        ("smoke_detector", "smoke det"),
        ("horn_and_strobe", "horn/strobe"),
        ("telephone_outlet", "telephone"),
        ("voice_data_combo", "voice/data"),
        ("door_contact_switch", "door contact"),
        ("request_to_exit", "REX"),
        ("panic_duress_button", "duress"),
        ("security_camera", "camera"),
        ("camera_mini_dome", "dome cam"),
        ("intercom_master_station", "intercom mstr"),
        ("clock_outlet", "clock"),
    )
    for old, new in replacements:
        if variant == old:
            return new
    return variant.replace("_", " ")[:18]


def _draw_fallback_glyph(device: str, size: int = 72) -> Image.Image:
    """Draw a clean deterministic schematic fallback icon when crop PNGs are unavailable."""
    img = Image.new("RGB", (size, size), (255, 255, 255))
    draw = ImageDraw.Draw(img)
    cx = cy = size // 2
    r = size // 4
    family, variant = device.split(".", 1)
    ink = (18, 18, 22)
    font = _load_font(12, bold=True)

    if family == "receptacle":
        draw.ellipse((cx - r, cy - r, cx + r, cy + r), outline=ink, width=2)
        draw.line((cx - 6, cy - r, cx - 6, cy + r), fill=ink, width=2)
        draw.line((cx + 6, cy - r, cx + 6, cy + r), fill=ink, width=2)
        if "gfci" in variant:
            draw.text((cx + r + 2, cy - 8), "GFI", fill=ink, font=font)
        elif "weatherproof" in variant:
            draw.text((cx + r + 2, cy - 8), "WP", fill=ink, font=font)
    elif family == "switch":
        draw.text((cx - 10, cy - 10), "$3" if "three" in variant else "$", fill=ink, font=_load_font(22, bold=True))
    elif family == "luminaire":
        if "exit" in variant:
            draw.rectangle((cx - r, cy - 12, cx + r, cy + 12), outline=ink, width=2)
            draw.text((cx - 12, cy - 7), "EX", fill=ink, font=font)
        elif "troffer" in variant or "strip" in variant:
            draw.rectangle((cx - r - 4, cy - 10, cx + r + 4, cy + 10), outline=ink, width=2)
            if "emergency" in variant:
                draw.rectangle((cx - r - 4, cy - 10, cx, cy + 10), fill=ink)
        else:
            draw.ellipse((cx - r, cy - r, cx + r, cy + r), outline=ink, width=2)
            if "emergency" in variant or "battery" in variant:
                draw.pieslice((cx - r, cy - r, cx + r, cy + r), 90, 270, fill=ink)
    elif family == "fire_alarm_device":
        if "pull" in variant or "control_panel" in variant:
            draw.rectangle((cx - r, cy - r, cx + r, cy + r), outline=ink, width=2)
        else:
            draw.ellipse((cx - r, cy - r, cx + r, cy + r), outline=ink, width=2)
        draw.text((cx - 7, cy - 7), "F", fill=ink, font=font)
    elif family == "data_outlet":
        draw.polygon([(cx, cy - r), (cx + r, cy + r), (cx - r, cy + r)], fill=ink)
    elif family in ("panelboard", "disconnect", "transformer", "motor_control"):
        draw.rectangle((cx - r - 2, cy - r + 4, cx + r + 2, cy + r - 4), outline=ink, width=2)
        draw.rectangle((cx - r - 2, cy - r + 4, cx, cy + r - 4), fill=ink)
    else:
        draw.rectangle((cx - r, cy - r, cx + r, cy + r), outline=ink, width=2)
        draw.line((cx - r, cy - r, cx + r, cy + r), fill=ink, width=2)
    return img


def _load_crop_lookup(symbol_library: Path | None) -> dict[str, Path]:
    if symbol_library is None or not (symbol_library / "crops.json").is_file():
        return {}
    data = json.loads((symbol_library / "crops.json").read_text(encoding="utf-8"))
    chosen: dict[str, tuple[int, str, Path]] = {}
    crops_dir = symbol_library / "crops"
    for crop in data.get("crops") or []:
        dev = crop.get("device")
        cid = crop.get("id")
        if not dev or not cid:
            continue
        png = crops_dir / f"{cid}.png"
        if not png.is_file():
            continue
        style = str(crop.get("style") or "")
        rank = 0 if style == "cad_primary" or str(cid).endswith("__s00") else 1
        prev = chosen.get(dev)
        if prev is None or (rank, str(cid)) < (prev[0], prev[1]):
            chosen[dev] = (rank, str(cid), png)
    return {dev: item[2] for dev, item in chosen.items()}


def _fit_crop_tile(path: Path | None, device: str, thumb_size: int = 72) -> Image.Image:
    if path is None or not path.is_file():
        return _draw_fallback_glyph(device, size=thumb_size)
    with Image.open(path) as raw:
        im = raw.convert("RGB")
    pad = 4
    avail = thumb_size - 2 * pad
    scale = min(avail / max(im.width, 1), avail / max(im.height, 1))
    nw = max(1, int(round(im.width * scale)))
    nh = max(1, int(round(im.height * scale)))
    resized = im.resize((nw, nh), Image.Resampling.LANCZOS)
    canvas = Image.new("RGB", (thumb_size, thumb_size), (255, 255, 255))
    canvas.paste(resized, ((thumb_size - nw) // 2, (thumb_size - nh) // 2))
    return canvas


def encode_pil_image(
    image: Image.Image,
    *,
    image_format: str = DEFAULT_IMAGE_FORMAT,
    jpeg_quality: int = DEFAULT_JPEG_QUALITY,
) -> tuple[bytes, str, str]:
    """Deterministically encode a PIL image to ``(raw_bytes, mime, base64)``."""
    fmt = image_format.lower()
    if fmt in ("jpg", "jpeg"):
        fmt = "jpeg"
    elif fmt != "png":
        raise ValueError(f"unsupported image format {image_format!r} (expected jpeg or png)")
    rgb = image if image.mode == "RGB" else image.convert("RGB")
    buf = io.BytesIO()
    if fmt == "jpeg":
        rgb.save(buf, format="JPEG", quality=int(jpeg_quality), optimize=True)
        mime = "image/jpeg"
    else:
        rgb.save(buf, format="PNG", compress_level=6)
        mime = "image/png"
    raw = buf.getvalue()
    return raw, mime, base64.b64encode(raw).decode("ascii")


def build_symbol_reference_sheet(
    *,
    symbol_library: Path | None = None,
    width: int = 1400,
    image_format: str = "png",
    jpeg_quality: int = 90,
) -> tuple[Image.Image, bytes, str, str]:
    """Compose all 10 target symbol categories onto one deterministic reference sheet."""
    lib_dir = symbol_library if symbol_library is not None else _find_default_symbol_library()
    crop_lookup = _load_crop_lookup(lib_dir)

    cols = 6
    margin = 16
    gutter = 10
    header_h = 34
    cat_header_h = 22
    thumb_size = 72
    tile_h = thumb_size + 24
    tile_w = (width - 2 * margin - (cols - 1) * gutter) // cols

    rows_height = header_h + margin
    cat_rows: list[tuple[CategorySpec, int]] = []
    for spec in CATEGORY_SPECS:
        n_rows = max(1, (len(spec.representative_devices) + cols - 1) // cols)
        cat_rows.append((spec, n_rows))
        rows_height += cat_header_h + n_rows * tile_h + 10
    total_h = rows_height + margin

    sheet = Image.new("RGB", (width, total_h), (255, 255, 255))
    draw = ImageDraw.Draw(sheet)
    title_font = _load_font(16, bold=True)
    cat_font = _load_font(13, bold=True)
    label_font = _load_font(11, bold=False)

    draw.rectangle((0, 0, width, header_h), fill=(26, 32, 44))
    draw.text(
        (margin, 8),
        "TARGET ELECTRICAL & LOW-VOLTAGE BLUEPRINT SYMBOLS (REFERENCE SHEET)",
        fill=(255, 255, 255),
        font=title_font,
    )

    y = header_h + margin
    for spec, n_rows in cat_rows:
        draw.rectangle((margin, y, width - margin, y + cat_header_h - 2), fill=(237, 242, 247))
        draw.text((margin + 6, y + 3), f"{spec.label} ({spec.question_key})", fill=(26, 32, 44), font=cat_font)
        y += cat_header_h
        for idx, dev in enumerate(spec.representative_devices):
            col = idx % cols
            row = idx // cols
            tx = margin + col * (tile_w + gutter)
            ty = y + row * tile_h
            draw.rectangle((tx, ty, tx + tile_w, ty + tile_h - 4), outline=(210, 216, 224), width=1)
            thumb = _fit_crop_tile(crop_lookup.get(dev), dev, thumb_size=thumb_size)
            sheet.paste(thumb, (tx + (tile_w - thumb_size) // 2, ty + 2))
            lbl = _short_device_label(dev)
            draw.text((tx + 6, ty + thumb_size + 4), lbl, fill=(30, 34, 40), font=label_font)
        y += n_rows * tile_h + 10

    raw, mime, b64 = encode_pil_image(sheet, image_format=image_format, jpeg_quality=jpeg_quality)
    return sheet, raw, mime, b64


def load_example_sheets(
    paths: Iterable[Path],
    *,
    max_side: int = 1600,
    image_format: str = "png",
    jpeg_quality: int = 90,
) -> list[dict[str, str]]:
    """Load user-supplied reference image sheets deterministically."""
    examples: list[dict[str, str]] = []
    for path in paths:
        with Image.open(Path(path)) as raw:
            im = raw.convert("RGB")
        longest = max(im.width, im.height)
        if longest > max_side:
            scale = max_side / float(longest)
            im = im.resize(
                (max(1, int(round(im.width * scale))), max(1, int(round(im.height * scale)))),
                Image.Resampling.LANCZOS,
            )
        raw_bytes, mime, b64 = encode_pil_image(im, image_format=image_format, jpeg_quality=jpeg_quality)
        examples.append({
            "mime": mime,
            "b64": b64,
            "sha256": hashlib.sha256(raw_bytes).hexdigest(),
        })
    return examples


# ---------------------------------------------------------------------------
# Cache-optimal request builder
# ---------------------------------------------------------------------------

def _image_url_part(mime: str, b64: str) -> dict[str, Any]:
    return {"type": "image_url", "image_url": {"url": f"data:{mime};base64,{b64}"}}


def _asset_format(mime: str) -> str:
    return "png" if mime == "image/png" else "jpeg"


def build_decisions_payload(
    *,
    model: str,
    questions: dict[str, dict[str, Any]],
    example_images: list[dict[str, str]],
    page_image_b64: str,
    page_mime: str,
    instructions: str = STATIC_INSTRUCTIONS,
    image_transport: str = DEFAULT_IMAGE_TRANSPORT,
    session_id: str | None = None,
    provider: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Construct a prefix-cache-friendly Decisions API payload.

    Every static field precedes the single variable target page at the end of
    ``state`` (and at the end of ``assets`` when ``image_transport == 'assets'``).
    Zero filename, PDF path, page number, or annotation context is included.
    """
    if image_transport not in SUPPORTED_IMAGE_TRANSPORTS:
        raise ValueError(
            f"unsupported image_transport {image_transport!r}; "
            f"expected one of {SUPPORTED_IMAGE_TRANSPORTS}"
        )

    payload: dict[str, Any] = {
        "model": model,
        "questions": questions,
    }
    if session_id:
        payload["session_id"] = session_id
    if provider:
        payload["provider"] = provider

    state: list[Any] = [instructions]
    if image_transport == "state_image_url":
        for ex in example_images:
            state.append(_image_url_part(ex["mime"], ex["b64"]))
        state.append(TARGET_PAGE_MARKER)
        state.append(_image_url_part(page_mime, page_image_b64))
        payload["state"] = state
    else:
        assets: dict[str, dict[str, str]] = {}
        for idx, ex in enumerate(example_images):
            key = f"ref_symbols_{idx}"
            assets[key] = {
                "type": "image",
                "format": _asset_format(ex["mime"]),
                "data_base64": ex["b64"],
            }
            state.append(key)
        state.append(TARGET_PAGE_MARKER)
        state.append("target_page")
        assets["target_page"] = {
            "type": "image",
            "format": _asset_format(page_mime),
            "data_base64": page_image_b64,
        }
        payload["state"] = state
        payload["assets"] = assets

    return payload


def serialize_decisions_payload(payload: dict[str, Any]) -> str:
    """Serialize payload preserving exact insertion order for prefix-cache stability."""
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":"))


def prompt_prefix_fingerprint(
    *,
    model: str,
    questions: dict[str, dict[str, Any]],
    example_images: list[dict[str, str]],
    instructions: str = STATIC_INSTRUCTIONS,
    image_transport: str = DEFAULT_IMAGE_TRANSPORT,
) -> str:
    """Short deterministic SHA256 digest of all static request prefix components."""
    prefix_obj = {
        "model": model,
        "questions": questions,
        "instructions": instructions,
        "image_transport": image_transport,
        "example_hashes": [
            ex.get("sha256") or hashlib.sha256(ex["b64"].encode("ascii")).hexdigest()
            for ex in example_images
        ],
    }
    raw = json.dumps(prefix_obj, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(raw).hexdigest()[:16]


# ---------------------------------------------------------------------------
# Read-only label inspection & untagged page iterator
# ---------------------------------------------------------------------------

def is_page_tagged(page_data: dict[str, Any] | None) -> bool:
    """True only when a page is explicitly marked complete or verified symbol-free.

    Partial/positive-only pages (even with unverified boxes or ``vlm_assessment``)
    return False so they are still screened.
    """
    if not isinstance(page_data, dict):
        return False
    if page_data.get("verified_no_symbols") is True:
        return True
    if page_data.get("annotation_completeness_verified") is True:
        return True
    if page_data.get("page_complete") is True:
        return True
    if page_data.get("annotation_completeness") == "complete":
        return True
    if page_data.get("annotation_scope") in ("verified_no_symbols", "exhaustive_electrical"):
        return True
    return False


def _tagged_reason(page_data: dict[str, Any]) -> str:
    if page_data.get("verified_no_symbols") is True:
        return "verified_no_symbols"
    return "complete"


def _file_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _safe_read_json(path: Path) -> dict[str, Any] | None:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    return data if isinstance(data, dict) else None


def _candidate_label_folders(pdf_path: Path, *, store: Path | None = None) -> list[Path]:
    resolved_pdf = pdf_path.resolve()
    prefix = label_store.SAFE.sub("_", resolved_pdf.stem)[:48]
    roots: list[Path] = []
    if store is not None:
        roots.extend(label_store.store_roots(Path(store).resolve()))
    elif os.environ.get("BPS_LABELS_DIR"):
        roots.extend(label_store.store_roots(Path(os.environ["BPS_LABELS_DIR"]).expanduser().resolve()))
    roots.extend(label_store._drawing_label_dirs(resolved_pdf))

    seen: set[Path] = set()
    folders: list[Path] = []
    for root in roots:
        if not root.is_dir():
            continue
        for candidate in sorted(root.glob(f"{prefix}_*")):
            if candidate.is_dir() and candidate not in seen:
                seen.add(candidate)
                folders.append(candidate)
    return folders


def pdf_sha256_fast(pdf_path: Path, *, store: Path | None = None) -> str:
    """Return PDF SHA256, reusing a verified ``document.json`` entry when stat matches."""
    resolved = pdf_path.resolve()
    stat = resolved.stat()
    for folder in _candidate_label_folders(resolved, store=store):
        meta = _safe_read_json(folder / label_store.DOCUMENT_FILE)
        if not meta:
            continue
        meta_source = meta.get("source")
        if not meta_source:
            continue
        try:
            if Path(meta_source).resolve() != resolved:
                continue
        except OSError:
            continue
        if (meta.get("size"), meta.get("mtime_ns")) == (stat.st_size, stat.st_mtime_ns):
            sha = meta.get("sha256")
            if isinstance(sha, str) and len(sha) == 64:
                return sha
    return _file_sha256(resolved)


def _find_label_folders_readonly(
    pdf_path: Path,
    pdf_sha256: str,
    *,
    store: Path | None = None,
) -> list[Path]:
    resolved = pdf_path.resolve()
    candidates: list[Path] = []
    effective_store: Path | None = None
    if store is not None:
        effective_store = Path(store).resolve()
    elif os.environ.get("BPS_LABELS_DIR"):
        effective_store = Path(os.environ["BPS_LABELS_DIR"]).expanduser().resolve()

    if effective_store is not None:
        candidates.append(label_store.document_folder(effective_store, resolved, pdf_sha256))
    candidates.append(label_store.labels_folder_beside(resolved, pdf_sha256))

    # Also match exact folder name across store roots if PDF lives outside 1_blueprints
    folder_name = label_store.doc_folder_name(resolved, pdf_sha256)
    if effective_store is not None:
        for root in label_store.store_roots(effective_store):
            candidates.append(root / folder_name)

    seen: set[Path] = set()
    existing: list[Path] = []
    for folder in candidates:
        rf = folder.resolve()
        if rf not in seen and rf.is_dir():
            seen.add(rf)
            existing.append(rf)
    return existing


def load_tagged_pages_for_pdf(
    pdf_path: Path,
    pdf_sha256: str,
    *,
    store: Path | None = None,
) -> dict[int, str]:
    """Purely read-only lookup of tagged 1-based pages for ``pdf_path``.

    Never triggers legacy file conversion, directory creation, or file locking,
    and discards all box/assessment details—returning only ``{pdf_page: reason}``.
    """
    tagged: dict[int, str] = {}
    prefix = label_store.json_prefix(pdf_path)
    legacy_re = re.compile(r"_p(\d{4,5})\.json$")

    for folder in _find_label_folders_readonly(pdf_path, pdf_sha256, store=store):
        label_files = [folder / f"{prefix}{document_labels.SUFFIX}"]
        label_files.extend(
            p for p in sorted(folder.glob(f"*{document_labels.SUFFIX}")) if p != label_files[0]
        )
        for lf in label_files:
            if not lf.is_file():
                continue
            data = _safe_read_json(lf)
            if not data or data.get("kind") != document_labels.KIND:
                continue
            pages = data.get("pages")
            if not isinstance(pages, dict):
                continue
            for page_key, page_data in pages.items():
                try:
                    page_num = int(page_key)
                except (TypeError, ValueError):
                    continue
                if is_page_tagged(page_data):
                    tagged[page_num] = _tagged_reason(page_data)

        for legacy_path in sorted(folder.glob("*_p*.json")):
            match = legacy_re.search(legacy_path.name)
            if not match or not legacy_path.is_file():
                continue
            page_num = int(match.group(1))
            if page_num in tagged:
                continue
            page_data = _safe_read_json(legacy_path)
            if is_page_tagged(page_data):
                tagged[page_num] = _tagged_reason(page_data)
    return tagged


def _pdfs_from_start(pdfs: list[Path], start_at: str | Path | None) -> list[Path]:
    """The sorted walk from ``start_at`` onwards.

    ``start_at`` is a PDF path (absolute or relative) or just a file name. A
    run that stopped half-way is resumed by naming the document it reached
    instead of rebuilding an explicit list of every remaining file.
    """
    if start_at is None:
        return pdfs
    wanted = Path(start_at).expanduser()
    if wanted.is_file():
        target = wanted.resolve()
        for index, pdf in enumerate(pdfs):
            if pdf == target:
                return pdfs[index:]
    name = wanted.name.casefold()
    matches = [i for i, pdf in enumerate(pdfs) if pdf.name.casefold() == name]
    if len(matches) == 1:
        return pdfs[matches[0]:]
    if not matches:
        raise ValueError(f"--start-at {wanted} is not among the discovered PDFs")
    raise ValueError(f"--start-at {wanted} matches {len(matches)} PDFs; give a full path")


def discover_input_pdfs(
    inputs: list[Path] | None = None,
    *,
    blueprints_dir: Path | None = None,
    include_evaluation: bool = False,
    start_at: str | Path | None = None,
) -> list[Path]:
    """Discover PDFs from explicit inputs or a ``1_blueprints`` root.

    ``start_at`` trims the sorted walk to begin at that document.
    """
    if not inputs:
        bp_root = Path(blueprints_dir) if blueprints_dir is not None else label_store.default_store()
        sets = blueprint_sets(bp_root)
        pdfs = list(sets.pdfs("train"))
        if include_evaluation:
            pdfs.extend(sets.pdfs("evaluation"))
        deduped = sorted(dict.fromkeys(p.resolve() for p in pdfs))
        if not deduped:
            raise ValueError(f"no PDFs found in {bp_root}")
        return _pdfs_from_start(deduped, start_at)

    found: set[Path] = set()
    for item in inputs:
        p = Path(item).expanduser()
        if p.is_file() and p.suffix.casefold() == ".pdf":
            found.add(p.resolve())
        elif p.is_dir():
            if (p / "devices").is_dir() or (p / "evaluation").is_dir() or p.name == "1_blueprints":
                sets = blueprint_sets(p)
                found.update(pdf.resolve() for pdf in sets.pdfs("train"))
                if include_evaluation:
                    found.update(pdf.resolve() for pdf in sets.pdfs("evaluation"))
            else:
                found.update(
                    f.resolve()
                    for f in p.rglob("*")
                    if f.is_file() and f.suffix.casefold() == ".pdf"
                )
        else:
            raise ValueError(f"not an existing PDF or directory: {item}")
    if not found:
        raise ValueError("no PDFs found")
    return _pdfs_from_start(sorted(found), start_at)


def iter_untagged_pages(
    pdfs: Iterable[Path],
    *,
    store: Path | None = None,
    start_page: int = 1,
    max_pages_per_pdf: int | None = None,
    completed_keys: set[tuple[str, int]] | None = None,
    on_error: Callable[[str], None] | None = None,
    include_tagged: bool = False,
    only_pages: dict[Path, set[int]] | None = None,
) -> Iterator[UntaggedPage]:
    """Yield untagged pages page-by-page starting from ``start_page`` (1-based).

    ``include_tagged`` also yields pages already marked verified/complete
    (calibration against human ground truth). ``only_pages`` maps a resolved
    PDF path to the 1-based pages to yield; other PDFs and pages are skipped.
    """
    first_page = max(1, int(start_page))
    seen_completed = completed_keys or set()
    wanted = (
        {Path(k).resolve(): {int(p) for p in v} for k, v in only_pages.items()}
        if only_pages is not None
        else None
    )
    for pdf in pdfs:
        resolved = Path(pdf).resolve()
        if wanted is not None and resolved not in wanted:
            continue
        try:
            sha = pdf_sha256_fast(resolved, store=store)
            tagged = load_tagged_pages_for_pdf(resolved, sha, store=store)
            with pymupdf.open(resolved) as doc:
                if not doc.is_pdf or doc.needs_pass:
                    continue
                page_count = len(doc)
        except Exception as exc:
            if on_error is not None:
                on_error(f"{resolved.name}: {type(exc).__name__}: {exc}")
            continue
        yielded_for_pdf = 0
        for pdf_page in range(first_page, page_count + 1):
            if max_pages_per_pdf is not None and yielded_for_pdf >= max_pages_per_pdf:
                break
            if wanted is not None and pdf_page not in wanted[resolved]:
                continue
            if pdf_page in tagged and not include_tagged:
                continue
            page_index = pdf_page - 1
            if (sha, page_index) in seen_completed:
                continue
            yielded_for_pdf += 1
            yield UntaggedPage(
                pdf_path=resolved,
                pdf_sha256=sha,
                page_index=page_index,
                pdf_page=pdf_page,
                page_count=page_count,
            )


# ---------------------------------------------------------------------------
# Bounded clean PDF rasterizer
# ---------------------------------------------------------------------------

def render_clean_pdf_page(
    pdf_path: Path,
    page_index: int,
    *,
    max_side: int = DEFAULT_MAX_SIDE,
    dpi: float = DEFAULT_PAGE_DPI,
    image_format: str = DEFAULT_IMAGE_FORMAT,
    jpeg_quality: int = DEFAULT_JPEG_QUALITY,
    doc: Any = None,
) -> RenderedPage:
    """Render one PDF page cleanly, without annotations or boxes.

    The page is rasterized at the browser annotator's own scale
    (``page_render_scale``: ``dpi`` clamped by the page pixel budget), so the
    model sees the same drawing the human labeler sees. ``max_side`` then only
    limits the copy sent over the wire; 0 keeps native resolution.
    """
    own_doc = doc is None
    handle = pymupdf.open(pdf_path) if own_doc else doc
    try:
        page = handle[page_index]
        rect = page.rect * page.rotation_matrix
        scale = page_render_scale(float(rect.width), float(rect.height), dpi)
        pix = page.get_pixmap(matrix=pymupdf.Matrix(scale, scale), alpha=False)
        img = Image.frombytes("RGB", (pix.width, pix.height), pix.samples)
    finally:
        if own_doc:
            handle.close()

    native_width, native_height = img.width, img.height
    if max_side and max(native_width, native_height) > max_side:
        ratio = float(max_side) / float(max(native_width, native_height))
        img = img.resize(
            (max(1, round(native_width * ratio)), max(1, round(native_height * ratio))),
            Image.LANCZOS,
        )

    raw, mime, b64 = encode_pil_image(img, image_format=image_format, jpeg_quality=jpeg_quality)
    return RenderedPage(
        raw_bytes=raw,
        mime=mime,
        b64=b64,
        width=img.width,
        height=img.height,
        sha256=hashlib.sha256(raw).hexdigest(),
        render_dpi=round(scale * 72.0, 3),
        native_width=native_width,
        native_height=native_height,
    )


# ---------------------------------------------------------------------------
# OpenRouter Decisions HTTP client & response normalization
# ---------------------------------------------------------------------------

_RATE_LIMIT_PHRASES = (
    "rate limit",
    "rate_limit",
    "too many requests",
    "resource_exhausted",
    "quota exceeded",
    "requests per minute",
)


def _is_rate_limit_error(status_code: int, payload: dict[str, Any] | None, text: str) -> bool:
    if status_code in (401, 402, 403):
        return False
    if status_code == 429:
        return True
    if isinstance(payload, dict) and payload.get("error"):
        err = payload["error"]
        if isinstance(err, dict):
            if err.get("code") == 429 or err.get("status") == 429:
                return True
            msg = " ".join(str(err.get(k) or "") for k in ("message", "status", "type")).lower()
        else:
            msg = str(err).lower()
        if any(phrase in msg for phrase in _RATE_LIMIT_PHRASES):
            return True
    if status_code in (503, 529):
        lower = (text or "").lower()
        if any(phrase in lower for phrase in _RATE_LIMIT_PHRASES):
            return True
    return False


def _is_content_filter_error(exc: OpenRouterAPIError) -> bool:
    """True when HTTP 403 came from OpenRouter's secret/content filter rather than auth."""
    if exc.status_code != 403:
        return False
    msg = f"{exc.response_body}\n{exc}".lower()
    return any(marker in msg for marker in ("content filter", "[secret:", "blocked by"))


def _is_fatal_auth_error(exc: OpenRouterAPIError) -> bool:
    """True for account/auth/billing failures (401/402/auth-403) that should abort a run."""
    if exc.status_code in (401, 402):
        return True
    if exc.status_code == 403:
        return not _is_content_filter_error(exc)
    return False


class OpenRouterDecisionsClient:
    """Resilient HTTP client for ``POST https://openrouter.ai/api/alpha/decisions``."""

    def __init__(
        self,
        *,
        api_key: str,
        endpoint: str = DEFAULT_ENDPOINT,
        timeout_s: float = 45.0,
        max_retries: int = 3,
        rate_limit_wait_s: float = DEFAULT_RATE_LIMIT_WAIT_S,
        rate_limit_max_retries: int = DEFAULT_RATE_LIMIT_MAX_RETRIES,
        response_cache: bool = False,
        http_referer: str | None = None,
        app_title: str | None = None,
        session: requests.Session | None = None,
        on_rate_limit: Callable[[float, int, int, str], None] | None = None,
    ) -> None:
        self._api_key = api_key
        self.endpoint = endpoint
        self.timeout_s = float(timeout_s)
        self.max_retries = max(0, int(max_retries))
        self.rate_limit_wait_s = max(0.0, float(rate_limit_wait_s))
        self.rate_limit_max_retries = max(0, int(rate_limit_max_retries))
        self.response_cache = bool(response_cache)
        self.http_referer = http_referer
        self.app_title = app_title
        self._session = session or requests.Session()
        self._owns_session = session is None
        self.on_rate_limit = on_rate_limit
        self._cooldown_lock = threading.Lock()
        self._cooldown_until = 0.0

    def close(self) -> None:
        if self._owns_session:
            self._session.close()

    def __enter__(self) -> "OpenRouterDecisionsClient":
        return self

    def __exit__(self, *_exc: object) -> None:
        self.close()

    def _headers(self) -> dict[str, str]:
        headers = {
            "Authorization": f"Bearer {self._api_key}",
            "Content-Type": "application/json",
        }
        if self.http_referer:
            headers["HTTP-Referer"] = self.http_referer
        if self.app_title:
            headers["X-Title"] = self.app_title
        if self.response_cache:
            headers["X-OpenRouter-Cache"] = "true"
        return headers

    def _wait_cooldown_if_active(self, waited_until: float) -> float:
        with self._cooldown_lock:
            target = self._cooldown_until
        if target > waited_until:
            remaining = target - time.monotonic()
            if remaining > 0:
                time.sleep(remaining)
            return target
        return waited_until

    def _sleep_for_rate_limit(self, wait_s: float, attempt: int, reason: str) -> float:
        with self._cooldown_lock:
            target = max(self._cooldown_until, time.monotonic() + wait_s)
            self._cooldown_until = target
        if self.on_rate_limit is not None:
            self.on_rate_limit(wait_s, attempt, self.rate_limit_max_retries, reason)
        if wait_s > 0:
            time.sleep(wait_s)
        return target

    def _compute_rate_limit_wait(self, retry_after_header: str | None) -> float:
        retry_after_s = 0.0
        if retry_after_header is not None:
            try:
                retry_after_s = max(0.0, float(retry_after_header))
            except ValueError:
                retry_after_s = 0.0
        return max(self.rate_limit_wait_s, retry_after_s)

    def decide(self, payload: dict[str, Any]) -> tuple[dict[str, Any], float]:
        """Submit one Decisions API payload, returning ``(response_json, latency_ms)``."""
        body = serialize_decisions_payload(payload).encode("utf-8")
        headers = self._headers()
        attempt = 0
        rate_limit_attempts = 0
        waited_until = 0.0
        while True:
            waited_until = self._wait_cooldown_if_active(waited_until)
            with self._cooldown_lock:
                cooldown_snapshot = self._cooldown_until
            t0 = time.monotonic()
            try:
                resp = self._session.post(
                    self.endpoint,
                    data=body,
                    headers=headers,
                    timeout=self.timeout_s,
                )
            except (requests.Timeout, requests.ConnectionError) as exc:
                if attempt >= self.max_retries:
                    raise OpenRouterAPIError(
                        f"OpenRouter request failed after {attempt + 1} attempts: {type(exc).__name__}"
                    ) from exc
                time.sleep(min(8.0, 0.75 * (2 ** attempt)))
                attempt += 1
                continue

            latency_ms = round((time.monotonic() - t0) * 1000.0, 2)
            parsed_json: dict[str, Any] | None = None
            if resp.status_code == 200:
                try:
                    raw_obj = resp.json()
                except ValueError as exc:
                    raise OpenRouterAPIError(
                        "OpenRouter returned invalid JSON",
                        status_code=resp.status_code,
                        response_body=(resp.text or "")[:500].replace(self._api_key, "[redacted]"),
                    ) from exc
                if not isinstance(raw_obj, dict):
                    raise OpenRouterAPIError(
                        "OpenRouter returned non-object JSON",
                        status_code=resp.status_code,
                    )
                parsed_json = raw_obj
                if not parsed_json.get("error"):
                    with self._cooldown_lock:
                        if self._cooldown_until == cooldown_snapshot:
                            self._cooldown_until = 0.0
                    return parsed_json, latency_ms
            else:
                try:
                    raw_obj = resp.json()
                    if isinstance(raw_obj, dict):
                        parsed_json = raw_obj
                except ValueError:
                    parsed_json = None

            raw_text = resp.text or ""
            if _is_rate_limit_error(resp.status_code, parsed_json, raw_text):
                if self.rate_limit_max_retries > 0 and rate_limit_attempts >= self.rate_limit_max_retries:
                    snippet = raw_text[:500].replace(self._api_key, "[redacted]")
                    raise OpenRouterAPIError(
                        f"OpenRouter Decisions API rate limit exceeded after {rate_limit_attempts} waits: {snippet}",
                        status_code=resp.status_code,
                        response_body=snippet,
                    )
                rate_limit_attempts += 1
                wait_s = self._compute_rate_limit_wait(resp.headers.get("Retry-After"))
                err_msg = ""
                if isinstance(parsed_json, dict) and isinstance(parsed_json.get("error"), dict):
                    err_msg = str(parsed_json["error"].get("message") or "")
                reason = err_msg or f"HTTP {resp.status_code}"
                waited_until = self._sleep_for_rate_limit(wait_s, rate_limit_attempts, reason)
                continue

            err_code = None
            if isinstance(parsed_json, dict) and isinstance(parsed_json.get("error"), dict):
                err_code = parsed_json["error"].get("code")
            transient_server = resp.status_code >= 500 or (
                isinstance(err_code, int) and err_code >= 500
            )
            if transient_server and attempt < self.max_retries:
                retry_after = resp.headers.get("Retry-After")
                try:
                    delay = float(retry_after) if retry_after is not None else min(10.0, 0.75 * (2 ** attempt))
                except ValueError:
                    delay = min(10.0, 0.75 * (2 ** attempt))
                time.sleep(max(0.05, delay))
                attempt += 1
                continue

            snippet = raw_text[:500].replace(self._api_key, "[redacted]")
            raise OpenRouterAPIError(
                f"OpenRouter Decisions API returned HTTP {resp.status_code}: {snippet}",
                status_code=resp.status_code,
                response_body=snippet,
            )


def _clamp01(value: Any) -> float | None:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    f = float(value)
    if f != f:  # NaN
        return None
    return max(0.0, min(1.0, f))


def extract_noul_probability(answer: Any) -> float | None:
    """Normalize any OpenRouter/System-One ``noul`` answer variant into P(true)."""
    direct = _clamp01(answer)
    if direct is not None:
        return direct
    if not isinstance(answer, dict):
        return None

    for key in ("noul", "yes"):
        prob = _clamp01(answer.get(key))
        if prob is not None:
            return prob

    probs = answer.get("probabilities")
    if isinstance(probs, dict):
        for tkey in ("true", "True", True, "yes", "Yes"):
            if tkey in probs:
                prob = _clamp01(probs[tkey])
                if prob is not None:
                    return prob
        for fkey in ("false", "False", False, "no", "No"):
            if fkey in probs:
                prob = _clamp01(probs[fkey])
                if prob is not None:
                    return 1.0 - prob

    prob = _clamp01(answer.get("probability"))
    val = answer.get("value")
    if prob is not None:
        if val is False or (isinstance(val, str) and val.strip().lower() in ("false", "no")):
            return 1.0 - prob
        return prob
    if isinstance(val, bool):
        return 1.0 if val else 0.0
    return None


def extract_choice_answer(answer: Any) -> tuple[str | None, dict[str, float], float | None]:
    """Normalize a ``choice`` answer into ``(selected, probabilities, confidence)``."""
    if not isinstance(answer, dict):
        return (str(answer) if isinstance(answer, str) else None), {}, None
    probs_raw = answer.get("probabilities")
    probs: dict[str, float] = {}
    if isinstance(probs_raw, dict):
        for k, v in probs_raw.items():
            fv = _clamp01(v)
            if fv is not None:
                probs[str(k)] = fv

    selected: str | None = None
    for key in ("choice", "selected", "value"):
        val = answer.get(key)
        if isinstance(val, str) and val:
            selected = val
            break
    if selected is None and probs:
        selected = max(probs.items(), key=lambda item: item[1])[0]

    confidence = _clamp01(answer.get("confidence"))
    if confidence is None:
        confidence = _clamp01(answer.get("probability"))
    if confidence is None and selected is not None and selected in probs:
        confidence = probs[selected]
    return selected, probs, confidence


def normalize_usage(usage: Any) -> dict[str, Any]:
    """Normalize token and cost usage fields across OpenRouter provider shapes."""
    if not isinstance(usage, dict):
        return {"input_tokens": 0, "output_tokens": 0, "cached_tokens": 0, "cost": None}
    input_tokens = usage.get("input_tokens")
    if input_tokens is None:
        input_tokens = usage.get("prompt_tokens", 0)
    output_tokens = usage.get("output_tokens")
    if output_tokens is None:
        output_tokens = usage.get("completion_tokens", 0)
    cached_tokens = usage.get("cached_tokens")
    if cached_tokens is None:
        details = usage.get("prompt_tokens_details") or usage.get("input_tokens_details") or {}
        if isinstance(details, dict):
            cached_tokens = details.get("cached_tokens", 0)
    return {
        "input_tokens": int(input_tokens or 0),
        "output_tokens": int(output_tokens or 0),
        "cached_tokens": int(cached_tokens or 0),
        "cost": float(usage["cost"]) if isinstance(usage.get("cost"), (int, float)) else None,
    }


def summarize_page_decision(
    *,
    page: UntaggedPage,
    rendered: RenderedPage,
    response: dict[str, Any],
    model: str,
    prompt_prefix_fp: str,
    threshold: float = DEFAULT_THRESHOLD,
    category_threshold: float = DEFAULT_CATEGORY_THRESHOLD,
    latency_ms: float | None = None,
    cache_deduped_from: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Build a structured JSONL decision record for one screened PDF page."""
    answers = response.get("answers") if isinstance(response.get("answers"), dict) else {}
    has_rel_prob = extract_noul_probability(answers.get("has_relevant_symbols"))
    has_rel = (has_rel_prob >= threshold) if has_rel_prob is not None else None

    page_type, page_type_probs, page_type_conf = extract_choice_answer(answers.get("page_type"))
    symbol_density, symbol_density_probs, _ = extract_choice_answer(answers.get("symbol_density"))

    categories: dict[str, dict[str, Any]] = {}
    detected_categories: list[str] = []
    detected_families: list[str] = []
    seen_families: set[str] = set()
    for spec in CATEGORY_SPECS:
        if spec.question_key not in answers:
            continue
        prob = extract_noul_probability(answers.get(spec.question_key))
        present = (prob >= category_threshold) if prob is not None else None
        categories[spec.slug] = {
            "question_key": spec.question_key,
            "probability": round(prob, 6) if prob is not None else None,
            "present": present,
        }
        if present:
            detected_categories.append(spec.slug)
            for fam in spec.families:
                if fam not in seen_families:
                    seen_families.add(fam)
                    detected_families.append(fam)

    return {
        "format_version": 1,
        "source_pdf": str(page.pdf_path),
        "source_pdf_sha256": page.pdf_sha256,
        "page_index": page.page_index,
        "pdf_page": page.pdf_page,
        "page_count": page.page_count,
        "image_sha256": rendered.sha256,
        "image_width": rendered.width,
        "image_height": rendered.height,
        "image_dpi": rendered.render_dpi,
        "image_native_width": rendered.native_width,
        "image_native_height": rendered.native_height,
        "requested_model": model,
        "model": response.get("model") or model,
        "provider": response.get("provider"),
        "response_id": response.get("id"),
        "prompt_prefix_fingerprint": prompt_prefix_fp,
        "has_relevant_symbols_prob": round(has_rel_prob, 6) if has_rel_prob is not None else None,
        "has_relevant_symbols": has_rel,
        "page_type": page_type,
        "page_type_confidence": round(page_type_conf, 6) if page_type_conf is not None else None,
        "page_type_probabilities": page_type_probs,
        "symbol_density": symbol_density,
        "symbol_density_probabilities": symbol_density_probs,
        "categories": categories,
        "detected_categories": detected_categories,
        "detected_families": detected_families,
        "answers": answers,
        "usage": normalize_usage(response.get("usage")),
        "latency_ms": latency_ms,
        "cache_deduped_from": cache_deduped_from,
        "verified_no_symbols": False,
        "eligible_as_supervised_negative": False,
        "decided_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    }


# ---------------------------------------------------------------------------
# Resumable JSONL store & annotator.web page-presence exporter
# ---------------------------------------------------------------------------

def load_completed_decisions(
    jsonl_path: Path,
    *,
    model: str | None = None,
    prompt_fingerprint: str | None = None,
) -> tuple[set[tuple[str, int]], dict[str, dict[str, Any]]]:
    """Read prior decision records for resume and identical-page deduplication."""
    completed: set[tuple[str, int]] = set()
    by_image_sha: dict[str, dict[str, Any]] = {}
    path = Path(jsonl_path)
    if not path.is_file():
        return completed, by_image_sha
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            row = json.loads(line)
        except ValueError:
            continue
        if not isinstance(row, dict):
            continue
        if model and row.get("requested_model") != model and row.get("model") != model:
            continue
        if prompt_fingerprint and row.get("prompt_prefix_fingerprint") != prompt_fingerprint:
            continue
        sha = row.get("source_pdf_sha256")
        idx = row.get("page_index")
        if isinstance(sha, str) and type(idx) is int:
            completed.add((sha, idx))
        img_sha = row.get("image_sha256")
        if isinstance(img_sha, str) and isinstance(row.get("answers"), dict):
            by_image_sha[img_sha] = row
    return completed, by_image_sha


def append_decision_record(jsonl_path: Path, record: dict[str, Any]) -> None:
    """Append one JSONL record durably."""
    path = Path(jsonl_path)
    path.parent.mkdir(parents=True, exist_ok=True)
    line = (json.dumps(record, ensure_ascii=False) + "\n").encode("utf-8")
    with path.open("ab") as handle:
        handle.write(line)
        handle.flush()
        os.fsync(handle.fileno())


def _write_json_atomic(path: Path, data: dict[str, Any], *, overwrite: bool = False) -> None:
    if path.exists() and not overwrite:
        raise FileExistsError(f"refusing to overwrite existing page-presence file: {path}")
    path.parent.mkdir(parents=True, exist_ok=True)
    payload = (json.dumps(data, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
    fd, tmp_name = tempfile.mkstemp(prefix="." + path.name + ".", suffix=".tmp", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(payload)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_name, path)
    finally:
        if os.path.exists(tmp_name):
            os.unlink(tmp_name)


def export_page_presence_queue(
    jsonl_path: Path,
    output_path: Path,
    *,
    threshold: float = DEFAULT_THRESHOLD,
    overwrite: bool = False,
) -> dict[str, Any]:
    """Export JSONL screening decisions as an ``annotator.web --page-presence`` queue.

    All exported pages strictly keep ``verified_no_symbols=False`` and
    ``eligible_as_supervised_negative=False``.
    """
    src = Path(jsonl_path)
    if not src.is_file():
        raise FileNotFoundError(f"decisions JSONL not found: {src}")

    docs: dict[str, dict[str, Any]] = {}
    pages_by_doc: dict[str, dict[int, dict[str, Any]]] = {}
    for line in src.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line:
            continue
        row = json.loads(line)
        if not isinstance(row, dict):
            continue
        sha = row.get("source_pdf_sha256")
        idx = row.get("page_index")
        if not isinstance(sha, str) or type(idx) is not int:
            continue
        docs.setdefault(sha, {
            "source_pdf": row.get("source_pdf", ""),
            "source_pdf_sha256": sha,
        })
        prob = row.get("has_relevant_symbols_prob")
        suggestion = (
            "possible_symbols"
            if isinstance(prob, (int, float)) and float(prob) >= threshold
            else "review_required"
        )
        risk_terms: list[str] = []
        if isinstance(row.get("page_type"), str):
            risk_terms.append(f"type:{row['page_type']}"[:80])
        for cat in row.get("detected_categories") or []:
            risk_terms.append(str(cat)[:80])
        pages_by_doc.setdefault(sha, {})[idx] = {
            "page_index": idx,
            "pdf_page": int(row.get("pdf_page", idx + 1)),
            "suggestion": suggestion,
            "review_required": True,
            "verified_no_symbols": False,
            "eligible_as_supervised_negative": False,
            "risk_terms": risk_terms[:32],
            "has_relevant_symbols_prob": prob,
            "page_type": row.get("page_type"),
            "detected_categories": list(row.get("detected_categories") or []),
            "model": row.get("model"),
        }

    doc_rows = []
    for sha, meta in sorted(docs.items(), key=lambda kv: kv[1]["source_pdf"]):
        pages = [pages_by_doc[sha][idx] for idx in sorted(pages_by_doc[sha])]
        doc_rows.append({
            "source_pdf": meta["source_pdf"],
            "source_pdf_sha256": sha,
            "pages": pages,
        })

    queue = {
        "format_version": 1,
        "purpose": "page_symbol_presence_review_queue",
        "safety_policy": "Automated OpenRouter Decisions suggestions only. Human review sets verified_no_symbols.",
        "documents": doc_rows,
    }
    _write_json_atomic(Path(output_path), queue, overwrite=overwrite)
    return queue


def run_screening(
    *,
    inputs: list[Path] | None = None,
    blueprints_dir: Path | None = None,
    include_evaluation: bool = False,
    start_at: str | Path | None = None,
    store: Path | None = None,
    start_page: int = 1,
    limit: int | None = None,
    max_pages_per_pdf: int | None = None,
    config: DecisionConfig | None = None,
    questions: dict[str, dict[str, Any]] | None = None,
    minimal_questions: bool = False,
    example_sheets: list[Path] | None = None,
    symbol_library: Path | None = None,
    use_example_sheet: bool = True,
    save_example_sheet: Path | None = None,
    output_jsonl: Path | None = None,
    resume: bool = True,
    dedupe_identical_pages: bool = False,
    concurrency: int = 1,
    dry_run: bool = False,
    api_key: str | None = None,
    api_key_file: Path | None = None,
    client: OpenRouterDecisionsClient | None = None,
    on_record: Any = None,
    on_rate_limit: Callable[[float, int, int, str], None] | None = None,
    on_error: Callable[[str], None] | None = None,
    keep_records: bool = True,
    include_tagged: bool = False,
    only_pages: dict[Path, set[int]] | None = None,
) -> dict[str, Any]:
    """Execute end-to-end page-by-page screening over discovered blueprint PDFs."""
    cfg = config or DecisionConfig()
    active_questions = questions if questions is not None else default_questions(minimal=minimal_questions)

    examples: list[dict[str, str]] = []
    if example_sheets:
        examples = load_example_sheets(
            example_sheets,
            max_side=max(1400, cfg.max_side),
            image_format="png",
        )
    elif use_example_sheet:
        sheet_img, raw, mime, b64 = build_symbol_reference_sheet(
            symbol_library=symbol_library,
            image_format="png",
        )
        if save_example_sheet is not None:
            out_img = Path(save_example_sheet)
            out_img.parent.mkdir(parents=True, exist_ok=True)
            out_img.write_bytes(raw)
        examples = [{
            "mime": mime,
            "b64": b64,
            "sha256": hashlib.sha256(raw).hexdigest(),
            "width": str(sheet_img.width),
            "height": str(sheet_img.height),
        }]

    prefix_fp = prompt_prefix_fingerprint(
        model=cfg.model,
        questions=active_questions,
        example_images=examples,
        image_transport=cfg.image_transport,
    )
    session_id = cfg.session_id or f"bp-dec-{prefix_fp}"

    pdfs = discover_input_pdfs(
        inputs,
        blueprints_dir=blueprints_dir,
        include_evaluation=include_evaluation,
        start_at=start_at,
    )

    completed_keys: set[tuple[str, int]] = set()
    by_image_sha: dict[str, dict[str, Any]] = {}
    if resume and output_jsonl is not None:
        completed_keys, by_image_sha = load_completed_decisions(
            output_jsonl,
            model=cfg.model,
            prompt_fingerprint=prefix_fp,
        )

    summary: dict[str, Any] = {
        "pdfs_discovered": len(pdfs),
        "pages_selected": 0,
        "pages_processed": 0,
        "pages_failed": 0,
        "pages_positive": 0,
        "pages_negative_or_uncertain": 0,
        "pages_deduped": 0,
        "model": cfg.model,
        "prompt_prefix_fingerprint": prefix_fp,
        "image_transport": cfg.image_transport,
        "dry_run": dry_run,
        "total_input_tokens": 0,
        "total_cached_tokens": 0,
        "total_output_tokens": 0,
        "total_cost": 0.0,
        "records": [],
    }

    def _limited_pages() -> Iterator[UntaggedPage]:
        count = 0
        for item in iter_untagged_pages(
            pdfs,
            store=store,
            start_page=start_page,
            max_pages_per_pdf=max_pages_per_pdf,
            completed_keys=completed_keys,
            on_error=on_error,
            include_tagged=include_tagged,
            only_pages=only_pages,
        ):
            if limit is not None and count >= limit:
                break
            count += 1
            summary["pages_selected"] += 1
            yield item

    if dry_run:
        pages = list(_limited_pages())
        if pages:
            sample_rendered = render_clean_pdf_page(
                pages[0].pdf_path,
                pages[0].page_index,
                max_side=cfg.max_side,
                image_format=cfg.image_format,
                jpeg_quality=cfg.jpeg_quality,
            )
            sample_payload = build_decisions_payload(
                model=cfg.model,
                questions=active_questions,
                example_images=examples,
                page_image_b64=sample_rendered.b64,
                page_mime=sample_rendered.mime,
                image_transport=cfg.image_transport,
                session_id=session_id,
                provider=cfg.provider,
            )
            summary["dry_run_pages"] = [
                {
                    "source_pdf": str(p.pdf_path),
                    "pdf_page": p.pdf_page,
                    "page_index": p.page_index,
                    "page_count": p.page_count,
                }
                for p in pages
            ]
            summary["sample_payload_bytes"] = len(serialize_decisions_payload(sample_payload).encode("utf-8"))
        return summary

    page_iter = _limited_pages()
    first_page = next(page_iter, None)
    if first_page is None:
        return summary

    own_client = client is None
    active_client = client
    if active_client is None:
        resolved_key = resolve_api_key(
            api_key=api_key,
            api_key_env=cfg.api_key_env,
            api_key_file=api_key_file,
        )
        active_client = OpenRouterDecisionsClient(
            api_key=resolved_key,
            endpoint=cfg.endpoint,
            timeout_s=cfg.timeout_s,
            max_retries=cfg.max_retries,
            rate_limit_wait_s=cfg.rate_limit_wait_s,
            rate_limit_max_retries=cfg.rate_limit_max_retries,
            response_cache=cfg.response_cache,
            http_referer=cfg.http_referer,
            app_title=cfg.app_title,
            on_rate_limit=on_rate_limit,
        )

    io_lock = threading.Lock()
    thread_local = threading.local()
    open_docs: set[Any] = set()
    open_docs_lock = threading.Lock()

    def _get_thread_doc(pdf_path: Path) -> Any:
        cached = getattr(thread_local, "pdf_doc", None)
        if cached is not None and cached[0] == pdf_path:
            return cached[1]
        if cached is not None:
            old_doc = cached[1]
            with open_docs_lock:
                open_docs.discard(old_doc)
            try:
                old_doc.close()
            except Exception:
                pass
        new_doc = pymupdf.open(pdf_path)
        thread_local.pdf_doc = (pdf_path, new_doc)
        with open_docs_lock:
            open_docs.add(new_doc)
        return new_doc

    def _process_one(item: UntaggedPage) -> dict[str, Any]:
        doc_handle = _get_thread_doc(item.pdf_path)
        rendered = render_clean_pdf_page(
            item.pdf_path,
            item.page_index,
            max_side=cfg.max_side,
            image_format=cfg.image_format,
            jpeg_quality=cfg.jpeg_quality,
            doc=doc_handle,
        )
        if dedupe_identical_pages:
            with io_lock:
                prior = by_image_sha.get(rendered.sha256)
            if prior is not None:
                record = summarize_page_decision(
                    page=item,
                    rendered=rendered,
                    response={
                        "id": prior.get("response_id"),
                        "model": prior.get("model") or cfg.model,
                        "provider": prior.get("provider"),
                        "answers": prior.get("answers") or {},
                        "usage": {"input_tokens": 0, "output_tokens": 0, "cached_tokens": 0, "cost": 0.0},
                    },
                    model=cfg.model,
                    prompt_prefix_fp=prefix_fp,
                    threshold=cfg.threshold,
                    category_threshold=cfg.category_threshold,
                    latency_ms=0.0,
                    cache_deduped_from={
                        "source_pdf": prior.get("source_pdf"),
                        "pdf_page": prior.get("pdf_page"),
                    },
                )
                return record

        def _submit(rendered_page: RenderedPage) -> tuple[dict[str, Any], float]:
            payload = build_decisions_payload(
                model=cfg.model,
                questions=active_questions,
                example_images=examples,
                page_image_b64=rendered_page.b64,
                page_mime=rendered_page.mime,
                image_transport=cfg.image_transport,
                session_id=session_id,
                provider=cfg.provider,
            )
            return active_client.decide(payload)

        try:
            response, latency_ms = _submit(rendered)
        except OpenRouterAPIError as exc:
            if not _is_content_filter_error(exc):
                raise
            if cfg.image_format.lower() in ("jpg", "jpeg"):
                fallbacks = [("jpeg", max(60, cfg.jpeg_quality - 3)), ("png", cfg.jpeg_quality)]
            else:
                fallbacks = [("jpeg", 90), ("jpeg", 84)]
            last_exc: OpenRouterAPIError = exc
            response = None
            latency_ms = 0.0
            for alt_fmt, alt_q in fallbacks:
                alt_rendered = render_clean_pdf_page(
                    item.pdf_path,
                    item.page_index,
                    max_side=cfg.max_side,
                    image_format=alt_fmt,
                    jpeg_quality=alt_q,
                    doc=doc_handle,
                )
                try:
                    response, latency_ms = _submit(alt_rendered)
                    rendered = alt_rendered
                    break
                except OpenRouterAPIError as alt_exc:
                    if not _is_content_filter_error(alt_exc):
                        raise
                    last_exc = alt_exc
            if response is None:
                raise last_exc

        return summarize_page_decision(
            page=item,
            rendered=rendered,
            response=response,
            model=cfg.model,
            prompt_prefix_fp=prefix_fp,
            threshold=cfg.threshold,
            category_threshold=cfg.category_threshold,
            latency_ms=latency_ms,
        )

    def _process_one_safe(item: UntaggedPage) -> dict[str, Any] | None:
        try:
            return _process_one(item)
        except OpenRouterAPIError as exc:
            if _is_fatal_auth_error(exc):
                raise
            with io_lock:
                summary["pages_failed"] += 1
            if on_error is not None:
                on_error(f"{item.pdf_path.name}#p{item.pdf_page}: {exc}")
            return None
        except Exception as exc:
            with io_lock:
                summary["pages_failed"] += 1
            if on_error is not None:
                on_error(f"{item.pdf_path.name}#p{item.pdf_page}: {type(exc).__name__}: {exc}")
            return None

    def _record_result(record: dict[str, Any] | None) -> None:
        if record is None:
            return
        with io_lock:
            if dedupe_identical_pages and record.get("cache_deduped_from") is None:
                by_image_sha.setdefault(record["image_sha256"], record)
            if output_jsonl is not None:
                append_decision_record(output_jsonl, record)
            summary["pages_processed"] += 1
            if record.get("has_relevant_symbols") is True:
                summary["pages_positive"] += 1
            else:
                summary["pages_negative_or_uncertain"] += 1
            if record.get("cache_deduped_from") is not None:
                summary["pages_deduped"] += 1
            usage = record.get("usage") or {}
            summary["total_input_tokens"] += int(usage.get("input_tokens") or 0)
            summary["total_cached_tokens"] += int(usage.get("cached_tokens") or 0)
            summary["total_output_tokens"] += int(usage.get("output_tokens") or 0)
            if isinstance(usage.get("cost"), (int, float)):
                summary["total_cost"] += float(usage["cost"])
            if keep_records:
                summary["records"].append(record)
        if on_record is not None:
            on_record(record)

    try:
        # Warm sticky/prefix cache on the very first page before fanning out concurrently.
        _record_result(_process_one_safe(first_page))

        workers = max(1, int(concurrency))
        if workers == 1:
            for item in page_iter:
                _record_result(_process_one_safe(item))
        else:
            from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait

            max_in_flight = workers * 2
            with ThreadPoolExecutor(max_workers=workers) as pool:
                pending = set()
                exhausted = False
                while not exhausted or pending:
                    while not exhausted and len(pending) < max_in_flight:
                        nxt = next(page_iter, None)
                        if nxt is None:
                            exhausted = True
                            break
                        pending.add(pool.submit(_process_one_safe, nxt))
                    if not pending:
                        break
                    done, pending = wait(pending, return_when=FIRST_COMPLETED)
                    for fut in done:
                        _record_result(fut.result())
    finally:
        with open_docs_lock:
            remaining_docs = list(open_docs)
            open_docs.clear()
        for d in remaining_docs:
            try:
                d.close()
            except Exception:
                pass
        if own_client:
            active_client.close()

    summary["total_cost"] = round(summary["total_cost"], 8)
    return summary


# ---------------------------------------------------------------------------
# Conversion into shared Web UI & VLM agent label-store format
# ---------------------------------------------------------------------------

OPENROUTER_AGENT_PREFIX = "openrouter:"
OPENROUTER_TRIAGE_PREFIX = "openrouter_decisions:"

PAGE_TYPE_TO_PAGE_KIND: dict[str, str] = {
    "electrical_plan": "electrical_plan",
    "symbol_legend": "electrical_schedule_or_detail",
    "electrical_diagram_or_schedule": "electrical_schedule_or_detail",
    "other_discipline_plan": "other_discipline_plan",
    "text_notes_or_cover": "title_or_text_sheet",
    "blank_or_unreadable": "photo_unreadable",
}


def map_page_type_to_page_kind(page_type: str | None) -> str:
    """Map an OpenRouter ``page_type`` choice into ``annotator.agent_api.PAGE_KINDS``."""
    kind = PAGE_TYPE_TO_PAGE_KIND.get(str(page_type or "").strip(), "other")
    return kind if kind in agent_api.PAGE_KINDS else "other"


def format_openrouter_triage_reason(record: dict[str, Any], *, status: str) -> str:
    """Build a compact triage note stored in ``document.json`` ``targets``."""
    prob = record.get("has_relevant_symbols_prob")
    prob_s = f"{float(prob):.3f}" if isinstance(prob, (int, float)) and math.isfinite(float(prob)) else "n/a"
    ptype = str(record.get("page_type") or "unknown")
    density = str(record.get("symbol_density") or "unknown")
    cats = ",".join(str(c) for c in (record.get("detected_categories") or [])) or "none"
    return f"{OPENROUTER_TRIAGE_PREFIX}symbols={status};p={prob_s};type={ptype};density={density};cats={cats}"


def _merge_target_reason(existing: str | None, new_openrouter: str) -> str:
    """Idempotently set/replace the ``openrouter_decisions:`` clause on a target string."""
    parts = [
        p.strip()
        for p in str(existing or "").split(" | ")
        if p.strip() and not p.strip().startswith(OPENROUTER_TRIAGE_PREFIX)
    ]
    parts.append(new_openrouter)
    return " | ".join(parts)


def _strip_openrouter_target(existing: str | None) -> str | None:
    """Remove only the ``openrouter_decisions:`` clause from a target string."""
    parts = [
        p.strip()
        for p in str(existing or "").split(" | ")
        if p.strip() and not p.strip().startswith(OPENROUTER_TRIAGE_PREFIX)
    ]
    return " | ".join(parts) if parts else None


def build_openrouter_vlm_assessment(
    record: dict[str, Any],
    *,
    symbols_present: str = "no",
    labeling_complete: bool = True,
) -> dict[str, Any]:
    """Create a schema-validated advisory ``vlm_assessment`` for a screened page."""
    model = str(record.get("requested_model") or record.get("model") or DEFAULT_MODEL).strip()
    agent = f"{OPENROUTER_AGENT_PREFIX}{model}"[:120]
    assessed_at = str(
        record.get("decided_at") or time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    ).strip()[:40]
    prob = record.get("has_relevant_symbols_prob")
    prob_s = f"{float(prob):.3f}" if isinstance(prob, (int, float)) and math.isfinite(float(prob)) else "n/a"
    ptype = str(record.get("page_type") or "unknown")
    density = str(record.get("symbol_density") or "none")
    note = f"OpenRouter Decisions ({model}): p={prob_s}, page_type={ptype}, density={density}"[:500]
    return agent_api.validate_assessment({
        "page_kind": map_page_type_to_page_kind(record.get("page_type")),
        "symbols_present": symbols_present,
        "labeling_complete": bool(labeling_complete),
        "note": note,
        "agent": agent,
        "assessed_at": assessed_at,
        "advisory": True,
    })


def _compact_openrouter_metadata(record: dict[str, Any], *, has_relevant: bool) -> dict[str, Any]:
    return {
        "requested_model": record.get("requested_model") or record.get("model") or DEFAULT_MODEL,
        "model": record.get("model") or record.get("requested_model") or DEFAULT_MODEL,
        "has_relevant_symbols": bool(has_relevant),
        "has_relevant_symbols_prob": record.get("has_relevant_symbols_prob"),
        "page_type": record.get("page_type"),
        "symbol_density": record.get("symbol_density"),
        "detected_categories": list(record.get("detected_categories") or []),
        "detected_families": list(record.get("detected_families") or []),
        "decided_at": record.get("decided_at"),
        "response_id": record.get("response_id"),
    }


def _is_openrouter_tagged(page_data: dict[str, Any] | None) -> bool:
    if not isinstance(page_data, dict):
        return False
    vlm = page_data.get("vlm_assessment")
    return isinstance(vlm, dict) and str(vlm.get("agent") or "").startswith(OPENROUTER_AGENT_PREFIX)


def _has_protected_boxes(page_data: dict[str, Any] | None) -> bool:
    """True when any box is human-verified, human-drawn, agent-drawn, or non-proposal."""
    if not isinstance(page_data, dict):
        return False
    for inst in page_data.get("instances") or []:
        if not isinstance(inst, dict):
            continue
        if (
            inst.get("verified_ground_truth") is True
            or inst.get("review_status") == "accepted"
            or inst.get("review_source") in ("human", "manual_draft", "vlm_agent")
            or not _machine_pending(inst)
        ):
            return True
    return False


def _dedupe_latest_decisions(rows: Iterable[dict[str, Any]]) -> list[dict[str, Any]]:
    latest: dict[tuple[str, int], dict[str, Any]] = {}
    for row in rows:
        if not isinstance(row, dict):
            continue
        sha = row.get("source_pdf_sha256")
        idx = row.get("page_index")
        if not isinstance(sha, str) or not sha or type(idx) is not int or idx < 0:
            continue
        latest[(sha, idx)] = row
    return sorted(
        latest.values(),
        key=lambda r: (str(r.get("source_pdf") or ""), int(r["page_index"])),
    )


def load_latest_decisions(jsonl_path: Path) -> list[dict[str, Any]]:
    """Load a decisions JSONL file, keeping the latest record per ``(pdf_sha256, page_index)``."""
    src = Path(jsonl_path)
    if not src.is_file():
        raise FileNotFoundError(f"decisions JSONL not found: {src}")
    rows: list[dict[str, Any]] = []
    for line in src.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            row = json.loads(line)
        except ValueError:
            continue
        if isinstance(row, dict):
            rows.append(row)
    return _dedupe_latest_decisions(rows)


def _readonly_pdf_store_state(
    pdf_path: Path,
    expected_sha: str,
    *,
    store: Path,
) -> tuple[dict[int, str], dict[int, dict[str, Any]], int | None]:
    """Read existing ``document.json`` targets and saved pages strictly read-only.

    Reads only the folder ``label_store.create_document(store, ...)`` writes to,
    so the planned actions match the document they are applied to (a page
    tagged in some other store must not block writing into this one).
    """
    targets: dict[int, str] = {}
    saved: dict[int, dict[str, Any]] = {}
    page_count: int | None = None
    prefix = label_store.json_prefix(pdf_path)
    legacy_re = re.compile(r"_p(\d{4,5})\.json$")

    target_folder = label_store.document_folder(store, pdf_path, expected_sha)
    for folder in ([target_folder] if target_folder.is_dir() else []):
        meta = _safe_read_json(folder / label_store.DOCUMENT_FILE)
        if meta:
            if meta.get("sha256") and meta.get("sha256") != expected_sha:
                continue
            if isinstance(meta.get("json_prefix"), str) and meta["json_prefix"]:
                prefix = meta["json_prefix"]
            if isinstance(meta.get("page_count"), int):
                page_count = meta["page_count"]
            raw_targets = meta.get("targets")
            if isinstance(raw_targets, dict):
                for k, v in raw_targets.items():
                    try:
                        targets[int(k)] = str(v)
                    except (TypeError, ValueError):
                        continue

        label_files = [folder / f"{prefix}{document_labels.SUFFIX}"]
        label_files.extend(
            p for p in sorted(folder.glob(f"*{document_labels.SUFFIX}")) if p != label_files[0]
        )
        for lf in label_files:
            if not lf.is_file():
                continue
            data = _safe_read_json(lf)
            if not data or data.get("kind") != document_labels.KIND:
                continue
            pages = data.get("pages")
            if not isinstance(pages, dict):
                continue
            for page_key, page_data in pages.items():
                try:
                    page_num = int(page_key)
                except (TypeError, ValueError):
                    continue
                if isinstance(page_data, dict):
                    saved.setdefault(page_num, page_data)

        for legacy_path in sorted(folder.glob("*_p*.json")):
            match = legacy_re.search(legacy_path.name)
            if not match or not legacy_path.is_file():
                continue
            page_num = int(match.group(1))
            if page_num in saved:
                continue
            page_data = _safe_read_json(legacy_path)
            if isinstance(page_data, dict):
                saved[page_num] = page_data

    if page_count is None:
        with pymupdf.open(pdf_path) as pdf_doc:
            page_count = len(pdf_doc)
    return targets, saved, page_count


def _classify_record_for_apply(
    record: dict[str, Any],
    *,
    threshold: float,
    negative_threshold: float,
    page_count: int,
) -> tuple[str | None, float | None]:
    idx = record.get("page_index")
    if type(idx) is not int or not 0 <= idx < page_count:
        return None, None
    pdf_page = int(record.get("pdf_page", idx + 1))
    if pdf_page != idx + 1 or not 1 <= pdf_page <= page_count:
        return None, None

    prob = record.get("has_relevant_symbols_prob")
    if isinstance(prob, (int, float)) and not isinstance(prob, bool):
        fprob = float(prob)
        if not math.isfinite(fprob):
            return None, None
        fprob = max(0.0, min(1.0, fprob))
        if fprob >= threshold:
            return "positive", fprob
        if fprob < negative_threshold:
            return "negative", fprob
        return "uncertain", fprob

    raw_bool = record.get("has_relevant_symbols")
    if isinstance(raw_bool, bool):
        return ("positive" if raw_bool else "negative"), None
    return None, None


def _plan_page_action(
    *,
    kind: str,
    existing: dict[str, Any] | None,
    current_target: str | None,
    record: dict[str, Any],
    write_positive_targets: bool,
    write_negatives: bool,
    clear_unverified_proposals: bool,
    overwrite_vlm_assessments: bool,
    reapply_openrouter: bool,
) -> str:
    """Return what should happen for one page: an action or a skip reason."""
    tagged = is_page_tagged(existing)
    openrouter_owned = _is_openrouter_tagged(existing)
    has_other_vlm = bool(
        isinstance(existing, dict)
        and existing.get("vlm_assessment")
        and not openrouter_owned
    )

    if kind == "negative":
        if not write_negatives:
            return "skipped_disabled"
        if tagged:
            if not (
                reapply_openrouter
                and openrouter_owned
                and existing is not None
                and existing.get("page_complete") is not True
            ):
                return "skipped_already_tagged"
        if has_other_vlm and not overwrite_vlm_assessments:
            return "skipped_has_vlm_assessment"
        if _has_protected_boxes(existing):
            return "skipped_has_human_or_agent_boxes"
        if isinstance(existing, dict) and (existing.get("instances") or []) and not clear_unverified_proposals:
            return "skipped_has_machine_proposals"
        return "write_negative"

    # kind in ("positive", "uncertain")
    reopen = bool(
        reapply_openrouter
        and existing is not None
        and openrouter_owned
        and existing.get("verified_no_symbols") is True
        and existing.get("page_complete") is not True
        and not _has_protected_boxes(existing)
    )
    if tagged and not reopen:
        return "skipped_already_tagged"
    if has_other_vlm and not overwrite_vlm_assessments:
        return "skipped_has_vlm_assessment"
    if not write_positive_targets and not reopen:
        return "skipped_disabled"

    status = "true" if kind == "positive" else "uncertain"
    new_reason = format_openrouter_triage_reason(record, status=status)
    merged_target = _merge_target_reason(current_target, new_reason) if write_positive_targets else current_target
    if not reopen and merged_target == current_target:
        return "skipped_unchanged"
    return "write_positive" if kind == "positive" else "write_uncertain"


def _build_negative_page_entry(
    *,
    doc: label_store.Document,
    session: LabelingSession,
    pdf_path: Path,
    expected_sha: str,
    page_index: int,
    pdf_page: int,
    existing: dict[str, Any] | None,
    record: dict[str, Any],
) -> dict[str, Any]:
    """Build a schema-valid negative page entry compatible with Web UI and VLM agents."""
    found_png = _find_rendered(doc.folder / "images", page_index, session.dpi, expected_sha)

    if existing is not None:
        page = _normalize_loaded_document(existing)
        page["format_version"] = int(page.get("format_version") or 1)
        page["source_pdf_sha256"] = expected_sha
        page["document_id"] = page.get("document_id") or pdf_path.name
        page["page_index"] = page_index
        page["source_type"] = page.get("source_type") or "real_construction_pdf_manual"
        page["source_id"] = page.get("source_id") or pdf_path.stem
        page["source_license"] = page.get("source_license") or "user-owned"
        if found_png is not None:
            png_path, width, height = found_png
            page["image_width"] = width
            page["image_height"] = height
            page["image_path"] = str(png_path.relative_to(doc.folder))
            if not page.get("image_sha256"):
                page["image_sha256"] = sha256_file(png_path)
        else:
            w = page.get("image_width")
            h = page.get("image_height")
            if not (isinstance(w, int) and w > 0 and isinstance(h, int) and h > 0):
                w, h = session.page_pixel_size(page_index)
                page["image_width"] = w
                page["image_height"] = h
            if not page.get("image_path"):
                page["image_path"] = (
                    f"images/page_{pdf_page:04d}_{expected_sha[:12]}_d{session.dpi}_{w}x{h}.png"
                )
            page.setdefault("image_sha256", None)
    else:
        if found_png is not None:
            png_path, width, height = found_png
            img_rel = str(png_path.relative_to(doc.folder))
            img_sha: str | None = sha256_file(png_path)
        else:
            width, height = session.page_pixel_size(page_index)
            img_rel = f"images/page_{pdf_page:04d}_{expected_sha[:12]}_d{session.dpi}_{width}x{height}.png"
            img_sha = None
        page = page_header(
            source=pdf_path,
            document_id=pdf_path.name,
            page_index=page_index,
            source_type="real_construction_pdf_manual",
            image_path=img_rel,
            image_sha256=img_sha,  # type: ignore[arg-type]
            width=width,
            height=height,
            source_sha256=expected_sha,
        )

    page["instances"] = []
    page["rejected_proposals"] = list(page.get("rejected_proposals") or [])
    page["page_complete"] = False
    page["proposals_sha256"] = session.proposals_sha
    page.update(group_fields(pdf_path))
    page.update(completeness(verified_no_symbols=True, page_complete=False))
    page["vlm_assessment"] = build_openrouter_vlm_assessment(
        record, symbols_present="no", labeling_complete=True
    )
    page["openrouter_decision"] = _compact_openrouter_metadata(record, has_relevant=False)
    return page


def _resolve_store_for_pdf(pdf_path: Path, explicit_store: Path | None) -> Path:
    """Resolve the label store root for ``pdf_path``, matching ``annotator.web.default_out_dir``."""
    if explicit_store is not None:
        return Path(explicit_store).resolve()
    env_store = os.environ.get("BPS_LABELS_DIR")
    if env_store:
        return Path(env_store).expanduser().resolve()
    parent = pdf_path.resolve().parent
    if parent.name == label_store.EVALUATION_DIR:
        return parent.parent
    return parent


def apply_decisions_to_label_store(
    decisions_or_jsonl: Path | Iterable[dict[str, Any]],
    *,
    store: Path | None = None,
    threshold: float = DEFAULT_THRESHOLD,
    negative_threshold: float | None = None,
    clear_unverified_proposals: bool = False,
    write_positive_targets: bool = True,
    write_negatives: bool = False,
    overwrite_vlm_assessments: bool = False,
    reapply_openrouter: bool = False,
    dry_run: bool = False,
    pdf_filter: set[str] | None = None,
) -> dict[str, Any]:
    """Convert OpenRouter page decisions into Web UI and VLM agent label-store format.

    By default only positive/uncertain pages are queued as ``document.json``
    targets. Model negatives are NOT written: ``verified_no_symbols`` is read by
    training and the real-page holdout as human-verified background, and the
    screener misses some symbol pages. ``write_negatives=True`` needs an
    explicit ``negative_threshold``; ``clear_unverified_proposals`` (also opt-in)
    deletes pending machine proposals on those pages.

    * Negative pages (``prob < effective_negative_threshold``) are marked
      ``verified_no_symbols=True`` with a validated advisory ``vlm_assessment``
      (``symbols_present="no", labeling_complete=True``) in ``<prefix>_labels.json``
      and matched against ``proposals_sha256`` so Web UI/VLM opens do not
      re-inject pending ``DEVICES.json`` proposals.
    * Positive pages (``prob >= threshold``) and optional uncertain pages
      (``effective_negative_threshold <= prob < threshold``) are recorded in
      ``document.json`` ``targets`` without setting ``vlm_assessment``, so
      ``annotator.agent_cli next`` delivers them to VLM agents for boxing.
    """
    thresh = float(threshold)
    if write_negatives and negative_threshold is None:
        raise ValueError(
            "write_negatives needs an explicit negative_threshold (see "
            "scripts_calibrate_openrouter_decisions.py for the miss rate at each cutoff)"
        )
    neg_thresh = float(thresh if negative_threshold is None else negative_threshold)
    if not (0.0 <= neg_thresh <= thresh <= 1.0):
        raise ValueError(
            f"thresholds must satisfy 0.0 <= negative_threshold ({neg_thresh}) <= threshold ({thresh}) <= 1.0"
        )

    if isinstance(decisions_or_jsonl, (str, Path)):
        records = load_latest_decisions(Path(decisions_or_jsonl))
    else:
        records = _dedupe_latest_decisions(decisions_or_jsonl)

    explicit_store = Path(store).resolve() if store is not None else None
    reported_store = (
        str(explicit_store)
        if explicit_store is not None
        else (os.environ.get("BPS_LABELS_DIR") or str(label_store.default_store()))
    )

    resolved_filters: set[str] | None = None
    if pdf_filter:
        resolved_filters = set()
        for raw_f in pdf_filter:
            resolved_filters.add(str(raw_f))
            resolved_filters.add(Path(raw_f).name)
            try:
                resolved_filters.add(str(Path(raw_f).expanduser().resolve()))
            except OSError:
                pass

    grouped: dict[tuple[str, str], list[dict[str, Any]]] = defaultdict(list)
    for row in records:
        pdf_str = str(row.get("source_pdf") or "").strip()
        sha = str(row.get("source_pdf_sha256") or "").strip()
        if not pdf_str or not sha:
            continue
        if resolved_filters is not None:
            p = Path(pdf_str)
            if (
                pdf_str not in resolved_filters
                and p.name not in resolved_filters
                and str(p.resolve()) not in resolved_filters
            ):
                continue
        grouped[(pdf_str, sha)].append(row)

    summary: dict[str, Any] = {
        "store": reported_store,
        "threshold": thresh,
        "negative_threshold": neg_thresh,
        "dry_run": bool(dry_run),
        "records_total": sum(len(v) for v in grouped.values()),
        "documents_total": len(grouped),
        "documents_updated": 0,
        "documents_missing_pdf": 0,
        "documents_sha_mismatch": 0,
        "negatives_written": 0,
        "negatives_cleared_machine_proposals": 0,
        "positives_queued": 0,
        "uncertain_queued": 0,
        "reopened_openrouter_negatives": 0,
        "skipped_already_tagged": 0,
        "skipped_has_vlm_assessment": 0,
        "skipped_has_human_or_agent_boxes": 0,
        "skipped_has_machine_proposals": 0,
        "skipped_invalid_record": 0,
        "skipped_unchanged": 0,
        "skipped_disabled": 0,
    }

    for (pdf_str, expected_sha), pdf_rows in sorted(grouped.items()):
        pdf_path = Path(pdf_str)
        if not pdf_path.is_file():
            summary["documents_missing_pdf"] += 1
            continue
        effective_store = _resolve_store_for_pdf(pdf_path, explicit_store)
        try:
            actual_sha = pdf_sha256_fast(pdf_path, store=effective_store)
        except OSError:
            summary["documents_missing_pdf"] += 1
            continue
        if actual_sha != expected_sha:
            summary["documents_sha_mismatch"] += 1
            continue

        resolved_pdf = pdf_path.resolve()
        ro_targets, ro_saved, page_count = _readonly_pdf_store_state(
            resolved_pdf, expected_sha, store=effective_store
        )
        if page_count is None:
            summary["documents_missing_pdf"] += 1
            continue

        planned: list[tuple[dict[str, Any], str, str]] = []
        working_targets = dict(ro_targets)
        for rec in sorted(pdf_rows, key=lambda r: int(r["page_index"])):
            kind, _ = _classify_record_for_apply(
                rec, threshold=thresh, negative_threshold=neg_thresh, page_count=page_count
            )
            if kind is None:
                summary["skipped_invalid_record"] += 1
                continue
            pdf_page = int(rec.get("pdf_page", int(rec["page_index"]) + 1))
            existing = ro_saved.get(pdf_page)
            action = _plan_page_action(
                kind=kind,
                existing=existing,
                current_target=working_targets.get(pdf_page),
                record=rec,
                write_positive_targets=write_positive_targets,
                write_negatives=write_negatives,
                clear_unverified_proposals=clear_unverified_proposals,
                overwrite_vlm_assessments=overwrite_vlm_assessments,
                reapply_openrouter=reapply_openrouter,
            )
            if action.startswith("skipped_"):
                summary[action] += 1
                continue
            if action == "write_negative":
                stripped = _strip_openrouter_target(working_targets.get(pdf_page))
                if stripped is None:
                    working_targets.pop(pdf_page, None)
                else:
                    working_targets[pdf_page] = stripped
            elif action in ("write_positive", "write_uncertain") and write_positive_targets:
                status = "true" if action == "write_positive" else "uncertain"
                working_targets[pdf_page] = _merge_target_reason(
                    working_targets.get(pdf_page),
                    format_openrouter_triage_reason(rec, status=status),
                )
            planned.append((rec, kind, action))

        if not planned:
            continue

        if dry_run:
            doc_touched = False
            for rec, kind, action in planned:
                pdf_page = int(rec.get("pdf_page", int(rec["page_index"]) + 1))
                existing = ro_saved.get(pdf_page)
                if action == "write_negative":
                    summary["negatives_written"] += 1
                    doc_touched = True
                    if isinstance(existing, dict) and (existing.get("instances") or []):
                        summary["negatives_cleared_machine_proposals"] += 1
                elif action in ("write_positive", "write_uncertain"):
                    doc_touched = True
                    if existing is not None and _is_openrouter_tagged(existing) and existing.get("verified_no_symbols") is True:
                        summary["reopened_openrouter_negatives"] += 1
                    if write_positive_targets:
                        if action == "write_positive":
                            summary["positives_queued"] += 1
                        else:
                            summary["uncertain_queued"] += 1
            if doc_touched:
                summary["documents_updated"] += 1
            continue

        doc = label_store.create_document(
            effective_store,
            resolved_pdf,
            sha256=expected_sha,
            meta={"origin": "openrouter_decisions"},
        )
        session = LabelingSession(
            pdf=resolved_pdf,
            out_dir=doc.folder,
            page=0,
            source_sha256=expected_sha,
            auto_proposals=True,
        )
        doc_changed = False
        targets_changed = False
        try:
            proposals_rec = session._proposals_record()
            for rec, kind, _ in planned:
                page_index = int(rec["page_index"])
                pdf_page = int(rec.get("pdf_page", page_index + 1))
                existing, revision = document_labels.get_page(doc.folder, doc.json_prefix, pdf_page)
                action = _plan_page_action(
                    kind=kind,
                    existing=existing,
                    current_target=doc.targets.get(pdf_page),
                    record=rec,
                    write_positive_targets=write_positive_targets,
                    write_negatives=write_negatives,
                    clear_unverified_proposals=clear_unverified_proposals,
                    overwrite_vlm_assessments=overwrite_vlm_assessments,
                    reapply_openrouter=reapply_openrouter,
                )
                if action.startswith("skipped_"):
                    summary[action] += 1
                    continue

                if action == "write_negative":
                    new_page = _build_negative_page_entry(
                        doc=doc,
                        session=session,
                        pdf_path=resolved_pdf,
                        expected_sha=expected_sha,
                        page_index=page_index,
                        pdf_page=pdf_page,
                        existing=existing,
                        record=rec,
                    )
                    stripped_target = _strip_openrouter_target(doc.targets.get(pdf_page))
                    target_will_change = stripped_target != doc.targets.get(pdf_page)
                    if existing is not None and new_page == existing and not target_will_change:
                        summary["skipped_unchanged"] += 1
                        continue
                    if existing is None or new_page != existing:
                        document_labels.write_page(
                            doc.folder,
                            doc.json_prefix,
                            pdf_page,
                            new_page,
                            expected_revision=revision,
                            proposals=proposals_rec,
                        )
                        summary["negatives_written"] += 1
                        if isinstance(existing, dict) and (existing.get("instances") or []):
                            summary["negatives_cleared_machine_proposals"] += 1
                        doc_changed = True
                    if target_will_change:
                        if stripped_target is None:
                            doc.targets.pop(pdf_page, None)
                        else:
                            doc.targets[pdf_page] = stripped_target
                        targets_changed = True
                        doc_changed = True
                    continue

                # Positive or uncertain
                status = "true" if action == "write_positive" else "uncertain"
                if (
                    reapply_openrouter
                    and existing is not None
                    and _is_openrouter_tagged(existing)
                    and existing.get("verified_no_symbols") is True
                    and existing.get("page_complete") is not True
                    and not _has_protected_boxes(existing)
                ):
                    reopened = _normalize_loaded_document(existing)
                    reopened["page_complete"] = False
                    if session.proposals_sha is not None:
                        reopened["proposals_sha256"] = None
                    reopened.update(group_fields(resolved_pdf))
                    reopened.update(completeness(verified_no_symbols=False, page_complete=False))
                    reopened.pop("vlm_assessment", None)
                    reopened["openrouter_decision"] = _compact_openrouter_metadata(
                        rec, has_relevant=(status == "true")
                    )
                    document_labels.write_page(
                        doc.folder,
                        doc.json_prefix,
                        pdf_page,
                        reopened,
                        expected_revision=revision,
                    )
                    summary["reopened_openrouter_negatives"] += 1
                    doc_changed = True

                if write_positive_targets:
                    merged = _merge_target_reason(
                        doc.targets.get(pdf_page),
                        format_openrouter_triage_reason(rec, status=status),
                    )
                    if doc.targets.get(pdf_page) != merged:
                        doc.targets[pdf_page] = merged
                        targets_changed = True
                        doc_changed = True
                        if action == "write_positive":
                            summary["positives_queued"] += 1
                        else:
                            summary["uncertain_queued"] += 1

            if targets_changed:
                doc.save_meta()
        finally:
            session._close_fitz_doc()

        if doc_changed:
            summary["documents_updated"] += 1

    return summary
