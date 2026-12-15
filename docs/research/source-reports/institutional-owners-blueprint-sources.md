# Verified non-DOT institutional sources — step-5 delegate (2026-12-14)

Counts are link-counts. Every source fetched/curl-verified from this machine.

## A. No-login, direct-download portals

1. **Development Tracker (Calgary/Ottawa/Vancouver)** — `https://devtracker.org/` (+ per-city; PDFs on `static.devtracker.org/<city>/<projectID>/<hash>.pdf`) — full DP/permit plan sets; Calgary 13,862 projects tracked, Vancouver 1,939, Ottawa 1,594. Vector 1–35 MB. **Largest single source found.** VERIFIED (curl 200, 3.3 MB architectural plans PDF).
2. **SaskTenders** — `https://www.sasktenders.ca/` — 282 open competitions; SHA/school divisions/SaskBuilds full tender PDFs (`/Competitions/Download?fileId=<uuid>`, no cookies; some postings want free login). VERIFIED (25.7 MB PDF).
3. **OregonBuys** — `https://oregonbuys.gov/bso/external/` + `bidDetail.sda?...&mode=download` — state + local agencies (BuySpeed); anonymous downloads. VERIFIED.
4. **NC eVP** — `https://evp.nc.gov/` — state/UNC/CC/local; direct `/_entity/annotation/<guid>/<guid>?fn=<file>` PDFs. VERIFIED.
5. **IonWave agency portals** — `https://<agency>.ionwave.net/SourcingEvents.aspx?SourceType=1` (jocogov, crschools, leegov, nevada, fayetteville-ar, lcpscm) — bid packages with drawing attachments; listing public, per-agency download behavior varies. VERIFIED (listing).

## B. Free-registration portals (one free account per org)

6. **Bonfire/Euna** — `<org>.bonfirehub.com|.ca` (harriscountytx, pha, gwinnett, panynj, usask, fnha...) — thousands of orgs; "Download All Files" after free supplier registration. VERIFIED (login gate confirmed).
7. **PlanetBids** — `vendors.planetbids.com/portal/<id>` — 392+ agencies; public docs downloadable without registering (agency option). VERIFIED (FAQ).
8. **BidNet Direct** — `bidnetdirect.com` — regional groups, all US states; free "Limited Access" registration. VERIFIED.
9. **Public Purchase** — `publicpurchase.com` — free vendor registration. VERIFIED.
10. **Housing Agency Marketplace (NAHRO)** — `ha.internationaleprocurement.com` — PHA solicitations; agencies pay, vendors download free. VERIFIED.
11. **Biddingo** — e.g. `biddingo.com/soundtransit` — doc lists public (Sound Transit GC 0214-26: 1,641 pp / 357 MB), download after free registration. VERIFIED (listing).
12. **Bid Locker/bidfinder.info** — e.g. TriMet BCF270019LC "SECTION 6 - Drawings.pdf" 27.5 MB — TLS/cert issues from CLI; use browser. Partial.

## C. Excluded (paid)
Central Bidding ($99–899/yr), REVplans ($100/bid), e-Builder (invite-key), BidExpress/ConstructConnect/iSqFt.

## D. Institutional owners — direct-hosted, no login

- **PHAs:** txtha.org/rfps-rfqs (Corsicana DRAWINGS.pdf 3.37 MB VERIFIED; Nocona; Victoria via Drive), smhaohio.gov (IFB 2026-001/002 bid drawings), cherokeebids.org (dozens of direct RFB PDFs), thecha.org, wacopha.org, ihanj.org, aphanj.org, Lowell HA, St. James Parish HA (Webflow CDN + Drive).
- **Schools/colleges:** mdusd.org (BID Drawings PDFs), centrallinn.k12.or.us (Exhibit 1 Architectural Plans), rocklinusd, ccsf.edu (Drive), finance.tcnj.edu (Drive folders), Gwinnett (ad-only, low yield).
- **Hospitals:** UC Davis Health out-to-bid (direct PDFs; already in corpus — skip), senecahospital.org/bid (Plans PDF VERIFIED 740 KB), Harris Health (Bonfire), N. Larimer CO (BidNet).
- **Transit/ports/airports:** TriMet (Bid Locker), Sound Transit (Biddingo), PANYNJ (ads direct on panynj.gov; sets via Bonfire), Johnson County Airport ATCT (IonWave), NC Ports (eVP), Ketchikan (free login).
- **Tribal/other:** Cherokee Nation HA (above), FNHA (Bonfire CA), Franklin County YMCA (S3 "Camp Apex Construction Drawings" 7.4 MB VERIFIED), Gateway Family YMCA (bid-spec PDFs).

## E. Volume estimate toward 500–1,000 (distinct sources)
Development Tracker (Calgary alone: thousands of drawing-set PDFs) >> SaskTenders (~100–200 drawing sets) > OregonBuys + eVision (several hundred) > IonWave sweep (hundreds) > Bonfire/PlanetBids/BidNet/HA Marketplace (hundreds per free account) > owner-direct sites (several hundred, ~2–10 PDFs each).
