#!/usr/bin/env python3
"""Harvest full construction plan-set PDFs from verified US public bid portals.

Volume-first: adds distinct construction-drawing documents to 1_blueprints for
training / SSL / negative use. Sources are the portals verified live on 2026-12-14
(see docs/research/source-reports/). Run with BLUEPRINTS_ROOT pointing at the data root:

    BLUEPRINTS_ROOT=/home/max/.t3/projects/construction-calculator/blueprints_and_libraries \
        python scripts/download_bid_portal_harvest.py --workers 3
"""
from __future__ import annotations

import argparse
import json
import re
import sys
import threading
import time
import urllib.parse
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

from bs4 import BeautifulSoup

sys.path.insert(0, str(Path(__file__).resolve().parent))
from blueprint_dl_utils import (
    BLUEPRINTS_DIR,
    CTX,
    DEFAULT_HEADERS,
    SourceManifest,
    download_and_validate_pdf,
    load_known_hashes_and_holdout,
    safe_filename,
)

# Drawing-like PDFs only; specs/addenda/bid-tabs are text documents, not drawings.
PLAN_RE = re.compile(r'(plan|drawing|blueprint|construction.?documents|bid.?set)', re.I)
SPEC_RE = re.compile(r'(specification|project.?manual|addend|bid.?tab|notice|results|form|checklist|agenda|minutes|manual(?!.?draw))', re.I)


def fetch_html(url: str, timeout: int = 40) -> str:
    return fetch_bytes(url, timeout=timeout).decode('utf-8', 'ignore')


def fetch_bytes(url: str, timeout: int = 120) -> bytes:
    safe_url = re.sub(r'[\x00-\x1f\x7f]', '', url)
    req = urllib.request.Request(safe_url, headers=DEFAULT_HEADERS)
    with urllib.request.urlopen(req, timeout=timeout, context=CTX) as r:
        return r.read()


def links_from(url: str, html: str) -> list[tuple[str, str]]:
    """(absolute_href, link_text) pairs for every anchor in the page."""
    soup = BeautifulSoup(html, 'html.parser')
    out = []
    for a in soup.find_all('a', href=True):
        href = urllib.parse.urljoin(url, a['href'].strip())
        text = a.get_text(' ', strip=True)
        out.append((href, text))
    return out


def want_plan(href: str, text: str, require_word: bool = True) -> bool:
    if not href.lower().split('?')[0].endswith('.pdf'):
        return False
    blob = f'{urllib.parse.unquote(href.rsplit("/", 1)[-1])} {text}'
    if SPEC_RE.search(blob) and not PLAN_RE.search(blob.split(' ', 1)[0]):
        return False
    if require_word and not PLAN_RE.search(blob):
        return False
    return True


# ---------------------------------------------------------------- sources

def harvest_missouri() -> list[tuple[str, str, str]]:
    """Missouri OA FMDC bid listing: rows post separate Plans / Specs / addenda PDFs."""
    url = ('https://oa.mo.gov/facilities/bid-opportunities/'
           'bid-listingelectronic-plans-projects-currently-bidding')
    found = []
    try:
        for href, text in links_from(url, fetch_html(url)):
            if want_plan(href, text):
                orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                found.append(('mo_fmdc', orig, href))
    except Exception as e:  # noqa: BLE001
        print(f'[mo_fmdc] failed: {type(e).__name__}: {str(e)[:100]}', flush=True)
    return found


def harvest_ohio_ofcc() -> list[tuple[str, str, str]]:
    """Ohio OFCC construction-bidding page: Bid Set Drawing PDFs (dam.assets.ohio.gov)."""
    url = 'https://ofcc.ohio.gov/project-opportunities/construction-bidding'
    found = []
    try:
        html = fetch_html(url)
        for href, text in links_from(url, html):
            blob = f'{href} {text}'
            if not blob.lower().endswith(('.pdf',)) and '.pdf' not in blob.lower():
                continue
            if re.search(r'bid.?set|drawing', blob, re.I) or want_plan(href, text, require_word=False):
                if not SPEC_RE.search(blob) or PLAN_RE.search(blob):
                    orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                    found.append(('ohio_ofcc', orig, href))
    except Exception as e:  # noqa: BLE001
        print(f'[ohio_ofcc] failed: {type(e).__name__}: {str(e)[:100]}', flush=True)
    return found


