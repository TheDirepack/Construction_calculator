---
name: dafny-port-decisions
description: "User decisions (2026-12-10) for porting the app's core to Dafny — math first, Codex does the work, Java's math library for roots/trig/exp"
metadata:
  node_type: memory
  type: project
  originSessionId: 146f74f3-b7cb-41fc-88c3-07e0395457bf
  modified: 2026-12-10T21:09:35.153Z
---

The user is porting the app's core code to verified Dafny (started 2026-12-10, :core:verified module, Dafny 4.11.0 → Java). Math in :core:measure first, electrical next, then model/plans. Plan and audit: docs/plans/dafny-port-audit.md.

- **Who does it:** Codex models (gpt-6.2-sol, gpt-6.1-terra) do the porting and testing; Claude orchestrates. The user told Claude not to implement it itself.
- **Number rule:** exact rationals in Dafny. For square roots, trig, exponentials and other transcendental functions, use Java's math library through `{:extern}` functions with weak contracts. The user (2026-12-10): it's "reliable enough and accurate enough"; don't prove rational approximations.
- **Code-book questions:** check them against the local NEC 2023 PDF, see [[nec-2023-reference]].

**Why:** the user wants verified core logic without spending effort proving floating-point approximations.
**How to apply:** each port brief states the extern rule, and one Kotlin rule has one implementation (the Kotlin side is a thin adapter). Codex quota runs out often ([[subagent-preferences]]): schedule a check-up at the reset time rather than switching providers.
