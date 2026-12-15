# North American (US & Canada) Non-DOT Blueprint PDF Sources for YOLO27

**Project:** `TheDirepack/Construction_calculator` (YOLO27 flat-class electrical symbol detector)  
**Date:** December 14, 2026  
**Scope:** Publicly accessible, **non-DOT** architectural, commercial, institutional, healthcare, higher-ed, K-12, multi-family, transit-facility, and residential construction drawing PDF sources across the **United States and Canada** (shared NECA 100 / ANSI / CSA / IEEE North American electrical symbology), excluding portals already covered in your 1,027-PDF corpus (`blueprint_device_page_index.json`).

## Existing Corpus Baseline (Excluded to Avoid Duplicates)

- **US Federal (SAM.gov & USACE):** VA (`36C*`), GSA (`47P*`), DoD/USACE/NAVFAC/USAF (`w91*`, `w50*`, `usace_*`, `n00*`, `fa8*`)
- **US State DOTs (excluded going forward):** TxDOT (`*-plans.pdf`, `RFC_*`, `fj_*` — ~200+ sets), FDOT (`fdot_715_*`)
- **US State Non-DOT:** Missouri OA FMDC (~99 sets), Maine DAFS/BGS (~20 sets), WVHEPC (4 sets), Georgia GPR (2 `PE-*` files)
- **US Municipal / County:** Rockford, IL (`bid*`), Arlington, Joliet/JJC, Los Angeles County ADUs (3 sets)
- **US Higher Ed / K-12:** Midlands Technical College / SC OSE (`H59-*`, `MTC_*`), IDEA Public Schools TX, East Central College (`ecc_*`), KCC/CLC, Garrett College, URI Capital, `SU-*`
- **Residential:** `American_Farmhouse_*`, `la_county_adu_*`
- **Canada:** **0 existing sources** — completely untapped!

**Highest-value generalization gaps:** Canadian federal/provincial/multiplex plans, K-12/library low-voltage & telecom floor plans (`data_outlet`, `wap`, `panelboard`), non-DOT US state building portals, dense hospital/university lab renovations (`isolated_ground`, emergency/red-circuit, `tamper_resistant`, `duplex_gfci`, fire alarm), multi-family public housing & residential ADUs, and scanned/legacy architectural drawings.

## Master North American Scrapeability Matrix (Ranked by ROI)

