# US/Canada municipal & county bid portals (step-5 delegate, 2026-12-14)

~45 sequential fetches; verification = live page + at least one document opened or headers confirmed. No electrical verification (per brief) — non-target pages serve as negatives/backgrounds.

## Tier 1 — verified, no login, direct PDF plan sets

1. **Austin Finance Online (AFO)** — list `https://financeonline.austintexas.gov/afo/account_services/solicitation/solicitations.cfm`; detail `.../solicitation_details.cfm?sid=N`; files on `assets.austintexas.gov/financeonline/downloads/...` — separate "Solicitation Plans/Drawings" PDF per project (Austin Water, TPW, Parks, Facilities, Austin Energy); closed history retained. ~100 active; **300–600 plan documents**, plans 20–350 MB (one verified 338 MB). Fully anonymous. VERIFIED.
2. **Ann Arbor, MI** — `https://a2gov.org/finance-and-administrative-services/purchasing/request-for-proposals` (+ ITB tree, year archives); files `https://www.a2gov.org/media/<id>/<name>.pdf` — full RFP/ITB packets incl. airport (ITB 4796 runway lighting). ~100–200 docs. Anonymous. VERIFIED (range 206).
3. **Wisconsin VendorNet** — `https://vendornet.wi.gov/Bids.aspx`; file pattern `https://vendornet.wi.gov/api/files/download/?fileName=RFB%2015088.pdf&folderPath=Bid/15088-0-2026-TJ` — statewide (Madison RFBs embed "Exhibit B: Bid Drawings"); **500–1,000+ docs** across WI agencies. Anonymous. VERIFIED.
4. **Charlotte Aviation (CLT airport, city-owned)** — `https://www.charlottenc.gov/Growth-and-Development/Doing-Business/Contract-Opportunities` — ITBs with plans bundled (TOC "IX. PLANS … 154"); ~50–150 plan docs/yr; stale `v/1` links 404. VERIFIED.

## Tier 2 — one free account unlocks bulk

5. **Bonfire family** — fortworthtexas, cabq (Albuquerque), broward, kcmo, victoria (CA), **utah.bonfirehub.com (U3P: SLC + SLCo; u3p.utah.gov is dead)** — files named "…Plans.pdf"; free Euna supplier account; file lists public. VERIFIED.
6. **BidNet Direct / MITN** — bidnetdirect.com/cityofgrandrapids (400 closed), /colorado/denver-water-purchasing (765 closed) — free "Limited Access" registration. VERIFIED.
7. **bidsandtenders.ca** — london, saskatoon, brantford, halton; anonymous download works for unsecured docs (`/Module/Tenders/en/Document/Download/<guid>?Ignore=True`); some per-tender fees. VERIFIED.
8. **Boise JAGGAER** — `https://bids.sciquest.com/apps/Router/PublicEvent?CustomerOrg=CityofBoise` + city archive 2016–2024 — anonymous signed-URL event PDFs; moderate yield. VERIFIED.
9. **Cincinnati** — `https://www.cincinnati-oh.gov/noncms/cmgr/business-opportunities/` — **1,765 solicitations** indexed; `download.file&id=<n>` endpoint currently 502 (backend issue) — retry later. VERIFIED (listing).

## Tier 3 — fee/partial/registration (for completeness)
Denver PW & Minneapolis (QuestCDN $15/$10 per project), Albuquerque (QuestCDN+Bonfire), Baltimore (docs sold $100–150), Cleveland (plans via plan-holder signup), DC Water (Oracle portal), Denver Water (BidNet + direct RFPs), Memphis MLGW (iSupplier), Windsor ON ($25 Biddingo), St. Paul (Infor), KCMO plan room (member login), San Antonio (CivCast), Edmonton/Calgary (Ariba), Virginia Beach (Oracle + unlistable S3), Charlotte city-wide (Bonfire).

## Ranked crawl plan
1. Austin AFO (biggest no-login reservoir; use range-tolerant fetches) 2. Wisconsin VendorNet 3. Ann Arbor archives 4. Charlotte Aviation 5. one Bonfire account (FW/ABQ/Broward/Utah/Victoria) 6. Cincinnati once 502 clears 7. BidNet + bidsandtenders accounts. Tier 1–2 alone: **1,500+ candidate documents**.

## Gaps
Quebec City (SEAO-routed), Ottawa (Ariba/Bonfire mix), Richmond VA, Detroit, Nashville — not reached/verified this session.
