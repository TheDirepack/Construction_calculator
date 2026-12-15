# Verified government sources — North America (US + Canada) (subagent, 2026-12-14)

For every source below the live listing was fetched AND at least one actual document downloaded/inspected (pdftotext + pdfinfo), unless marked partial.

## A. File-verified

1. **WisDOT highway lettings** — `https://wisconsindot.gov/Pages/doing-bus/contractors/hcci/bid-let.aspx` (letting pages `/hcci/bid-let/2026/20261208.aspx`); plan pattern `https://wisconsindot.gov/hccidocs/bid-let/{year}/{letting}/plans-proposals/{proposal#}plan.pdf` — ~12 lettings/yr, dozens of contracts each, archives to 2015; hundreds of vector plan sets (6–52 MB) with signal/temporary-signal/roadway-lighting sheets. Trivially scrapable. VERIFIED (3 plan PDFs).
2. **NCDOT lettings** — `https://connect.ncdot.gov/letting/Pages/default.aspx`; letting details `.../Letting-Details.aspx?let_date=...&let_type=11`; plans like `.../Division 11 Letting/12-17-2026/DK00513 PLANS.pdf` — 14 division + central lettings, weekly; vector 22×34 (5–30 MB); utility/traffic-signal sheets. VERIFIED (3 plans).
3. **Iowa DOT bid documents** — `https://ia.iowadot.gov/contracts/biddocuments/{month}{year}`; per-contract ZIPs at `https://secure.iowadot.gov/contracts/{letting}/{NNN}_{project}_eFiles_(Road).zip` and full-proposal ZIPs (9–68 MB) containing the full vector plan scroll (17×11) + native CADD. VERIFIED (ZIP downloaded, 80-page scroll extracted).
4. **Montana State University PDC** — `https://www.montana.edu/pdc/projects/bids.html` — ~40+ projects, direct Plans/Manual/Addenda PDFs. Verified Molecular Bioscience set: 78 pp, 42×30 vector, ELECTRICAL ONE-LINE DIAGRAM, panel schedules, lighting plans, fire-alarm set (283 electrical hits). VERIFIED (2 sets).
5. **OpenGov Procurement portals + document CDN** — portals `https://procurement.opengov.com/portal/{agency}` (listing 403 to scripts — browser or JSON API), documents at `https://media.governmentnavigator.com/media/bid/{id}_{name}.pdf` — hundreds of agencies; full packages (specs+drawings, 300–1,000+ pp). Verified package: 945 pp with ED1.1 Electrical Demolition, EL1.1 Lighting Floor Plan, EL8.1 Luminaire Schedule, panel schedules (790 electrical hits). Google-indexed CDN URLs are directly fetchable. VERIFIED.
6. **City of Surrey BC tender documents** — `https://www.surrey.ca/sites/default/files/media/tender_docs/...pdf` — dozens of municipal ITTs; RCMP Interior Renovations ITT (98 pp) drawing index has E0.00–E0.04 electrical sheets; letter-reduced combined packages 1.8–2.5 MB. VERIFIED (2 ITTs).
7. **Regional District of Central Kootenay BC** — `https://www.rdck.ca/wp-content/uploads/2026/10/PRJ26002_OOT-TS-Upgrades-RFT-Package_261030.pdf` style packages — full RFT (206 pp) with E-00…E-03 electrical sheets. VERIFIED.

## B. Listing-verified, gated

8. **TxDOT Plans Online** — click-through license, then FTP area (plans 21 days pre-letting); "copyrighted, no resale", free. FTP refused connections from sandbox. Partial.
9. **SFPUC BIDS** — `https://webapps.sfpuc.org/bids` (bid IDs enumerable); documents in SFBid portal (free registration). Partial.
10. **MWRD Chicago** — `https://apps.mwrd.org/ContractAnnouncements/` + `Bid_Documents/...pdf` direct; current cycle letters only so far. Partial.
11. **Montana A&E Division** — `https://doa.mt.gov/AE/` — ITBs/bid tabs direct; drawing hosting varies. Partial.
12. **CivicPlus DocumentCenter pattern** — `{state}-{entity}.civicplus.com/DocumentCenter/View/{id}` — specs/addenda direct; plans often off-portal. Partial.

## C. Not usable from scripts
GDOT (403), NECO (refused), canadabuys/BC Bid/SEAO/SaskTenders (browser needed), TVA/Fermilab/NAB USACE (403), MnDOT E-Plan Room ($6/set), Edmonton (Ariba), Virginia Tech (eVA), NYC SCA (purchase).

## Pipeline notes
- Best building-E-series yield: **MSU PDC** (refreshed continuously) and the **OpenGov/`media.governmentnavigator.com` CDN** (search `media.governmentnavigator.com media/bid "EL1.1"`; open GET once URL known).
- Best signal/lighting volume with enumerable URLs: **WisDOT / NCDOT / Iowa DOT** (Iowa ships plan scrolls inside ZIPs).
- Canada without browser: **Surrey + RDCK**; PSPC/BC Bid/SEAO tier needs a browser session.
