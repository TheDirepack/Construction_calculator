---
name: android-toolchain
description: Where the JDK/Android SDK live for building this project and how to run builds/screenshots
metadata:
  node_type: memory
  type: reference
  originSessionId: 5002bb9c-9888-4d0e-baa2-4c182e01f9bb
  modified: 2026-11-22T02:05:56.248Z
---

System Java is a JRE 27 only (no javac). Installed for this project (2026-11-20):
- JDK 21 Temurin at `~/.local/share/jdks/jdk-21*` → `export JAVA_HOME=$(ls -d ~/.local/share/jdks/jdk-21*)` before `./gradlew`
- Android SDK at `~/Android/Sdk` (platform android-37.2 required by AndroidX 2026 libs; build-tools 36, platform-tools)
- No emulator/device; machine has ~1GB free RAM. As of 2026-11-20 there is NO screenshot/UI test setup: app/ has no src/test and no Roborazzi config (robolectric/roborazzi/compose-test only sit unused in libs.versions.toml). Verify with JVM tests via `scripts/gw` (locked wrapper).
- T3 agent device access is off unless the user enables it in Settings > Integrations > Devices.
- 2026-11-21: an AVD `ConstructionCalc_API_36` (2G RAM, software GPU) now exists and T3 device tools work. But the whole machine hard-crashed twice (16:45, 16:58) while it ran (RAM ~10G used + 15G swap). Ask the user before booting it; suggest a physical phone instead. Approval is per request: on 2026-11-21 the user chose to boot it for a light/dark UI review over JVM screenshots, but still ask next time.
