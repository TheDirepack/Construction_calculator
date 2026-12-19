# Verified blueprint sources — US Midwest & South (subagent, 2026-12-14)

All URLs fetched live during the sweep. "Deep-verified" = at least one actual drawing PDF downloaded and inspected (pdftotext/pdfinfo) for electrical content.

## A. Complete construction document sets (primary ML volume)

1. **Missouri OA FMDC "Projects Bidding"** — VERIFIED, top pick
   - `https://oa.mo.gov/facilities/bid-opportunities/bid-listingelectronic-plans-projects-currently-bidding` (mirror plan room: `oafmdcplanroom.com`)
   - ~40 live projects at a time plus years of past listings; each row posts separate Plans PDF + Specifications + addenda + bid tabs — prisons, hospitals, state parks, HQs, schools for the deaf/blind, fire-alarm-replacement jobs.
   - Vector PDFs, 36″×24″ sheets. Deep-verified: `_C2512-01 Final Bid Plans.pdf` (new community supervision center, Joplin) — **133-sheet set**, 52 "ELECTRICAL" text hits: power riser, lighting plan, lighting-control schedule, panel schedules.
   - License: Missouri public records ("for bidding purposes"); internal training standard. Direct HTTP, no login; single long listing page incl. historical projects.

2. **Ohio OFCC Construction Bidding** — VERIFIED
   - `https://ofcc.ohio.gov/project-opportunities/construction-bidding` (434-row table, JS-embedded CSV; older `ofcc.ohio.gov/static/Portals/0/...`, current on `dam.assets.ohio.gov`)
   - State agencies + Ohio public universities + K-12 districts (OSU, Wright State, DRC prisons, DNR). Rows carry SOL, **"Bid Set Drawing" + "Project Manual" PDFs**, and Bid Express DOCs links (free registration, docs free).
   - Vector PDF. Deep-verified: `DAS-OIT0223-Bid-Set-Drawings.pdf` — 14 sheets, 34″×22″, "ELECTRICAL SITE PLAN"; 2026 fire-alarm upgrade addendum (DRC-25F132) with FA device drawings directly linked.

3. **Michigan State University IPF Plan Room** — VERIFIED
   - `https://ipf.msu.edu/plan-room` (paginated; older projects keep files)
   - Campus construction with **direct [Specifications] and [Drawings] PDFs per project**, addenda, bid tabs.
   - Vector PDFs from Revit. Deep-verified: `CP24039-Drawings.pdf` (16 sheets, 24″×36″), `CP25028-Drawings.pdf` (25 sheets, 42″×30″ — electrical schedule, fire-alarm device sheets, MEP symbol sheets).
   - Site sits behind Incapsula: curl needs a browser User-Agent.

4. **Purdue University ePlanroom** — VERIFIED (free account for drawings; specs public)
   - `https://purdueplanroom.com/` / `https://eplanroom.reprographix.com/`; public doc pattern `https://eplanroom.reprographix.com/docs/<PROJID>/spec.pdf`
   - All Purdue campuses; active listing includes **"Earhart Hall Electrical Renovation Phase I – 2026"**. Public spec (EAR5662026) lists the set: **E100–E109 floor electrical plans, ED100 demo plan, E500/E501 one-line diagrams, E600 panelboard schedules**; downloads "available at no charge" after plan-room login.
   - Vector PDF. Deep-verified: spec PDF fetched with full E-sheet index; DIV 26 sections confirmed.

5. **City of Tampa Construction Project Bidding** — VERIFIED (page level)
   - `https://www.tampa.gov/contract-administration/programs/construction-project-bidding` (39 pages)
   - Municipal capital projects with **direct Plans + Specifications + addenda + bid-tab PDFs per bid** (pump stations heavy in electrical/controls; building modification sets appear).
   - Vector PDF. Page fetched live; direct plan links confirmed. Caveat: no Tampa drawing opened for E-sheet confirmation; pump-station electrical is plant-side.

6. **Houston ADU|HOU "Double-House" pre-approved plan set** — VERIFIED
   - `https://houstontx.gov/adu/`; direct: `https://houstontx.gov/sites/default/files/migrated/planning/docs_pdfs/adu-double-house.pdf` (plus `letstalkhouston.org` copies)
   - One complete residential set (23 pages, 6.4 MB, preliminary Houston PW approval), 10 "electrical" hits; 26-design book is schematic only.
   - License note: plan-set license is non-exclusive for individuals/non-profits, **for-profit use prohibited** — relevant to redistribution.
   - Deep-verified: downloaded, 23 pages.

## B. State DOT electrical / traffic-signal standard sheets (verified live; standard sheets, not full sets)

