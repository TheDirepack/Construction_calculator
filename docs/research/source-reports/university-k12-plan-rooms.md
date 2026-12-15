# University + K-12 plan rooms (step-5 delegate, 2026-12-14)

~60 URLs probed, sequential/batched. Verified-and-live total: **~700–1,400 drawing-bearing PDFs**, concentrated in OSU, UF, MCPS, SCUSD, UK. Drawings carry A/E copyright — internal training only.

## Tier 1 — verified, direct, no login

1. **Oregon State University bid portal (Oregon University System-wide)** — `https://bid.oregonstate.edu/opportunity` → `/opportunity/view/<id>` → files `https://bid.oregonstate.edu/opportunity/viewFile/<fileID>/<filename>?<ts>` — **~4,100 attachments; 359 uniquely-named drawing files** + Book Plans series; largest single verified source. Vector 22×34 CAD plots; guest access works; file IDs sequential/stable. VERIFIED (Blumel Hall 8-sheet set; SB1 274 pp).
2. **University of Florida** — `https://procurement.ufl.edu/vendors/schedule-of-bids/` → `wp-content/uploads/<Y>/<M>/` — ITB bundles with drawings (ITB23KO-105: 536 pp + 254 pp drawings); **200–600 docs (2018–2026), ~100+ drawing sets**. VERIFIED (18.3 MB, 536 pp).
3. **Montgomery County Public Schools (best K-12)** — `http://procurement.montgomeryschoolsmd.org/Home/Bid_Record/<id>` → `https://ww2.montgomeryschoolsmd.org/departments/procurement/uploads/<sol>.1/<name>.pdf` — "Bid Set Drawings"/"Project Manual" per school project (generators, switchboards, roofing); upload dirs 9771–9793 seen; **100–300 docs, mostly true drawing sets** (30×42 HDI plots). VERIFIED (John Poole MS 15 pp).
4. **Sacramento City USD** — `https://www.scusd.edu/departments/business-and-operations/contracts-department/construction-project-bids` (+ RFP board) → Finalsite CDN PDFs — 45+ bid posts + 30+ RFPs; **~300–600 docs**; PDFs must be enumerated per post. VERIFIED.
5. **University of Kentucky** — `https://purchasing.uky.edu/bid-and-proposal-opportunities` → `sites/default/files/<Y-M>/` — IFBs with complete drawing sets (Kroger Field 52 sheets); **100–250 docs, 20–50% drawings**. VERIFIED (21.9 MB, 52 pp, 30×42).
6. **UCF PD&C** — `https://fp.ucf.edu/vendors/current-advertisements/` → `wp-content/uploads/vendors/advertisements/<Y>/` — 40 live + 2016–2026 archive; **200–400 docs, 10–30% drawing-like**. VERIFIED.
7. **San Diego USD planroom archive (ReproConnect)** — `https://www.sandiegousdplans.com/projects/public` + past-project archive `/projects/189/specs/a-sdusd-past-project-archive` — **394 direct files + 122 section ZIPs, free, no login** (`/download/source/189/<seq>/<id>`); skews admin/ads; ~40–120 drawing-bearing. VERIFIED.
8. **University of Oregon CP&DC** — `https://pages.uoregon.edu/moxoby/EMU/Documents/...` (EMU PKG 3/4), `.../OBF/...` — complete 50%/100% CD sets (Vol 1–3 drawings + manuals); 30×42 Bluebeam vector; ~15–25 PDFs. VERIFIED (EMU PKG4 Vol 2 Mechanical 72 pp).
9. **UNC Chapel Hill** — `https://facilities.unc.edu/wp-content/uploads/sites/256/<Y>/<M>/` — addenda with revised drawing pages; **50–150 docs, 30–60% drawing pages** (mostly letter scans). VERIFIED.
10. **Small direct:** UCCS PD&C (`pdc.uccs.edu/projects-out-bid`, complete bid drawing set inline); CU Boulder CIRES lab FTP dir (`cires1.colorado.edu/jimenez-group/FTP/Lab/`, full CD A+MEP for one lab); Lakehead University 426-pp tender (`lakeheadu.ca/sites/default/files/uploads/393/2013-09-13 - LU TC - Tender.pdf`).

## Partial / gated (not bulk sources)
UMass BA (form-gated RFQs), Ohio State (OFCC/BidExpress), Iowa State (403), U Iowa (JS), Indiana U (planroom login), Houston ISD (IonWave login; 186 MB "Project Drawings" listed), Clark County (E-Builder), Denver PS (BidNet; legacy archive host unreachable — recheck), UManitoba/USask/Dalhousie (portals/login), Ontario boards (bids&tenders paywall), Portland PS (PlanetBids), Fresno/Austin CC/Lone Star/Des Moines (login/plan-room fees), Wichita State/KU/KSU (not construction).

## Open item
**Mizzou PD&C ad site** (`operations-webapps.missouri.edu/pdc/adsite/project.php?project=CPxxxxxx`) — looks OSU-scale (CP230831 full A/M/E/P/FP/S index; CP230551 electrical one-lines; 7–110 MB PDFs) but both hosts refused connections twice from the test network — unverified, re-test from a different network.

## Priority crawl order
OSU → UF → MCPS → SCUSD → UK (≈ the whole 500–1,000 goal if needed), then UCF/SDUSD/UO/UNC.