| Tier | Region | Source | Building Types | Scrape Mechanism | Auth Required | Bulk Yield | Key Filter / Friction Note |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Tier 1** | **CA** | [CanadaBuys + Open Canada CSV](https://open.canada.ca/data/en/dataset/6abd20d4-7a1c-4b38-baa2-9525d0bb2fd2) | Federal buildings, NRC labs, Parks Canada, DND, RCMP | Daily Open Data CSV feed (2022–present + 70k legacy) + direct `/sites/default/files/webform/tender_notice/.../*_drawings_en.pdf` | None | **Massive** | Easiest bulk scrape in North America; filter out civil/roadway codes |
| **Tier 1** | **US** | [USAC E-Rate Form 470 Open Data](https://opendata.usac.org/E-Rate/E-Rate-FCC-Form-470-Tool-Data/jt8s-3q52) | K-12 schools & public libraries across all 50 states | Socrata REST JSON / OData / CSV API (`rfp_documents` URLs → `publicdata.usac.org` PDFs) | None | **Massive** | Goldmine for telecom/low-voltage (`data`, `wap`, IDF/MDF) & school floor plans |
| **Tier 1** | **CA** | [CMHC Housing Design Catalogue](https://www.housingcatalogue.cmhc-schl.gc.ca/) | ADUs, rowhouses, townhouses, fourplexes, sixplexes (7 regions) | Direct regional technical packages (PDF, CAD, BIM) | None | Medium (high diversity) | Full multiplex & residential sets tailored to regional Canadian codes |
| **Tier 1** | **CA** | [BC Bid](https://www.google.com/search?q=https%3A%2F%2Fwww.bcbid.gov.bc.ca%2F) | BC ministries, Crown corps (BC Hydro), health authorities, schools | Public browse & free document download | None (for docs) | High | Paid tier is only for e-Bidding/alerts; exclude BC MOTI highway bids |
| **Tier 1** | **CA** | [Nova Scotia Public Tenders](https://procurement-portal.novascotia.ca/) | NS departments, agencies, boards + MASH (cities, schools, hospitals) | Public search & free document download | None | Medium–High | Combined provincial + MASH sector in one feed |
| **Tier 1** | **US** | [Texas ESBD](https://www.txsmartbuy.gov/esbd) | State offices, HHS, universities, parks facilities | Public JSON search service behind `/esbd` | None | High | Filter NIGP `909-*` / `914-38`; exclude TxDOT (`601`) & `913-*` |
| **Tier 1** | **US** | [NC eVP](https://evp.nc.gov/solicitations/) | State agencies, 16 UNC campuses, 58 community colleges, local gov | Public Power Pages grid + direct `/_entity/annotation/<guid>/...` PDFs | None | High | Frequently attaches standalone `Electrical Drawings` PDFs |
| **Tier 1** | **US** | [City of Austin Finance Online](https://financeonline.austintexas.gov/afo/account_services/solicitation/solicitation_details.cfm?sid=143005) | Municipal buildings, libraries, fire stations, facilities | Static HTML with sequential `sid=` IDs + "Download All Files" & `Plans/Drawings.pdf` | None | High | Filter NIGP `909-*` / `914-38`; skip `913-*` street/paving |
| **Tier 1** | **US** | [Louisiana LaPAC](https://wwwcfprd.doa.louisiana.gov/osp/lapac/pubmain.cfm) | State agencies, universities, hospitals, local subdivisions | Plain ColdFusion HTML (`srchopen.cfm`) + direct click-to-download PDFs | None | Medium–High | Zero JS; addenda listed right under each bid; exclude LA DOTD |
| **Tier 1** | **US** | [Delaware Bids](https://bids.delaware.gov/) | State buildings (`GSS`, `OMB`), schools, agencies | Public portal + agency-prefixed `bidcondocs.delaware.gov/<AGENCY>/...` PDFs | None | Medium–High | Trivially exclude `/DOT/` path prefix |
| **Tier 1** | **US** | [Virginia eVA](https://mvendor.cgieva.com/Vendor/public/AllOpportunities.jsp) | State & local public buildings, higher ed | Public JSP listing + detail pages | None | High (~580+ open) | Filter out VDOT and non-construction goods/services |
| **Tier 1** | **US** | **5-State BuySpeed Family** ([COMMBUYS](https://www.google.com/search?q=https%3A%2F%2Fwww.commbuys.com%2Fbso%2F), [OregonBuys](https://www.google.com/search?q=https%3A%2F%2Foregonbuys.gov%2Fbso%2F), [Illinois BidBuy](https://www.google.com/search?q=https%3A%2F%2Fwww.bidbuy.illinois.gov%2Fbso%2F), [NJSTART](https://www.google.com/search?q=https%3A%2F%2Fwww.njstart.gov%2Fbso%2F), [NEVADAePro](https://nevadaepro.com/bso/view/search/external/advancedSearchBid.xhtml?openBids=true)) | State & municipal general building construction, schools | Shared `/bso/external/bidDetail.sdo?docId=...` HTML (+ CSV export on NEVADAePro) | None | **Very High (5 states, 1 scraper)** | Filter UNSPSC `72-13-00` / `72-15-15` or NIGP `909-*`; blacklist `ODOT`, `MassDOT`, `IDOT`, `NJDOT`, `NDOT` |
| **Tier 1** | **US** | **CivicPlus Municipal Pattern** (`/bids.aspx?bidID=...` + `/DocumentCenter/View/...`) | City/county fire stations, libraries, parks, public buildings | Standardized HTML table + direct PDF links across hundreds of US cities/counties | None | **Very High (1 scraper → 100s of cities)** | E.g., `newcastlede.gov`, `angelfirenm.gov`, etc.; filter out street/utility bids |
| **Tier 1** | **US** | **CA & OR Free Pre-Approved ADU Libraries** ([San Diego](https://www.sandiegocounty.gov/content/sdc/pds/bldg/adu_plans.html), [Encinitas](https://aducities.com/pre-approved-adu-plans/), [Carlsbad](https://snapadu.com/pre-approved-adu-plans/), [Escondido](https://escondido.gov/1207/Pre-Approved-ADU-Program-PAADU), [Sacramento](https://adu.cityofsacramento.org/Shelf-ready-plans), [Fresno](https://www.fresno.gov/adu), [Directory](https://www.aduzoning.org/pre-approved-adu-plans/)) | Residential ADUs & single-family homes | Static HTML with direct `.pdf`, `.zip`, and `.dwg` links | None | Medium (~50+ sets one-time) | Trivial grab; fixes US residential gap (dedupe Encinitas/La Mesa shared DZN plans) |
| **Tier 2** | **US** | [Michigan SIGMA VSS](https://sigma.michigan.gov/webapp/PRDVSS2X1/AltSelfService) | MI state facilities, public schools, parks | Public Guest Access (`AltSelfService`) PDF bid packages | None | Medium–High | Exclude MDOT; dynamic CGI Advantage UI |
| **Tier 2** | **US/CA** | **Univ. & Healthcare Portals** ([UC Davis Health](https://health.ucdavis.edu/facilities/work-with-us/contractors/out-to-bid), [USC](https://sc.edu/purchasing/solicitations/), [UNC Charlotte](https://facilities.charlotte.edu/), [SUNY Fredonia](https://www.google.com/search?q=https%3A%2F%2Fwww.fredonia.edu%2F), [UBC Tech Guidelines](https://www.technicalguidelines.ubc.ca/guidelines/260506-Standard_Drawings_UBCV_and_UBCO.pdf)) | Hospitals, clinical labs, campus buildings | Static HTML with direct PDF bid sets & Div 26 standards | None | Low–Medium | Dense clinical/lab receptacles & fire alarm; check UC Davis "bidding only" terms |
| **Tier 2** | **US** | **Public Housing Authorities** ([Seattle HA](https://www.google.com/search?q=https%3A%2F%2Fwww.seattlehousing.org%2F), [King County HA](https://www.google.com/search?q=https%3A%2F%2Fwww.kcha.org%2F), [Atlanta Housing](https://www.google.com/search?q=https%3A%2F%2Fwww.atlantahousing.org%2F), [Boise/Ada HA](https://www.google.com/search?q=https%3A%2F%2Fbcacha.org%2F)) | Multi-family apartments & residential retrofits | Direct PDF RFB/ITB packages & ShareFile links | None | Low–Medium | Bridges residential and commercial electrical symbology |
| **Tier 2** | **US** | [Florida VIP](https://vendor.myfloridamarketplace.com/search/bids), [PA eMarketplace](https://www.emarketplace.state.pa.us/), [SCBO](https://www.google.com/search?q=https%3A%2F%2Fscbo.sc.gov%2F), [Georgia GPR](https://ssl.doas.state.ga.us/gpr/) | State facilities, universities, local buildings | Public bid search portals / daily ads | None | Medium–High | Exclude FDOT/PennDOT/SCDOT/GDOT; GPR already has 2 files in corpus |
| **Tier 2** | **US** | [NPS eTIC](https://www.nps.gov/orgs/1804/dsctic.htm) (`pubs.etic.nps.gov`) & [Port of Seattle](https://www.google.com/search?q=https%3A%2F%2Fwww.portseattle.org%2F) | Visitor centers, historic buildings, airport terminals/concourses | Public web search UI / procurement PDFs | None | Very High (32,000+ eTIC) | eTIC = **scanned/rasterized** robustness; Port of Seattle = NEC 700/701/702 emergency power |
| **Tier 3** | **CA** | [Alberta APC](https://www.google.com/search?q=https%3A%2F%2Fpurchasing.alberta.ca%2F), [SaskTenders](https://www.google.com/search?q=https%3A%2F%2Fsasktenders.ca%2F), [Ontario Tenders](https://www.google.com/search?q=https%3A%2F%2Fontariotenders.app.jaggaer.com%2F), [Nunavut](https://www.google.com/search?q=https%3A%2F%2Fnunavuttenders.ca%2F), [GNWT](https://www.google.com/search?q=https%3A%2F%2Fcontracts.fin.gov.nt.ca%2F) | Provincial ministries, municipalities, schools, hospitals | Web portals (Jaggaer / GEM / custom) | Free vendor account required | High | Free to browse; login needed to download attachments |
| **Tier 3** | **US** | [Cal eProcure](https://www.caleprocure.ca.gov), [OhioBuys](https://ohiobuys.ohio.gov), [Maryland eMMA](https://emma.maryland.gov), [WA DES Bonfire](https://des.wa.gov/do-business-state/public-works-bidding), [WI DOA eBuilder](https://doa.wi.gov/Pages/DoingBusiness/DFD_News_and_Updates.aspx), [NY OGS Bid Express](https://ogs.ny.gov/design-construction), [MBTA](https://bc.mbta.com/business_center/bidding_solicitations/current_solicitations/) | State buildings, Title 24 CA, Ohio OFCC K-12, UW/WI state buildings, transit stations | PeopleSoft SPA / 4-digit CAPTCHA / free vendor login | None–Free account | High | Higher automation friction (Playwright, CAPTCHA, or free registration) |

## Canada — Non-DOT Blueprint PDF Sources

Canadian electrical drawings follow CSA / NECA-aligned North American symbology (receptacles, switches, troffers, exit signs, fire alarm, panelboards), making them directly compatible with your YOLO27 classes while adding fresh Canadian A&E drafting styles and metric/bilingual annotations.

### 1. CanadaBuys + Open Government CSV Feed (Highest-ROI Bulk Source)
- **Open Data Feed:** [CanadaBuys Tender Notices Dataset (Open Canada)](https://open.canada.ca/data/en/dataset/6abd20d4-7a1c-4b38-baa2-9525d0bb2fd2)
- **Portal:** [https://canadabuys.canada.ca/](https://www.google.com/search?q=https%3A%2F%2Fcanadabuys.canada.ca%2F)
- **What you get:** Federal building construction across Public Services and Procurement Canada (PSPC), National Research Council (NRC) labs, Parks Canada, DND facilities, and RCMP buildings.
- **Why it is S-Tier for scraping:**
  - The Government of Canada publishes **daily-refreshed Open Data CSVs** covering **Open tender notices**, **All tender notices from Aug 8, 2022 onward** (open + expired + cancelled), and **70,000+ legacy tenders (2009–2022)**.
  - Tender notices and full drawing PDFs require **zero login and zero account** (e.g., direct URLs like `https://canadabuys.canada.ca/sites/default/files/webform/tender_notice/<id>/<num>_drawings_en.pdf`).
  - Download one CSV, filter locally for building/electrical UNSPSC/GSIN categories (excluding highway/bridge/marine civil works), and fetch only `*_drawings_en.pdf` files (skipping duplicate French `_dessins_fr.pdf` files).

### 2. CMHC Housing Design Catalogue (Free Canadian Residential & Multiplex Sets)
- **URL:** [https://www.housingcatalogue.cmhc-schl.gc.ca/](https://www.housingcatalogue.cmhc-schl.gc.ca/)
- **What you get:** Standardized, regionally tailored Canadian infill housing designs covering **ADUs, rowhouses/townhouses, fourplexes, and sixplexes** across 7 Canadian regions (`BC`, `AB`, `ON`, `QC`, `SK & MB`, `NB/NL/NS/PE`, and `YT/NWT/NU`).
- **Why it is S-Tier:** Full **technical design packages** are free to download and include **complete drawing sets in PDF, CAD, and BIM**. Adds multi-unit residential electrical layouts (fourplexes/sixplexes) rarely seen in commercial bid portals.

### 3. BC Bid & Nova Scotia Public Tenders (No-Login Provincial Portals)
- **BC Bid ([bcbid.gov.bc.ca](https://www.google.com/search?q=https%3A%2F%2Fwww.bcbid.gov.bc.ca%2F)):** Covers BC ministries, Crown corporations (BC Hydro, ICBC), regional health authorities, and broader public sector buyers. **No login required to browse and free to download bid documents** (paid subscriptions apply only to online e-Bidding and email alerts). Exclude BC Ministry of Transportation highway tenders.
- **Nova Scotia Public Tenders ([procurement-portal.novascotia.ca](https://procurement-portal.novascotia.ca/)):** Combines NS provincial departments, agencies, boards, and the entire **MASH sector** (Municipalities, Academic institutions, Schools, Hospitals) in one portal. **No login required to search and free document downloads.**

### 4. Canadian University & Municipal Standards
- **UBC Technical Guidelines ([Division 26 Standard Drawings](https://www.technicalguidelines.ubc.ca/guidelines/260506-Standard_Drawings_UBCV_and_UBCO.pdf)) & Campus Planning (`planning.ubc.ca`):** Standard Canadian university electrical/fire-alarm drawings (PDF + AutoCAD) and building floor plans (`E101` lighting + fire alarm layouts).

### 5. Free-Registration Canadian Provincial & Territorial Portals (Tier 3)
Free to browse publicly, but require a **free vendor account** to download full PDF drawing packages:
- **Alberta Purchasing Connection ([purchasing.alberta.ca](https://www.google.com/search?q=https%3A%2F%2Fpurchasing.alberta.ca%2F)):** Ministries, municipalities, school boards, and universities (free work-email account required to download docs).
- **SaskTenders ([sasktenders.ca](https://www.google.com/search?q=https%3A%2F%2Fsasktenders.ca%2F)):** Saskatchewan ministries, Crown corporations, municipalities, school divisions, and health organizations (free account required for downloads; some bids route to the free GEM Supplier Portal).
- **Ontario Tenders Portal ([ontariotenders.app.jaggaer.com](https://www.google.com/search?q=https%3A%2F%2Fontariotenders.app.jaggaer.com%2F)):** Ontario provincial procurement on Jaggaer (free registration).
- **Nunavut Tenders ([nunavuttenders.ca](https://www.google.com/search?q=https%3A%2F%2Fnunavuttenders.ca%2F)) & GNWT ([contracts.fin.gov.nt.ca](https://www.google.com/search?q=https%3A%2F%2Fcontracts.fin.gov.nt.ca%2F)):** Territorial public building construction (one-time free registration on first download).
- **New Brunswick NBON ([nbon-rpanb.gnb.ca](https://www.google.com/search?q=https%3A%2F%2Fnbon-rpanb.gnb.ca%2F)):** Free vendor account, but registration can take ~2 weeks to approve.

## United States — Tier 1 High-Volume Plain-HTTP & API Non-DOT Sources

### 6. USAC E-Rate FCC Form 470 Open Data (S-Tier K-12 & Library API)
- **Dataset & Socrata API:** [E-Rate FCC Form 470 Tool Data](https://opendata.usac.org/E-Rate/E-Rate-FCC-Form-470-Tool-Data/jt8s-3q52) (`https://opendata.usac.org/resource/jt8s-3q52.json`)
- **What you get:** Every US K-12 school district and public library seeking federal E-Rate Category 2 Internal Connections funding (structured cabling, WAPs, data outlets, IDF/MDF closets, switches) uploads its RFP and floor-plan/map attachments to USAC.
- **Why it is S-Tier:** Updated daily with a public **Socrata REST JSON / OData / CSV API** and zero login. Query records where `service_request_rfp_attachment > 0` and filter `rfp_documents` URLs (`https://publicdata.usac.org/EPC/Prd/Form470/...`) for filenames containing `map`, `plan`, `floor`, `drawing`, `cabling`, or `elec`. Huge boost for `data_outlet` (`data`, `wap`, `telephone_outlet`, `catv_outlet`), `panelboard`, and school floor-plan diversity across all 50 states.

### 7. Texas Electronic State Business Daily (ESBD)
- **URL:** [https://www.txsmartbuy.gov/esbd](https://www.txsmartbuy.gov/esbd)
- **What you get:** State-agency building construction RFPs (Health & Human Services Commission, Texas Facilities Commission, Parks & Wildlife, state universities) — distinct from TxDOT highway plans.
- **How to scrape:** Backed by a public JSON search service with no authentication. Filter by NIGP `909-*` (Building Construction) and `914-38` (Electrical), excluding TxDOT (`agencyNumber` 601) and `913-*` highway codes.

### 8. North Carolina electronic Vendor Portal (NC eVP)
- **URL:** [https://evp.nc.gov/solicitations/](https://evp.nc.gov/solicitations/)
- **What you get:** Building construction across NC state agencies, all 16 UNC System universities, all 58 community colleges, and local governments. Frequently attaches standalone electrical PDFs (e.g., `Electrical Drawings - Stilley Station.pdf`).
- **How to scrape:** Public Microsoft Power Pages grid (`evp.nc.gov/solicitations/details/?id=<uuid>`) with direct `/_entity/annotation/<guid>/<entity-guid>` PDF download URLs and no login.

### 9. City of Austin — Austin Finance Online (AFO)
- **URL:** [https://financeonline.austintexas.gov/afo/account_services/solicitation/solicitation_details.cfm?sid=143005](https://financeonline.austintexas.gov/afo/account_services/solicitation/solicitation_details.cfm?sid=143005) (example solicitation)
- **What you get:** Municipal buildings, libraries, fire stations, parks facilities, and utility buildings.
- **How to scrape:** Static HTML with sequential numeric `sid=` IDs, a **Download All Files** link, and explicit per-file labels (`Plans/Drawings.pdf`, `Addendum - 1.pdf`). Filter by NIGP `909-*` / `914-38` and exclude `913-*` street/sidewalk/paving bids.

### 10. Louisiana LaPAC & Delaware Bids (Zero-JS State Portals)
- **Louisiana LaPAC ([pubmain.cfm](https://wwwcfprd.doa.louisiana.gov/osp/lapac/pubmain.cfm) / `srchopen.cfm`):** Classic zero-JS ColdFusion HTML covering Louisiana state agencies, universities, hospitals, and political subdivisions, with direct PDF links and addenda listed directly beneath each bid number. Exclude LA DOTD.
- **State of Delaware Bids ([bids.delaware.gov](https://bids.delaware.gov/)):** Hosts direct unauthenticated PDFs on `bidcondocs.delaware.gov/<AGENCY>/...` (e.g., `/GSS/` Government Support Services, `/OMB/` Facilities Management) — trivially skip `/DOT/`.

### 11. Virginia eVA Public Opportunities
- **URL:** [https://mvendor.cgieva.com/Vendor/public/AllOpportunities.jsp](https://mvendor.cgieva.com/Vendor/public/AllOpportunities.jsp)
- **What you get:** ~580+ active state agency, public university, and local government solicitations with public detail pages and attachments. Filter out VDOT and non-construction goods/services.

### 12. Multi-State BuySpeed / Periscope Portals (1 Scraper → 5 States)
Five US states run the exact same BuySpeed eProcurement software (`/bso/external/bidDetail.sdo?docId=...`):
- **Massachusetts COMMBUYS:** [https://www.commbuys.com/bso/](https://www.google.com/search?q=https%3A%2F%2Fwww.commbuys.com%2Fbso%2F)
- **OregonBuys:** [https://oregonbuys.gov/bso/](https://www.google.com/search?q=https%3A%2F%2Foregonbuys.gov%2Fbso%2F)
- **Illinois BidBuy:** [https://www.bidbuy.illinois.gov/bso/](https://www.google.com/search?q=https%3A%2F%2Fwww.bidbuy.illinois.gov%2Fbso%2F)
- **New Jersey NJSTART:** [https://www.njstart.gov/bso/](https://www.google.com/search?q=https%3A%2F%2Fwww.njstart.gov%2Fbso%2F)
- **Nevada NEVADAePro:** [https://nevadaepro.com/bso/view/search/external/advancedSearchBid.xhtml?openBids=true](https://nevadaepro.com/bso/view/search/external/advancedSearchBid.xhtml?openBids=true) *(exposes built-in Export to CSV/Excel on public search results)*
- **How to scrape:** One crawler handles all five portals. Filter for building construction (`UNSPSC 72-13-00`, `72-15-15` Electrical, or NIGP `909-*` / `914-38`) and blacklist DOT agencies (`MassDOT`, `ODOT`, `IDOT`, `NJDOT`, `NDOT`) plus highway NIGP `913-*`. Skip bids whose description redirects to `Projectdog.com`.

### 13. CivicPlus Municipal Bid Engine Pattern (1 Scraper → Hundreds of US Cities/Counties)
Hundreds of US cities and counties run **CivicPlus Bid Postings** (`/bids.aspx?bidID=...` paired with `/DocumentCenter/View/...` direct PDFs) with zero login — e.g., New Castle County, DE (`newcastlede.gov/bids.aspx?bidID=431`), Angel Fire, NM (`angelfirenm.gov/bids.aspx?bidID=36`), and many others. A single lightweight HTML parser can crawl any CivicPlus `/bids.aspx` index page and download building-electrical PDFs.

### 14. US Free Pre-Approved Residential & ADU Plan Libraries (~50+ Free Sets)
- **County of San Diego:** [Dwelling Unit Building Plans](https://www.sandiegocounty.gov/content/sdc/pds/bldg/adu_plans.html) — 6 detached ADU sets (Plans A–F, 600–1,200 sq ft) + 2 full single-family house sets (Plans G–H, 1,500–1,728 sq ft) in 36"×24" PDF, 17"×11" PDF, and CAD.
- **City of Encinitas (PRADU):** 8 free permit-ready ADU sets (studio through 3BR) from two design firms (Design Path Studio & DZN; note La Mesa shares the DZN set, so deduplicate by SHA-256).
- **City of Carlsbad:** 4 free permit-ready ADU sets (400–1,000 sq ft), refreshed November 2026.
- **City of Escondido:** [Pre-Approved ADU Program (PAADU)](https://escondido.gov/1207/Pre-Approved-ADU-Program-PAADU) — 4 free detached ADU sets (PDF + ZIP), plus an open **Development Projects Archive** on the same page covering commercial, school, and multifamily submittals.
- **City of Sacramento:** [Shelf-Ready ADU Plans](https://adu.cityofsacramento.org/Shelf-ready-plans) — 3 free all-electric detached ADU sets updated to the 2022 Residential Code.
- **City of Fresno:** [Standard ADU Program](https://www.fresno.gov/adu) — 5 free pre-approved sets (347–1,015 sq ft, including an ADU-over-garage).
- **Additional Free Municipal ADUs:** Tracked in the [ADU Zoning Pre-Approved Plans Directory](https://www.aduzoning.org/pre-approved-adu-plans/) and [ADU Cities Directory](https://aducities.com/pre-approved-adu-plans/), including **Chula Vista, CA** (12 sets including mirrored), **La Mesa, CA** (5 PDF sets), **San Marcos, CA**, **Fontana, CA** (3 sets), **Eugene, OR** ([Select an ADU Design](https://www.eugene-or.gov/4979/Select-an-ADU-Design) — "The Joel" is free), and **Salem, OR** (1 free ready-build set).

## United States — Tier 2 Specialized & Moderate-Volume Non-DOT Sources

### 15. Healthcare & Public University Facilities Portals
- **UC Davis Health — Out to Bid:** [https://health.ucdavis.edu/facilities/work-with-us/contractors/out-to-bid](https://health.ucdavis.edu/facilities/work-with-us/contractors/out-to-bid) — Free hospital/clinical bidding packages (very dense isolated-ground, emergency/red-circuit, tamper-resistant, GFCI, and fire alarm symbols). *(Bid books carry "for bidding purposes only" language; keep raw PDFs internal.)*
- **University of South Carolina Purchasing:** [https://sc.edu/purchasing/solicitations/](https://sc.edu/purchasing/solicitations/) — Direct PDF campus construction sets.
- **UNC Charlotte Facilities Management:** [https://facilities.charlotte.edu/](https://facilities.charlotte.edu/) — Full electrical bid sets (`E001` symbol legends, power/lighting plans, and schedules).
- **Other `.edu` Facilities Archives:** SUNY Fredonia (`fredonia.edu`), Central Washington University (`cwu.edu`), UT Health Houston (`uth.edu`), and Williamson County Schools (`wcs.edu`) publish unauthenticated PDF bid sets (`E101`/`E1.01`).

### 16. Public Housing Authorities, Municipal Archives & Transit/Port Facilities
- **Public Housing Authorities (Multi-Family Residential):**
  - **Seattle Housing Authority ([seattlehousing.org](https://www.google.com/search?q=https%3A%2F%2Fwww.seattlehousing.org%2F))** & **King County Housing Authority ([kcha.org](https://www.google.com/search?q=https%3A%2F%2Fwww.kcha.org%2F))** — Direct PDF RFB/ITB packages and addenda for multi-family apartment properties.
  - **Atlanta Housing ([atlantahousing.org](https://www.google.com/search?q=https%3A%2F%2Fwww.atlantahousing.org%2F))** & **Boise City/Ada County Housing Authorities ([bcacha.org](https://www.google.com/search?q=https%3A%2F%2Fbcacha.org%2F))** — Public PDF/ShareFile electrical retrofit & renovation packages.
- **Municipal / County Facilities (Non-DOT):**
  - **Will County, IL Purchasing (Awarded Bids):** Direct PDF building packages (`E-101` Power & Data Plans, fire alarm).
  - **City of Mobile, AL Bids ([cityofmobile.gov/bids/](https://www.google.com/search?q=https%3A%2F%2Fwww.cityofmobile.gov%2Fbids%2F)):** Direct PDF bid binders for museums, civic centers, and city buildings.
  - **City of Rochester, NH ([rochesternh.gov](https://www.google.com/search?q=https%3A%2F%2Fwww.rochesternh.gov%2F)):** Municipal facility bids (Fire Department renovations with `E101`, `E202`, `FA101`, `TC101`).
- **Port & Airport Facilities:**
  - **Port of Seattle ([portseattle.org](https://www.google.com/search?q=https%3A%2F%2Fwww.portseattle.org%2F)):** Airport terminal/concourse NEC 700/701/702 emergency power, generator, and switchgear bridging documents.

### 17. Additional US State Portals & Federal Archives
- **Michigan SIGMA VSS ([AltSelfService](https://sigma.michigan.gov/webapp/PRDVSS2X1/AltSelfService)):** Public guest access for Michigan state facilities and public school bids (exclude MDOT).
- **Florida VIP ([vendor.myfloridamarketplace.com/search/bids](https://vendor.myfloridamarketplace.com/search/bids)) & PA eMarketplace ([emarketplace.state.pa.us](https://www.emarketplace.state.pa.us/)):** Public state bid search portals (exclude FDOT/PennDOT).
- **South Carolina SCBO ([scbo.sc.gov](https://www.google.com/search?q=https%3A%2F%2Fscbo.sc.gov%2F)):** Daily official advertisement board for all SC state agency & university building contracts >\$100k, linking to agency PDFs.
- **Georgia GPR ([ssl.doas.state.ga.us/gpr/](https://ssl.doas.state.ga.us/gpr/)):** Public `eventDetails?eSourceNumber=...` pages (~460+ open bids; already has 2 `PE-*` files in corpus).
- **National Park Service eTIC ([NPS TIC](https://www.nps.gov/orgs/1804/dsctic.htm), `pubs.etic.nps.gov`):** 32,000+ digitized drawings with per-park downloads — highest-value source for **scanned/rasterized and legacy drafting styles**.
- **VA Technical Information Library ([cfm.va.gov/til/](https://www.google.com/search?q=https%3A%2F%2Fwww.cfm.va.gov%2Ftil%2F)):** Standard Division 26 electrical symbol/detail sheets ([Div 26 All Details](https://www.cfm.va.gov/til/sDetail/sDetail-Div26-PDF.pdf)) and CBOC clinic prototype layouts.

## Tier 3: Higher-Friction or Gated US Portals (Use Only If Needed Later)

- **Cal eProcure ([caleprocure.ca.gov](https://www.caleprocure.ca.gov)):** High-value California Title 24 electrical plans (heavy occupancy sensors, daylighting controls, emergency lighting), but requires Playwright for a 2-stage PeopleSoft click (`#RESP_INQ_DL0_WK_AUC_DOWNLOAD_PB` → `PV_ATTACH_WRK_SCM_DOWNLOAD$2`).
- **OhioBuys ([ohiobuys.ohio.gov](https://ohiobuys.ohio.gov)):** Public Ohio OFCC K-12 school and state building bids require passing a 4-digit visual CAPTCHA per session.
- **Wisconsin DOA / DFD ([doa.wi.gov](https://doa.wi.gov/Pages/DoingBusiness/DFD_News_and_Updates.aspx) → `eBuilder2.wi.gov`):** Transitioned from WisBuild to eBuilder; requires creating a free bidder account and accepting package invitations (single-PDF drawing sets up to 2 GB).
- **Maryland eMMA ([emma.maryland.gov](https://emma.maryland.gov)):** Public search, but downloading the attachment ZIP requires a free vendor login.
- **Washington DES ([deswa.bonfirehub.com](https://des.wa.gov/do-business-state/public-works-bidding)):** Runs on Euna/Bonfire Hub (requires free vendor registration).
- **NY OGS Design & Construction ([ogs.ny.gov/design-construction](https://ogs.ny.gov/design-construction)) & MBTA ([bc.mbta.com](https://bc.mbta.com/business_center/bidding_solicitations/current_solicitations/)):** Both use Bid Express / free registration (only `online.ogs.ny.gov/dncaddenda/` PDFs remain unauthenticated on NY OGS).

## Verified Skip List (Paid, Preview-Only, or Non-NECA)

- **MERX ([merx.com](https://www.google.com/search?q=https%3A%2F%2Fwww.merx.com)):** Paid subscription (\$50–\$167/mo billed annually) for most documents; covers Manitoba, Newfoundland & Labrador, Ottawa, and Winnipeg.
- **bids&tenders ([bidsandtenders.ca](https://www.google.com/search?q=https%3A%2F%2Fwww.bidsandtenders.ca)):** Paid subscription (\$549–\$1,999/yr or pay-per-bid) to download documents for most Canadian municipal/MASH buyers (including Yukon and Ontario school boards/hospitals).
- **Biddingo ([biddingo.com](https://www.google.com/search?q=https%3A%2F%2Fwww.biddingo.com)):** Paid membership (~\$250/yr after 30-day trial).
- **Quebec SEAO ([seao.gouv.qc.ca](https://www.google.com/search?q=https%3A%2F%2Fseao.gouv.qc.ca)):** Free to read notices, but primarily French-language and many bid document downloads carry per-tender fees.
- **Roanoke, VA Residential Plans Library & South Bend, IN Neighborhood Infill:** Only preview sheets/catalogs are free; full construction/electrical drawing sets must be purchased.
- **Eugene, OR ADU Library (12 of 13 plans):** Only "The Joel" is free; the remaining 12 cost \$500 each.
- **UK / EU Public Planning Portals:** Use IEC 60617 electrical symbology rather than North American NECA 100 / ANSI / CSA conventions.

## Practical Non-DOT Scraping & Deduplication Playbook

1. **Best First 4 Fetchers to Build (Maximum Non-DOT Yield per Line of Code):**
   - **CanadaBuys Open CSV Fetcher:** Download the daily Open Canada CSV (`All tender notices 2022–present`), filter locally for building/electrical categories, and pull `*_drawings_en.pdf` directly with zero HTML scraping.
   - **USAC E-Rate Form 470 Socrata API Fetcher:** Query `https://opendata.usac.org/resource/jt8s-3q52.json` for Category 2 cabling/network RFPs with floor-plan/map PDFs across all 50 states' K-12 schools and libraries.
   - **CMHC + US Free ADU One-Shot Grabber:** Pull all 7 regional CMHC multiplex/ADU technical packages + San Diego, Encinitas, Carlsbad, Escondido, Sacramento, and Fresno ADUs (~50+ sets) to close your residential/multi-family gap.
   - **BuySpeed 5-State Crawler + Texas ESBD + NC eVP + Austin AFO + Louisiana LaPAC + Delaware Bids:** Plain HTTP/JSON/HTML scrapers for continuous US commercial/institutional non-DOT building plans.
2. **Strict Non-DOT Commodity & Agency Filters:**
   - **Include:** NIGP `909-*` (Building Construction), `910-*` (Building Maintenance/Repair), `914-38` (Electrical); UNSPSC `72-13-00` (General Building Construction), `72-15-15` (Electrical System Services); CanadaBuys building/electrical GSIN/UNSPSC construction classes.
   - **Exclude:** NIGP `913-*` (Highway/Road/Bridge/Sidewalk), `912-*` heavy civil/grading, `/DOT/` URL paths, and agency names matching `DOT`, `TxDOT`, `FDOT`, `ODOT`, `VDOT`, `MassDOT`, `IDOT`, `NJDOT`, `NDOT`, `MDOT`, `PennDOT`, `GDOT`, `DOTD`, `MOTI`.
3. **Pre-Download Filename Triage & Ingestion:**
   - Download only PDFs whose link text or filename matches building-plan hints (`plan`, `drawing`, `elec`, `mep`, `bid set`, `addend`, `e10`, `e00`, `arch`, `map`, `floor`) while skipping `spec`, `manual`, `front end`, `bid form`, `wage`, `insurance`, `attendance`, `tabulation`, and `_fr.pdf` duplicates.
   - Deduplicate by `SHA-256` against `blueprint_device_page_index.json` before Drive upload, and route any file `> 10 MB` through `split_large_blueprints_v3_resilient.py` (`< 9 MB` chunks, `ELECTRICAL_ONLY = False`).
4. **High-Yield Ad-Hoc Discovery Queries (US & Canada):**
   - `site:.gov filetype:pdf ("E101" OR "E1.01" OR "E2.01") ("POWER PLAN" OR "LIGHTING PLAN") -dot -txdot -fdot -site:mo.gov -site:sam.gov`
   - `site:.edu filetype:pdf ("E001" OR "E101") ("ELECTRICAL" OR "RECEPTACLE") ("BID SET" OR "CONSTRUCTION DRAWINGS")`
   - `site:.gc.ca OR site:.ca filetype:pdf ("E101" OR "E-101" OR "ELECTRICAL PLAN") ("LIGHTING" OR "RECEPTACLE")`
   - `"bids.aspx?bidID=" "DocumentCenter/View" ("electrical" OR "drawings" OR "plans") site:.gov -dot`
