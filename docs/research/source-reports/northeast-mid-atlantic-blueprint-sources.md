# Verified blueprint sources — US Northeast & Mid-Atlantic (subagent, 2026-12-14)

All URLs fetched live during the sweep; PDF checks used curl + pdfinfo/pdftotext. Scope: ME, NH, VT, MA, CT, NY, NJ, PA, DE, MD, DC, WV.
License note for all state/local sources: US state/municipal public records posted for public bidding; no explicit reuse license, internal ML training use is standard practice.

## A. Full construction document sets (bid portals with drawing attachments)

1. **NH DAS — Division of Public Works Design & Construction** — VERIFIED
   - `https://www.das.nh.gov/purchasing` (bid PDFs under `/purchasing/docs/bids/`) + `https://apps.das.nh.gov/NHProcurement/Bid` (paginated bid board)
   - Dozens of state building bids/year (schools, DPW buildings, courts, hangars). Verified: Bid 3049-25 *Concord Main Building Rewiring* — **E000 Electrical Legend, E101–E112 Electrical Demo & New Work floor plans, panel schedules, E-10–E-12 partial one-line diagrams**; "Project Drawings" posted as free PDFs.
   - Vector PDFs, ~1–30 MB. Direct GET, no login. Downloaded; E-sheet list confirmed.

2. **Maryland eMMA (eMaryland Marketplace Advantage)** — VERIFIED
   - `https://emma.maryland.gov/page.aspx/en/rfp/request_browse_public` (JS portal); bid detail pages e.g. `/97132` (BCCC), `/96655` (BWI Concourse E)
   - All MD state agency construction IFBs/RFPs. Bid pages list explicit "Drawings" PDFs ("Appendix 13 – CC-624-230-001 Drawings.pdf", "Drawings – Addendum 4.pdf", zip volumes).
   - Public `bare.aspx/en/fil/download_public/<uuid>` links (scripted fetch hits an Ivalua interstitial — use a real browser).

3. **Massachusetts COMMBUYS (Periscope BSO)** — VERIFIED
   - `https://www.commbuys.com/bso/external/bidDetail.sdo?docId=...` (paginated site search)
   - Every MA municipality/school/college posts here. Verified: MassBay CC "24-36 Electrical Panel Replacement" with "Attachment C_Drawings.pdf"; frequent DCAMM electrical-category projects.
   - Direct download pattern `bidDetail.sda?docId=<bid>&downloadFileNbr=<n>&mode=download` — proven working, no auth.

4. **City of Philadelphia — PHLContracts** — VERIFIED
   - `https://www.phlcontracts.phila.gov/bso/external/bidDetail.sdo?docId=...`
   - Streets/Water Dept bids post complete plan sets. Verified: B2728162 signal plans — 6 pages, 2448×1584 pt D-size vector (conduit/detector/cabinet content); also PWD pump-station bids with "Plans Bid 2475-78.pdf" + "Reference Drawings".
   - Direct `...&mode=download&external=true` (36 MB pulled, no login).

5. **Connecticut State Colleges & Universities (CSCU)** — VERIFIED
   - e.g. `https://inside.southernct.edu/procurement-services/bids` (each CSCU campus similar)
   - Renovation/new-construction bid packages with **separate "Drawings" PDFs**; drawing lists include electrical demo plans ("DPME1 … Electrical Demolition Plans", Div-26).

6. **DC Department of General Services** — partial
   - `https://dgs.dc.gov/page/active-solicitations` — full RFP packages as single PDFs (82 pp incl. "Attachment A2 Existing Building Drawings"); design-build packages carry existing-conditions drawings; final E-sheets appear in later contract documents.

7. **Vermont BGS contracts** — partial
   - `https://bgs.vermont.gov/purchasing-contracting/contracts` — full contract/bid document PDFs per project; drawing files as separate parts. E-sheet density unconfirmed in sampled parts. curl needs browser UA (403 otherwise).

## B. State DOT electrical / traffic-signal standard sheet libraries (all direct PDF)

