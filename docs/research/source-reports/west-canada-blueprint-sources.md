# Verified blueprint sources — US West + Canada (subagent, 2026-12-14)

All URLs fetched live (curl + pdfinfo/pdftotext, or live listing + indexed document text where CLI was bot-blocked, stated below).

## US West

1. **WSDOT Standard Plans + Plan Sheet Library** — `https://apps.wsdot.wa.gov/engineering-standards/all-manuals-and-standards/standard-plans`; IS-section (Illumination/Signals/ITS) `https://wsdot.wa.gov/engineering-standards/all-manuals-and-standards/plan-sheet-library/illumination-signals-and-its` — ~500 standard sheets (J-series signal electrical details, grounding, conductor schedules, service connections); full manual ~462 MB. Vector; direct GET. VERIFIED (`j21.20-01_e.pdf` downloaded).
2. **CDOT S-Standard Plans** — `https://www.codot.gov/safety/traffic-safety/design/s-standards` — ~35 sets/~300 sheets; S-613-4 traffic-signal one-line diagrams with feeder/panel schedules; S-613-1/2 roadway lighting. Vector; browser needed on asset paths (JSON 404 to plain curl). VERIFIED via indexed text.
3. **ADOT Signal/Lighting standards + project plan sets** — `https://azdot.gov/business/engineering-and-construction/traffic/signals-and-lighting-standard-sls-drawings` — ~120 standard drawings (T.S. 0-2 Plan Symbols) + complete project sets (SR73 Canyon Day lighting set, 13 sheets). VERIFIED (downloaded set).
4. **HIePRO + HDOT** — `https://hiepro.ehawaii.gov` — **complete HDOT construction plan sets as free attachments** (Kailua Rd 61D-01-23: 40+ pp with Electrical Notes/Details/Plans sheets 69–82; H-1 resurfacing Highway Electrical Plans 353–377) + HDOT standards 622/623. Vector CADD PDFs, 1–60 MB. VERIFIED (downloaded sets).
5. **Montana State University PDC bids** — `https://www.montana.edu/pdc/projects/bids.html` — every advertised project posts **full bid sets free**: Project Manual + complete Plans PDF. Verified: Molecular Bioscience Renovations 78-page Plans with E000–E112+ (182 electrical keyword hits); Renne Library addendum EL101 electrical schedules. Vector, 5–80 MB. Designer copyright — internal training only, no redistribution. VERIFIED.
6. **OpenGov Procurement portals** — `https://procurement.opengov.com/portal/seattle|phoenix|avondaleaz|achdidaho` — public-works solicitations with full plan-set attachments (SPD East Precinct Boiler Replacement Plan Sets, Justice Center Lighting Controls Replacement, North Transfer Station Drawings, Avondale lift-station Final Plans/Redlines/1995 As-Builts). Dozens per city. Cloudflare challenges scripted clients — browser downloads. VERIFIED (pages + attachment inventories).
7. **Nevada SPWD on QuestCDN** — `https://publicworks.nv.gov/bids/bid-advertisements` → qcpi.questcdn.com — fire-alarm/electrical upgrades; free reduced-res viewing, $22–42 full-res download (targeted use only). VERIFIED.

## Canada

8. **CanadaBuys (PSPC + departments)** — `https://canadabuys.canada.ca/en/tender-opportunities` (attachments under `/sites/default/files/webform/tender_notice/<id>/`) — federal construction tenders with direct drawing PDFs (DFO Steveston electrical package E-100/E-101/102/103, Health Canada drawing annexes, RCMP tender drawing sets). Crown copyright / designer-sealed; internal training standard. Direct GET, no login. VERIFIED (downloaded E-103, 4 pp vector).
9. **BC Bid** — `https://bcbid.gov.bc.ca/page.aspx/en/rfp/request_browse_public` — all BC public-sector RFx; drawing attachments routine and public ("1239-202 Issued for Tender Drawings", "Appendix E – Drawings.pdf", zips). Public download links (one-click page; not cleanly scriptable). VERIFIED.
10. **Alberta Purchasing Connection** — `https://purchasing.alberta.ca/posting/<APC-Ref>` — Alberta Infrastructure/Transportation + 60+ school boards post ITBs with **free drawing downloads** (Elk Island "Brentwood Elementary — Electrical Distribution Upgrade" + 1964/1970 record-drawing sets 26/30 MB; "Vera M. Welsh Elementary" addenda with **"Electrical Drawings – Signed" PDFs 7.5/9.9/14.2 MB** + 100–458 MB historic volumes). SPA — browser. VERIFIED (posting pages).
11. **City of Winnipeg MatMgt** — `https://legacy.winnipeg.ca/MatMgt/FolderContents.asp?ADDENDUM=2026` (docs under `/finance/findata/matmgt/documents/`) — every tender posts direct PDFs (598-2026 City Hall electrical work: `Appendix_C_Electrical_Record_Drawings.pdf` one-line 350 kVA service, 22 MB; years of archives). Direct GET. VERIFIED (downloaded).
12. **Infrastructure Ontario** — P3 RFPs public but drawings in gated data room; King's Printer copyright, reference-only. VERIFIED (public docs only).
13. **SEAO Québec** — `https://seao.gouv.qc.ca` — notices free, document packages mostly paid. VERIFIED.

## Checked and rejected
DCC (MERX fees), Toronto (Ariba/Biddingo), Vancouver BC (Jaggaer), GCA of Hawaii planroom (session-gated), Idaho DPW (manuals not drawings), UW/ASU (Workday/SciQuest), Ontario Tenders Portal (free registration), QuestCDN-hosted agencies generally (paid full-res).

**Bottom line:** highest-yield no-cost sources: HIePRO (complete HDOT electrical plan sets), MSU PDC (complete building A/E sets with E-sheets), ADOT, WSDOT, CanadaBuys, BC Bid, Alberta Purchasing Connection, Winnipeg.