def harvest_msu(pages: int = 25) -> list[tuple[str, str, str]]:
    """Michigan State University IPF plan room: per-project [Drawings] PDFs (paginated)."""
    found = []
    for page in range(pages):
        url = f'https://ipf.msu.edu/plan-room?page={page}'
        try:
            html = fetch_html(url)
        except Exception as e:  # noqa: BLE001
            print(f'[msu_ipf] page {page} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
            break
        page_found = 0
        for href, text in links_from(url, html):
            if href.lower().endswith('.pdf') and re.search(r'drawing', text, re.I):
                orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                found.append(('msu_ipf', orig, href))
                page_found += 1
        if page_found == 0 and page > 3:
            break
        time.sleep(0.5)
    return found


def harvest_tampa(pages: int = 39) -> list[tuple[str, str, str]]:
    """City of Tampa construction bidding: direct Plans PDFs per bid (paginated)."""
    found = []
    for page in range(pages):
        url = ('https://www.tampa.gov/contract-administration/programs/'
               f'construction-project-bidding?page={page}')
        try:
            html = fetch_html(url)
        except Exception as e:  # noqa: BLE001
            print(f'[tampa] page {page} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
            break
        for href, text in links_from(url, html):
            if want_plan(href, text):
                orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                found.append(('tampa', orig, href))
        time.sleep(0.5)
    return found


def harvest_wisdot(years: tuple[int, ...] = (2022, 2023, 2024, 2025, 2026)) -> list[tuple[str, str, str]]:
    """Wisconsin DOT bid lettings: predictable per-contract plan PDFs."""
    found = []
    for year in years:
        index_url = (f'https://wisconsindot.gov/Pages/doing-bus/contractors/hcci/'
                     f'bid-let-{year}.aspx')
        try:
            letting_pages = [h for h, t in links_from(index_url, fetch_html(index_url))
                             if '/bid-let/' in h and re.search(r'/\d{8}\.aspx$', h)]
        except Exception as e:  # noqa: BLE001
            print(f'[wisdot] {year} index failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
            continue
        for letting in letting_pages:
            try:
                for href, text in links_from(letting, fetch_html(letting)):
                    if ('/plans-proposals/' in href and href.lower().endswith('.pdf')
                            and 'plan' in href.rsplit('/', 1)[-1].lower()):
                        orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                        found.append(('wisdot', orig, href))
            except Exception as e:  # noqa: BLE001
                print(f'[wisdot] {letting} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
            time.sleep(0.4)
        print(f'[wisdot] {year}: {len(found)} plans so far', flush=True)
    return found


def harvest_ddc_foil(index_pages: int = 12, max_files: int = 40) -> list[tuple[str, str, str]]:
    """NYC DDC FOIL executed contract books (drawings volumes included). Capped: files are 20-95 MB."""
    found = []
    contract_pages: list[str] = []
    for page in range(1, index_pages + 1):
        try:
            contract_pages += [h for h, t in links_from(f'https://ddc.foil.nyc/?page={page}',
                                                        fetch_html(f'https://ddc.foil.nyc/?page={page}'))
                               if re.match(r'https://ddc\.foil\.nyc/documents/[0-9a-f]+/?$', h)]
        except Exception as e:  # noqa: BLE001
            print(f'[ddc_foil] index {page} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
            break
        time.sleep(0.4)
    for cp in dict.fromkeys(contract_pages):
        if len(found) >= max_files:
            break
        try:
            for href, text in links_from(cp, fetch_html(cp)):
                if '/files/documents/' in href and href.lower().endswith('.pdf'):
                    orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                    found.append(('nyc_ddc_foil', orig, href))
                    break
        except Exception as e:  # noqa: BLE001
            print(f'[ddc_foil] {cp} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
        time.sleep(0.4)
    return found


def harvest_iowa_dot(months: int = 24) -> list[tuple[str, str, str]]:
    """Iowa DOT letting pages -> per-contract eFiles ZIPs (plan scrolls inside)."""
    import calendar
    found = []
    now = time.gmtime()
    y, m = now.tm_year, now.tm_mon
    for _ in range(months):
        slug = f'{calendar.month_name[m].lower()}{y}'
        url = f'https://ia.iowadot.gov/contracts/biddocuments/{slug}'
        try:
            for href, text in links_from(url, fetch_html(url)):
                if re.search(r'secure\.iowadot\.gov/contracts/.*\.zip$', href, re.I):
                    orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                    found.append(('iowa_dot', orig, href))
        except Exception as e:  # noqa: BLE001
            print(f'[iowa_dot] {slug} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
        m -= 1
        if m == 0:
            y, m = y - 1, 12
        time.sleep(0.4)
    return found


def harvest_ncdot(index_pages: int = 1) -> list[tuple[str, str, str]]:
    """NCDOT letting index -> letting detail pages -> PLANS PDFs."""
    found = []
    index_url = 'https://connect.ncdot.gov/letting/Pages/default.aspx'
    try:
        letting_pages = [h for h, t in links_from(index_url, fetch_html(index_url))
                         if 'Letting-Details' in h]
    except Exception as e:  # noqa: BLE001
        print(f'[ncdot] index failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
        return found
    for letting in dict.fromkeys(letting_pages):
        try:
            for href, text in links_from(letting, fetch_html(letting)):
                if href.lower().endswith('.pdf') and re.search(r'plans?', href.rsplit('/', 1)[-1], re.I):
                    orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                    found.append(('ncdot', orig, href))
        except Exception as e:  # noqa: BLE001
            print(f'[ncdot] {letting} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
        time.sleep(0.4)
    return found


SURREY_LISTING_URLS = [
    'https://www.surrey.ca/business-economy/procurement-solicitations',
    'https://www.surrey.ca/city-hall/procurement-solicitations',
]


def harvest_surrey() -> list[tuple[str, str, str]]:
    """City of Surrey BC: direct tender_docs PDFs."""
    found = []
    for url in SURREY_LISTING_URLS:
        try:
            for href, text in links_from(url, fetch_html(url)):
                if 'tender_docs' in href and href.lower().endswith('.pdf'):
                    orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                    found.append(('surrey_bc', orig, href))
        except Exception as e:  # noqa: BLE001
            print(f'[surrey_bc] {url} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
    return found


def harvest_austin(max_details: int = 250) -> list[tuple[str, str, str]]:
    """Austin Finance Online: detail pages -> assets.austintexas.gov plan PDFs."""
    found = []
    list_url = ('https://financeonline.austintexas.gov/afo/account_services/solicitation/'
                'solicitations.cfm')
    try:
        details = [h for h, t in links_from(list_url, fetch_html(list_url, timeout=90))
                   if 'solicitation_details.cfm?sid=' in h]
    except Exception as e:  # noqa: BLE001
        print(f'[austin] list failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
        return found
    for detail in list(dict.fromkeys(details))[:max_details]:
        try:
            for href, text in links_from(detail, fetch_html(detail, timeout=90)):
                if 'assets.austintexas.gov' in href and href.lower().split('?')[0].endswith('.pdf'):
                    orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                    found.append(('austin_afo', orig, href))
        except Exception as e:  # noqa: BLE001
            print(f'[austin] {detail} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
        time.sleep(0.3)
    return found


ANN_ARBOR_PAGES = [
    'https://www.a2gov.org/finance-and-administrative-services/purchasing/request-for-proposals',
    'https://www.a2gov.org/finance-and-administrative-services/purchasing/invitation-to-bid',
]


def harvest_ann_arbor() -> list[tuple[str, str, str]]:
    """Ann Arbor purchasing pages: direct /media/<id>/<name>.pdf packets."""
    found = []
    for page in ANN_ARBOR_PAGES:
        try:
            for href, text in links_from(page, fetch_html(page, timeout=90)):
                if '/media/' in href and href.lower().split('?')[0].endswith('.pdf'):
                    orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                    found.append(('ann_arbor', orig, href))
        except Exception as e:  # noqa: BLE001
            print(f'[ann_arbor] {page} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
    return found


def harvest_charlotte_aviation() -> list[tuple[str, str, str]]:
    """Charlotte Aviation contract opportunities: ITBs with bundled plans."""
    found = []
    page = ('https://www.charlottenc.gov/Growth-and-Development/Doing-Business/'
            'Contract-Opportunities')
    try:
        for href, text in links_from(page, fetch_html(page, timeout=90)):
            if '/files/' in href and href.lower().split('?')[0].endswith('.pdf'):
                orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                found.append(('clt_aviation', orig, href))
    except Exception as e:  # noqa: BLE001
        print(f'[clt_aviation] failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
    return found


def harvest_vendornet(max_files: int = 300) -> list[tuple[str, str, str]]:
    """Wisconsin VendorNet: Bids.aspx listing -> api/files/download URLs."""
    found = []
    page = 'https://vendornet.wi.gov/Bids.aspx'
    try:
        for href, text in links_from(page, fetch_html(page, timeout=90)):
            if '/api/files/download/' in href:
                orig = (urllib.parse.parse_qs(urllib.parse.urlparse(href).query).get('fileName')
                        or [href.rsplit('/', 1)[-1]])[0]
                found.append(('vendornet_wi', urllib.parse.unquote(orig), href))
                if len(found) >= max_files:
                    break
    except Exception as e:  # noqa: BLE001
        print(f'[vendornet] failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
    return found


def harvest_kdot() -> list[tuple[str, str, str]]:
    """KDOT proposal plan sets (open, enumerable; electrical sheets inside)."""
    found = []
    for page in ('https://kdotapp.ksdot.gov/burconsmain/',
                 'https://kdotapp.ksdot.gov/burconsmain/contracts/'):
        try:
            for href, text in links_from(page, fetch_html(page, timeout=90)):
                if '/Proposals/Plans/' in href and href.lower().split('?')[0].endswith('.pdf'):
                    orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                    found.append(('kdot', orig, href))
        except Exception as e:  # noqa: BLE001
            print(f'[kdot] {page} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
    return found


def _listing_pdfs(list_url: str, slug: str, link_filter, max_links: int = 400) -> list[tuple[str, str, str]]:
    """Shared one-level crawler: fetch a listing page, keep matching absolute .pdf links."""
    found = []
    try:
        for href, text in links_from(list_url, fetch_html(list_url, timeout=90)):
            if link_filter(href):
                orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                found.append((slug, orig, href.split('#')[0]))
                if len(found) >= max_links:
                    break
    except Exception as e:  # noqa: BLE001
        print(f'[{slug}] failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
    return found


def harvest_osu(max_projects: int = 120) -> list[tuple[str, str, str]]:
    """Oregon State / Oregon University System bid portal: viewFile attachments."""
    found = []
    list_url = 'https://bid.oregonstate.edu/opportunity'
    try:
        projects = [h for h, t in links_from(list_url, fetch_html(list_url, timeout=90))
                    if '/opportunity/view/' in h]
    except Exception as e:  # noqa: BLE001
        print(f'[osu_bids] list failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
        return found
    for project in list(dict.fromkeys(projects))[:max_projects]:
        try:
            for href, text in links_from(project, fetch_html(project, timeout=90)):
                if '/opportunity/viewFile/' in href:
                    orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                    found.append(('osu_bids', orig, href))
        except Exception as e:  # noqa: BLE001
            print(f'[osu_bids] {project} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
        time.sleep(0.3)
    return found


def harvest_uf() -> list[tuple[str, str, str]]:
    return _listing_pdfs('https://procurement.ufl.edu/vendors/schedule-of-bids/',
                         'uf_procurement', lambda h: '/wp-content/uploads/' in h)


def harvest_mcps() -> list[tuple[str, str, str]]:
    return _listing_pdfs('http://procurement.montgomeryschoolsmd.org/Home/Bid_Record',
                         'mcps', lambda h: 'montgomeryschoolsmd.org' in h
                         and h.lower().split('?')[0].endswith('.pdf'))


def harvest_uky() -> list[tuple[str, str, str]]:
    return _listing_pdfs('https://purchasing.uky.edu/bid-and-proposal-opportunities',
                         'uky', lambda h: '/sites/default/files/' in h)


def harvest_ucf() -> list[tuple[str, str, str]]:
    return _listing_pdfs('https://fp.ucf.edu/vendors/current-advertisements/',
                         'ucf_pdc', lambda h: '/wp-content/uploads/vendors/' in h)


def harvest_sdusd_archive() -> list[tuple[str, str, str]]:
    return _listing_pdfs('https://www.sandiegousdplans.com/projects/189/specs/a-sdusd-past-project-archive',
                         'sdusd_archive', lambda h: '/download/source/' in h)


def _crawl_two_levels(list_url: str, slug: str, project_filter, file_filter,
                      max_projects: int = 60) -> list[tuple[str, str, str]]:
    """Fetch a listing, then each matching project page, keeping matching file links."""
    found = []
    try:
        projects = [h for h, t in links_from(list_url, fetch_html(list_url, timeout=90))
                    if project_filter(h)]
    except Exception as e:  # noqa: BLE001
        print(f'[{slug}] list failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
        return found
    for project in list(dict.fromkeys(projects))[:max_projects]:
        try:
            for href, text in links_from(project, fetch_html(project, timeout=90)):
                if file_filter(href):
                    orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                    found.append((slug, orig, href.split('#')[0]))
        except Exception as e:  # noqa: BLE001
            print(f'[{slug}] {project} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
        time.sleep(0.3)
    return found


def _one_page_files(list_url: str, slug: str, file_filter,
                    max_links: int = 200) -> list[tuple[str, str, str]]:
    found = []
    try:
        for href, text in links_from(list_url, fetch_html(list_url, timeout=90)):
            if file_filter(href):
                orig = urllib.parse.unquote(href.rsplit('/', 1)[-1].split('?')[0])
                found.append((slug, orig, href.split('#')[0]))
                if len(found) >= max_links:
                    break
    except Exception as e:  # noqa: BLE001
        print(f'[{slug}] failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
    return found


IS_PDF = lambda h: h.lower().split('?')[0].endswith(('.pdf', '.zip'))  # noqa: E731


def harvest_contractors() -> list[tuple[str, str, str]]:
    """Table-driven contractor/design-build plan-room crawl (verified 2026-12-14)."""
    def like(needle: str):
        return lambda h: needle in h

    two_level = [
        ('gg_contracting', 'https://ggcontracting.ca/tenders/', like('/tenders/'), IS_PDF, 60),
        ('lcs_construct', 'https://lcsconstruct.com/projects/current-jobs-bidding/',
         like('/projects/bid_package/'), IS_PDF, 40),
        ('gmc_network', 'https://www.gmcnetwork.com/bids/', like('/bids/'), IS_PDF, 70),
    ]
    one_page = [
        ('dominguez_db', 'https://dominguezdesign-build.com/bidding/', IS_PDF),
        ('green_simmons', 'https://www.green-simmons.com/bidding/', IS_PDF),
        ('workman_comm', 'https://workmancommercial.com/subcontractors/', IS_PDF),
        ('mjohnson_con', 'https://www.mjohnsonconstruction.com/bid-opportunities.html', IS_PDF),
        ('triumph_db', 'https://triumphdesign-build.com/Bid-Room',
         lambda h: '/file/' in h and h.lower().split('?')[0].endswith(('.pdf', '.zip'))),
        ('devier_db', 'https://devierway.com/bid/',
         lambda h: h.lower().split('?')[0].endswith(('.pdf', '.zip'))),
        ('model_planroom', 'https://planroom.modelgroup.net/File/List/121/A._Open_for_Bidding?Format=CleanHTML',
         lambda h: '/File/Download/' in h),
    ]
    found = []
    for slug, list_url, proj_f, file_f, max_p in two_level:
        found += _crawl_two_levels(list_url, slug, proj_f, file_f, max_p)
    for slug, list_url, file_f in one_page:
        found += _one_page_files(list_url, slug, file_f)
    found += _anacond_tenders()
    return found


def _anacond_tenders() -> list[tuple[str, str, str]]:
    """Anacond: Supabase REST (anon key ships in the page JS) -> public storage files."""
    found = []
    try:
        page = fetch_bytes('https://anacond.ca/tenders', timeout=60).decode('utf-8', 'ignore')
        keys = set(re.findall(r'eyJ[A-Za-z0-9_-]{20,}\.eyJ[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]{20,}', page))
        if not keys:
            print('[anacond] no anon key found in page JS', flush=True)
            return found
        api = ('https://zovslgkqhzfciyijqxng.supabase.co/rest/v1/tenders?select=*'
               f'&apikey={keys.pop()}&limit=100')
        rows = json.loads(fetch_bytes(api, timeout=60))
        for row in rows:
            blob = json.dumps(row)
            for match in re.finditer(r'https://zovslgkqhzfciyijqxng\.supabase\.co/storage/v1/'
                                     r'object/public/tender-files/\S+?\.(?:pdf|zip)', blob):
                url = match.group(0).replace('\\/', '/')
                orig = urllib.parse.unquote(url.rsplit('/', 1)[-1].split('?')[0])
                found.append(('anacond', orig, url))
    except Exception as e:  # noqa: BLE001
        print(f'[anacond] failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
    return found


# Direct single verified sets (docs/research/source-reports/inkling-federal-facility-plans.md)
DIRECT_PDFS = [
    ('nps_dsc', 'nps_clara_barton_electrical_set.pdf',
     'https://planning.nps.gov/showFile.cfm?projectID=101787&sfid=784232'),
    ('ornl', 'ornl_rtbt_stub_cfc_drawings.pdf',
     'https://smallbusiness.ornl.gov/sites/default/files/inline-files/RTBT_STUB_CFC_DRAWINGS_for_EOI_0.pdf'),
    ('usace_fortworth', 'usace_w9126g21b0007_dla_complex_drawings.pdf',
     'https://imlive.s3.amazonaws.com/Federal%20Government/ID91984796696991050061273477412260519194/g21B0007_DLA%20COMPLEX%20RENOVATION%20Drawings.pdf'),
    ('houston_adu', 'houston_adu_double_house_plan_set.pdf',
     'https://houstontx.gov/sites/default/files/migrated/planning/docs_pdfs/adu-double-house.pdf'),
    ('mndot', 'mndot_2025_signals_lighting_standard_drawings.pdf',
     'https://www.dot.state.mn.us/trafficeng/signals/docs/2025-signals-lighting-standard-drawings.pdf'),
    ('mndot', 'mndot_roadway_lighting_sample_plan.pdf',
     'https://www.dot.state.mn.us/trafficeng/publ/signallighting/To%20delete/Roadway%20Lighting%20Sample%20Plan.pdf'),
    ('uoregon', 'uo_emu_pkg4_volume2_mechanical.pdf',
     'https://pages.uoregon.edu/moxoby/EMU/Documents/EMU50CDs-PKG4-VOLUME2-Mechanical.pdf'),
    ('lakehead', 'lakehead_tender_2013.pdf',
     'https://www.lakeheadu.ca/sites/default/files/uploads/393/2013-09-13%20-%20LU%20TC%20-%20Tender.pdf'),
]


def harvest_zip(slug: str, orig: str, url: str, max_extract: int = 8) -> dict:
    """Iowa-style eFiles ZIPs: extract the embedded plan-scroll PDFs into 1_blueprints."""
    import tempfile
    import zipfile
    from blueprint_dl_utils import inspect_pdf_quality

    stem = re.sub(r'\.zip$', '', orig, flags=re.I)[:60]
    try:
        data = fetch_html(url, timeout=300)
    except Exception as e:  # noqa: BLE001
        return {'url': url, 'file': orig, 'status': 'failed', 'reason': f'{type(e).__name__}: {str(e)[:80]}'}
    results = []
    with tempfile.TemporaryDirectory() as td:
        zpath = Path(td) / 'e.zip'
        zpath.write_bytes(data)
        try:
            with zipfile.ZipFile(zpath) as zf:
                entries = [i for i in zf.infolist()
                           if i.filename.lower().endswith('.pdf') and i.file_size >= 400_000]
                entries.sort(key=lambda i: -i.file_size)
                for info in entries[:max_extract]:
                    entry_name = Path(info.filename).name
                    out = DEST_DIR / safe_filename(slug, f'{stem}_{entry_name}', max_len=95)
                    if out.exists():
                        results.append({'file': out.name, 'status': 'existing'})
                        continue
                    zf.extract(info, td)
                    tmp = Path(td) / info.filename
                    ok, q = inspect_pdf_quality(tmp, min_pages=3, min_large_ratio=0.25)
                    if not ok:
                        results.append({'file': entry_name, 'status': q.get('reason', 'rejected')})
                        continue
                    tmp.replace(out)
                    results.append({'file': out.name, 'status': 'ok',
                                    'bytes': out.stat().st_size, 'pages': q.get('pages')})
        except zipfile.BadZipFile:
            return {'url': url, 'file': orig, 'status': 'failed', 'reason': 'bad_zip'}
    oks = [r for r in results if r.get('status') == 'ok']
    print(f"  [ZIP {slug}] {orig}: {len(oks)} plan scrolls extracted", flush=True)
    return {'url': url, 'file': orig, 'status': 'ok' if oks else 'rejected_not_blueprint',
            'bytes': sum(r.get('bytes', 0) for r in oks),
            'pages': sum(r.get('pages', 0) for r in oks),
            'extracted': results}


DISCOVERY_CACHE = BLUEPRINTS_DIR.parent / '_download_logs' / 'discovered_cache.json'


def load_discovery_cache() -> dict[str, tuple[str, str, str]]:
    """Cached (slug, orig, url) triples from a previous discovery pass (board reboots re-run discovery otherwise)."""
    try:
        data = json.loads(DISCOVERY_CACHE.read_text())
    except Exception:
        return {}
    return {u: (s, o, u) for u, s, o in data.get('items', []) if isinstance(s, str) and isinstance(o, str)}


def save_discovery_cache(items: dict[str, tuple[str, str, str]]) -> None:
    try:
        DISCOVERY_CACHE.parent.mkdir(parents=True, exist_ok=True)
        DISCOVERY_CACHE.write_text(json.dumps(
            {'items': [[slug, orig, url] for url, (slug, orig, _) in items.items()]}, indent=1))
    except Exception as e:  # noqa: BLE001
        print(f'[discovery cache] write failed: {type(e).__name__}', flush=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--workers', type=int, default=3)
    parser.add_argument('--skip', nargs='*', default=[],
                        choices=['mo_fmdc', 'ohio_ofcc', 'msu_ipf', 'tampa', 'wisdot', 'ddc_foil',
                                 'iowa_dot', 'ncdot', 'surrey_bc', 'austin_afo', 'ann_arbor',
                                 'clt_aviation', 'vendornet_wi', 'kdot', 'osu_bids', 'uf_procurement',
                                 'mcps', 'uky', 'ucf_pdc', 'sdusd_archive', 'contractors', 'direct'],
                        help='skip these sources')
    parser.add_argument('--only', nargs='*', default=[], metavar='SOURCE',
                        help='run only these sources (same names as --skip)')
    parser.add_argument('--no-discovery-cache', action='store_true',
                        help='re-crawl listings instead of using _download_logs/discovered_cache.json')
    parser.add_argument('--from-cache-only', action='store_true',
                        help='use the discovery cache and skip all crawling (for post-reboot resumes)')
    args = parser.parse_args()

    DEST_DIR = BLUEPRINTS_DIR
    DEST_DIR.mkdir(parents=True, exist_ok=True)
    known_shas, _holdout_shas, holdout_tokens = load_known_hashes_and_holdout()
    manifest = SourceManifest('bid_portal_harvest',
                              {'description': 'US public bid-portal construction plan sets (verified 2026-12-14)'})

    items_by_url: dict[str, tuple[str, str, str]] = {}
    if 'direct' not in args.skip:
        for slug, name, url in DIRECT_PDFS:
            items_by_url.setdefault(url, (slug, name, url))
    all_sources = (harvest_missouri, harvest_ohio_ofcc, harvest_msu, harvest_tampa,
                   harvest_wisdot, harvest_ddc_foil, harvest_iowa_dot, harvest_ncdot,
                   harvest_surrey, harvest_austin, harvest_ann_arbor,
                   harvest_charlotte_aviation, harvest_vendornet, harvest_kdot,
                   harvest_osu, harvest_uf, harvest_mcps, harvest_uky, harvest_ucf,
                   harvest_sdusd_archive, harvest_contractors)
    SOURCE_ALIASES = {'surrey': 'surrey_bc', 'osu': 'osu_bids', 'uf': 'uf_procurement',
                      'uky': 'uky', 'ucf': 'ucf_pdc', 'mcps': 'mcps'}

    def source_key(h):
        return SOURCE_ALIASES.get(h.__name__.replace('harvest_', ''),
                                  h.__name__.replace('harvest_', ''))

    if args.only:
        wanted = set(args.only)
        all_sources = tuple(h for h in all_sources if source_key(h) in wanted)
        if 'direct' in wanted:
            pass  # DIRECT_PDFS handled below
        else:
            args.skip = list(args.skip) + ['direct']
    for harvest in (() if args.from_cache_only else all_sources):
        if harvest.__name__.replace('harvest_', '') in args.skip:
            continue
        try:
            source_items = harvest()
        except Exception as e:  # noqa: BLE001  — one bad source must not kill the run
            print(f'[{harvest.__name__}] source failed: {type(e).__name__}: {str(e)[:100]}', flush=True)
            continue
        for slug, orig, url in source_items:
            items_by_url.setdefault(url, (slug, orig, url))

    todo = [v for v in items_by_url.values() if not manifest.has_url(v[2])]
    print(f'Harvest: {len(items_by_url)} discovered, {len(todo)} pending.', flush=True)
    if items_by_url and not args.no_discovery_cache:
        save_discovery_cache(items_by_url)

    sha_lock = threading.Lock()
    downloaded = 0

    def worker(item: tuple[str, str, str]) -> dict:
        slug, orig, url = item
        fn = safe_filename(slug, orig, max_len=95)
        if url.lower().endswith('.zip'):
            return harvest_zip(slug, orig, url)
        return download_and_validate_pdf(
            url, DEST_DIR, fn,
            known_sha256s=known_shas, holdout_tokens=holdout_tokens, sha_lock=sha_lock,
            extra_meta={'source': slug, 'orig_name': orig},
            min_bytes=150_000, min_pages=3, min_large_ratio=0.25, allow_letter_plans=False,
            max_bytes=90_000_000,  # memory ceiling: OOM-killed on 90+ MB compendiums
        )

    with ThreadPoolExecutor(max_workers=args.workers) as pool:
        futures = [pool.submit(worker, it) for it in todo]
        for i, fut in enumerate(as_completed(futures), 1):
            res = fut.result()
            manifest.record(res, flush=(i % 5 == 0))
            if res.get('status') == 'ok':
                downloaded += 1
                print(f"  [OK {downloaded}] {res['file']} ({res['bytes']/1024/1024:.1f} MB, {res.get('pages')} pp)", flush=True)
            else:
                print(f"  [{res.get('status')}] {res.get('file')}: {res.get('reason') or res.get('detail')}", flush=True)

    manifest.save()
    print(f'Harvest done: {downloaded} new PDFs saved.', flush=True)


if __name__ == '__main__':
    main()