8. **NJDOT** — Standard Electrical Details 2007 (77 pp, D-size vector, signal/lighting/electrical plates) + ITS details (35 pp): `https://www.nj.gov/transportation/eng/documents/BDC/pdf/StandardElectricalDetails2007.pdf`, `.../elec/ITS/itsenglishnov2007/pdf/its_details.pdf`. VERIFIED.
9. **NYSDOT** — Standard Sheets 670 (Lighting) / 680 (Traffic Signals): per-sheet PDFs (e.g. `standard-sheets-us-repository/680-08_240501.pdf`) + compiled USC books (2026_1_stdsht_usc_book_4.pdf etc.; 670-01/02 lampposts, 680-01…680-17 signal poles/pullboxes/cabinets/heads/loops). VERIFIED.
10. **MassDOT** — Construction Standard Details + "Standard Drawings for Traffic Signals and Highway Lighting" (66 pp vector book: `https://www.mass.gov/doc/standard-drawings-for-traffic-signals-and-highway-lighting/download`). VERIFIED.
11. **CTDOT** — Traffic Engineering Standard Sheets: `CTDOT_TRAFFIC_STD.zip` (6.0 MB, signed PDFs: TR-1001 conduit, TR-1102 pedestals, TR-1105 signal/cable assignments, TR-1108 controllers, TR-1111 loops, TR-1114 bonding). VERIFIED.
12. **MDOT SHA** — Book of Standards Category 8 (signals/lighting): `https://apps.roads.maryland.gov/businesswithsha/bizstdsspecs/desmanualstdpub/publicationsonline/ohd/bookstd/toccat8.asp` — signal symbols, lighting legend/notes, structure foundations; one 20.4 MB complete PDF. VERIFIED.
13. **MaineDOT** — 2026 Standard Details complete book (`https://www.maine.gov/dot/sites/maine.gov.dot/files/inline-files/2026%20-%20STANDARD%20DETAILS%20-%20COMPLETE%20BOOK.pdf`): 626 junction boxes/signal foundations, 634 highway lighting, 643 traffic signals. VERIFIED (browser UA required).
14. **VTrans (VT)** — Standard Drawings library (`https://vtrans.vermont.gov/cadd/downloads/standard-drawings`; sheets like stdt133.pdf light pole foundations with conduit/grounding/weld). VERIFIED.
15. **WVDOT** — Standard Details Vol 1 & 2 (Vol II: 121 pp, 132 lighting / 21 electrical / 15 signal details). VERIFIED.
16. **DelDOT** — Standard Construction Details 2025 (wiki index with 223 PDF links; 2022-revision 28 MB set incl. electrical service pedestal, signal assemblies, lighting). VERIFIED (browser UA).
17. **DDOT (DC)** — Standard Drawings for Highways & Structures (index lists 320.02 standard symbols, signal cabinets, loop detectors, poles/luminaires; 2009–2013 vintage, mixed vector/scanned). VERIFIED.
18. **PennDOT** — Pub 148 (TC-8800 signal standards) / Pub 647 (ITS): live but fragmented across revision transmittals. Partial.

## C. Live but gated

- **PennBid (Bonfire)** `pennbid.bonfirehub.com` — PA/DE/MD/NJ/NY municipalities + school districts full plan sets; free vendor registration required.
- **DASNY via Camelot plan room** — CUNY/SUNY/OMH bids; digital download requires purchase.
- **NYS OGS on Bid Express** (`bidexpress.com/businesses/47471`) — free registration.
- **Penn State OPP** — Trimble Unity Construct account. **MBTA** — drawings on bidders-only FTP. **NJ SDA** — controlled access for prequalified firms.
- **NYC DDC FOIL** (`ddc.foil.nyc`) — executed contracts incl. drawings; covered by the harvest script.

## Dataset assembly notes

- Highest-yield E-sheet pipelines: **NH DAS attachments** (building E-plans + one-lines, free), **PHLContracts Streets bids** (D-size signal plans, free), **COMMBUYS electrical-category attachments** (free), **eMMA building IFBs** (browser).
- Standard-sheet sets (NJ/NY/MA/CT/MD/ME/VT/WV/DE/DC) give thousands of clean vector electrical detail sheets and true symbol legends (MDSHA MD-800, NYSDOT 670/680) — pretraining/complement to full building sets.
- Access: deldot.gov, bgs.vermont.gov, maine.gov 403 bare curl but serve browser UAs; eMMA and PennBid need a real browser pass.
- Not reported by design: RI (excluded/providenceri.gov), NYC SCA (email/registration), historical archives (pre-electrical era).