7. **TxDOT Traffic Standards (Electrical & Illumination Details)** — `https://www.dot.state.tx.us/insdtdot/orgchart/cmd/cserve/standard/toc.htm` → `ED.pdf` (Electrical Details ED(1)–ED(12): conduits, conductors, ground boxes, service schematics, panelboards/loadcenters, signal details), RID/RIP/HMID/HMIP/HMIF illumination, TS signal-pole sheets. Deep-verified: ED.pdf has service schematics + breaker/contactor schedules. Public.
8. **GDOT 2027 Construction Standards and Details** — `https://mydocs.dot.ga.gov/info/gdotpubs/ConstructionStandardsAndDetails/00-2027%20CSD%20BOOK_00-2027.pdf` (one book; per-sheet on mydocs.dot.ga.gov) — TS-00 signal legend through TS-13, ITS-01/51/64/65, grounding, cabinets, fiber. Public.
9. **NCDOT 2024 Roadway Standard Drawings** — `https://connect.ncdot.gov/resources/Specifications/Pages/2024-Roadway-Standard-Drawings.aspx` — Division 14 lighting (electric service pole, light control, duct, feeder circuits, junction boxes, underpass lighting) + Division 17 signals (electrical service/grounding, signal heads, conduit, loop detection, fiber). Bonus: full traffic-signal plan sets posted per letting (e.g. `DD00505 U-5943B SCP Plans.pdf`). Public.
10. **MDOT (Michigan) Standard Plans + Traffic Signal standards** — `https://mdotjboss.state.mi.us/stdplan/standardPlansHome.htm` + TSSD SIG-xx PDFs incl. **SIG-270 "Typical Temporary Street Lighting Electrical Detail"**, UPS, strain poles; 31 MB `deliverables_and_planhalf.pdf` = full sample signal design plan. Public.
11. **MoDOT Standard Plans for Highway Construction** — `https://www.modot.org/missouri-standard-plans-highway-construction` — whole book per letting cycle + individual sheets; Section 900: 901.80/901.85 highway lighting power-supply & symbols, 902.00–902.80 traffic signals (controllers, power supply, pull boxes, loop detectors, symbols). Public; DGN files also offered.

Also usable (page verified, not deep-verified): **SCDOT Standard Drawings** (`https://www.scdot.org/business/standard-drawings.html`, free PDFs behind click-through disclaimer; SCDOT Plans Online as-let archive $60/yr).

## C. Live but gated (verified to exist; access friction noted)

- **Oklahoma OMES CAP** — `https://bidexpress.com/businesses/30706/home`: 658 solicitations rendered publicly (electrical jobs listed); plans/specs free after free Bid Express registration. Not deep-opened.
- **Minnesota Admin Dept** — `https://qcpi.questcdn.com/cdn/posting?group=6506969&provider=6506969`: state building bids incl. "Electrical" category. Free viewing; **$6 download per project**.
- **Michigan DTMB** — `https://www.michigan.gov/dtmb/procurement/design-and-construction`: bids on SIGMA VSS (`sigma.michigan.gov`, viewable without account); drawings not spot-checked (legacy web app; use browser).
- **Illinois CDB** — `https://cdb.illinois.gov/procurement/bidinformation.html`: bulletins; drawings via listed plan rooms (`binrooms.pdf`) and e-Builder, not on-site.
- **Georgia GSFIC** — Georgia Procurement Registry `https://ssl.doas.state.ga.us/gpr/...` (agency 40900): ITBs + bid tabs public; drawing sets inside free e-Builder registration.
- **Texas TFC** — `txsmartbuy.gov/esbd` + OpenGov (`procurement.opengov.com/portal/tfctexas`): drawings gated behind free Confidentiality NDA/invite.
- **Wisconsin DFD** — `https://doa.wi.gov/Pages/DoingBusiness/DFDProjects.aspx`: Trimble/eBuilder login; legacy `wisbuildnet.wisconsin.gov/public/` mostly expired.
- **Kentucky State Planroom** (registration), **Louisiana FPC** (ads + bid tabs public, drawings not posted), **NC SCO** (eVP/InterScope logins), **UVA / Virginia Tech** (eVA/Jaggaer): all live, all gated.

## Sourcing notes

- **Formats**: nearly all vector PDF from Bluebeam/AutoCAD/Revit (Missouri 36×24, MSU 30×42/24×36, Ohio 34×22, DOT standards 11×17). Scans rare on state portals (older Missouri X-series park jobs the exception).
- **Electrical coverage**: strongest in Missouri (full building E-series), Purdue (pure electrical project), Ohio (K-12/university E-series + FA upgrades), MSU (MEP sets); DOT sheets add signal/lighting/device legends at sheet scale.
- **License posture**: US public-agency bid documents; no open-data licenses; several carry "for the purpose of obtaining bids" language and architect copyright stamps (AIA/CAD seals). Internal ML training is consistent community practice; avoid redistributing sets with architect seals.
- **Highest-yield crawls**: Missouri FMDC listing (one URL, hundreds of direct plans PDFs), OFCC's 434-row table, Tampa's 39 bid pages, MSU plan-room pagination, NCDOT/TxDOT letting + standards trees.
