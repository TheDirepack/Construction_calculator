# Label-store audit findings: sheet legend glyph conventions (2026-12-15)

Audit of human-verified labels on the remote store (max@192.168.1.30, ~/Projects/blueprint-symbols)
by the human-label audit agent (Step 5 Preview). Findings that outlive this session:

## 01-20024-plans.pdf — ceiling plan legend (page 6, right edge, "CEILING PLAN LEGEND")

Pixel-verified glyph meanings (sheet's own legend):

- square with an inner circle = 2'x2' LED existing fixture (a luminaire; the verified
  `luminaire.troffer_2x2` boxes sit on these — correct)
- square with an X = SUPPLY AIR DIFFUSER (HVAC, not a catalog device)
- square with a single diagonal = RETURN GRILL (HVAC, not a catalog device)
- small circle-in-square = GLASS BREAK (`security_device.glass_break_detector` — correct)

Two verified `luminaire.troffer_2x2` boxes on page 6 sit on SUPPLY AIR DIFFUSER glyphs
(`manual_p6_6raeugdo`, `manual_p6_sl78xk4n`): provable mislabels whose correct fix is deletion
of the gold box — the user's call, reported not corrected.

## 01-21301-plans1.pdf page 49 — RCP with two glyph populations

253 human-verified `luminaire.troffer_2x2` boxes. Sampled regions show the boxes sit on TWO
distinct glyph shapes: square-with-X and circle-with-X (about half each in the sample). plans1
has no captured lighting legend (page 2 is an accessibility sheet G.1). The circle glyph's device
is unproven; if it is a downlight (or an HVAC diffuser, per the 01-20024 convention above), up to
~half of the page's 253 boxes are mislabeled. Resolve by finding this PDF's lighting legend
(front sheets ~3-9) before re-auditing. Status: UNCERTAIN, no correction written.

## Related standing user rules (already in memory)

- legend/schedule icons count as real devices; never filter non-electrical sheets
  (`detector-no-sheet-filter`) — so legend-key boxes are a policy question, report-only
- audit agents must never delete human-verified boxes (legend-panel deletions destroyed 15 gold
  boxes on 01-21301-plans pp87-107 in an earlier run; pages 93/101/102/106 are still partial)