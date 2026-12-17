---
id: "2026-12-17-dafny-port-of-core-measure-is-complete-and-merge"
type: "fact"
status: "superseded"
confidence: "verified"
updated: "2026-12-17T16:35:23Z"
tags: ["dafny", "port", "verified-core", "electrical", "nec", "residue"]
supersedes: []
sources: ["commit d048938e + fresh gradle run 2026-12-17"]
---

Dafny port of :core:measure is COMPLETE and merged to main (merge d048938e, in origin/main since 2026-12-15). :core:verified holds 11 .dfy files + JavaMath.java via DafnyLibraryConventionPlugin (Dafny 4.11.0 -> Java; a proof failure fails the build). Re-verified 2026-12-17 from a fresh run on a tree containing all of origin/main: 135 proofs / 0 errors, :core:measure:test 95 tests / 0 failures, :app:assembleDebug BUILD SUCCESSFUL. Still open (never started): (1) the electrical port - docs/plans/dafny-port-audit.md port order steps 8-49 (NEC tables, wire sizing, conduit fill, loads, motors, voltage drop, bending physics) plus :core:model plans/drawings steps 34-49; (2) NOT ported in :core:measure either - CalcInput, the literal scanner and text rendering, Decimals, and decimal parsing (still BigDecimal before handing the value to Dafny); (3) the planned independent test pass by gpt-6.1-terra never ran; (4) three code-book defects confirmed by reading the NEC 2023 PDF remain UNFIXED - A12 Article 220 double-count (DesignTab's automatic 220 prefill is now an explicit opt-in 'Add panel loads at 100%' button, so the automatic double-count path is gone, but panel rollup vs service-root scoping was never settled), A13 18/16 AWG at 75 C terminals still reports 14 A (FillDerating termAmps null -> usable = adjusted; Table 310.16 has blank 60/75 C cells for 18/16 AWG, 240.4(D) is 7 A/10 A), and Table 4's seven derived conduit areas off by 0.001 in2 (IMC 5 60/53/31, IMC 6 40/60/31, RMC 3 53) because the app derives the columns from the 100% area while the book prints its own. The user asked on 2026-12-10 whether to hand those three fixes to a Codex agent once the measurement port finished and never answered - that question is still open.
