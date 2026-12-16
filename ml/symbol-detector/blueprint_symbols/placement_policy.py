"""Class-aware synthetic-device placement without claiming real-plan labels.

This controls only whether a *newly generated* symbol prefers an available
wall line or free space. It never classifies or edits pre-existing devices.
Per-crop random wall prevalence remains the input; common classes modify its
odds, with guaranteed 0 and 1 preserved for explicit test/CLI overrides.
"""
from __future__ import annotations

import math


def wall_placement_probability(
    device_type: str, subtype: str, base_probability: float
) -> float:
    """Modulate random wall/free placement using drawing-device conventions."""
    p = float(base_probability)
    if not math.isfinite(p) or not 0 <= p <= 1:
        raise ValueError("wall probability must lie in [0,1]")
    if p in (0.0, 1.0):
        return p
    name = (device_type or "").lower()
    variant = (subtype or "").lower()

    # Relative odds, not hard placement decisions: ceiling/floor symbols
    # still occasionally appear in unusual wall-mounted contexts.
    odds = 1.0
    if name in ("receptacle", "data_outlet", "switch", "switch_sensor",
                "panelboard", "thermostat", "temperature_sensor",
                "disconnect", "motor_control"):
        odds = 5.0
        if name in ("receptacle", "data_outlet") and (
            "floor" in variant or "ceiling" in variant or variant == "wap"
        ):
            odds = .05
    elif name in ("luminaire", "light_fixture"):
        if "wall" in variant or variant in (
            "vanity", "vanity_emergency",
            "emergency_battery_light", "emergency_remote_head",
        ):
            odds = 8.0
        elif "exit" in variant:
            odds = .8
        elif any(tok in variant for tok in (
            "downlight", "troffer", "2x2", "2x4", "1x4", "linear", "strip",
            "pendant", "high_bay", "low_bay", "chandelier", "track",
            "surface_mounted", "spotlight", "pole", "recessed", "ceiling",
        )):
            odds = .05
    elif name in ("fire_alarm", "fire_alarm_device"):
        if any(tok in variant for tok in ("smoke", "heat", "detector", "beam")):
            odds = .07
        elif any(tok in variant for tok in (
            "pull", "horn", "strobe", "speaker", "bell", "annunciator",
            "panel", "refuge", "responder", "door_holder", "module",
            "tamper", "waterflow",
        )):
            odds = 6.0
    elif name == "sensor":
        if "wall" in variant or variant in (
            "thermostat", "humidistat", "vacancy_sensor",
            "co_sensor", "co2_sensor", "differential_pressure_sensor",
        ):
            odds = 5.0
        elif "ceiling" in variant or any(tok in variant for tok in (
            "occupancy", "daylight", "photo", "motion",
        )):
            odds = .07
    elif name in ("occupancy_sensor", "ceiling_fan"):
        odds = .07
    elif name in ("security_device", "speaker"):
        odds = 2.0
    # Smooth odds transformation avoids arbitrary probability floors and
    # retains drawing-to-drawing variability for every class.
    return float(p * odds / ((1.0 - p) + p * odds))
