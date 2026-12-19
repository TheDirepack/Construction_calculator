#!/usr/bin/env python3
"""Bulk-fetch non-DOT blueprint PDFs from API/CSV-driven North American sources.

Implements the highest-ROI fetchers from docs/research/source-reports/non-dot-blueprint-pdf-sources.md:
- CanadaBuys Open Data CSV (federal tender drawing attachments, no login)
- USAC E-Rate Form 470 Socrata API (K-12/library floor-plan RFP attachments, all 50 states)
- Free municipal ADU plan pages (one-shot)
- CMHC Housing Design Catalogue + NPS eTIC (best-effort discovery, graceful failure)

Run with BLUEPRINTS_ROOT pointing at the data root; uses its own manifest so it can run
alongside download_bid_portal_harvest.py:

    BLUEPRINTS_ROOT=... python scripts/download_nondot_bulk.py --workers 2
"""
from __future__ import annotations

import argparse
import csv
import io
import json
import re
import sys
import threading
import time
import urllib.parse
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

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

DRAWING_RE = re.compile(r'(drawing|plan|blueprint|sheet|elec|mep|arch|floor|map|cabling)', re.I)
FRENCH_DUP_RE = re.compile(r'(_fr\.pdf|_dessins_fr|_fra\.pdf|-fr\.pdf)', re.I)


def fetch_bytes(url: str, timeout: int = 120) -> bytes:
    import urllib.request
    req = urllib.request.Request(url, headers=DEFAULT_HEADERS)
    with urllib.request.urlopen(req, timeout=timeout, context=CTX) as r:
        return r.read()


# ------------------------------------------------------------- CanadaBuys CSV

def canadabuys_drawing_urls(limit: int) -> list[str]:
    """Open Canada CKAN dataset -> 'all tender notices' CSV rows -> drawing attachment URLs."""
    ds = json.loads(fetch_bytes(
        'https://open.canada.ca/data/en/api/3/action/package_show?id='
        '6abd20d4-7a1c-4b38-baa2-9525d0bb2fd2', timeout=60))
    csv_urls = [r['url'] for r in ds['result']['resources']
                if r.get('format', '').lower() == 'csv' and 'tender' in r.get('name', '').lower()]
    if not csv_urls:
        csv_urls = [r['url'] for r in ds['result']['resources'] if r.get('format', '').lower() == 'csv']
    urls: dict[str, None] = {}
    for csv_url in csv_urls:
        print(f'[canadabuys] reading {csv_url.rsplit("/", 1)[-1]}', flush=True)
        try:
            reader = csv.DictReader(io.StringIO(fetch_bytes(csv_url, timeout=600).decode('utf-8', 'ignore')))
            for row in reader:
                for value in row.values():
                    if not value or 'tender_notice' not in value:
                        continue
                    for match in re.finditer(r'https://canadabuys\.canada\.ca/sites/default/files/'
                                             r'webform/tender_notice/\S+?\.pdf', value):
                        u = match.group(0)
                        if FRENCH_DUP_RE.search(u):
                            continue
                        if DRAWING_RE.search(urllib.parse.unquote(u.rsplit('/', 1)[-1])):
                            urls.setdefault(u.replace(' ', '%20'), None)
                            if len(urls) >= limit:
                                return list(urls)
        except Exception as e:  # noqa: BLE001
            print(f'[canadabuys] {csv_url} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
    return list(urls)


# ------------------------------------------------------------- USAC E-Rate API

def usac_erate_drawing_urls(limit: int, max_rows: int = 40000) -> list[str]:
    """Socrata API: Form 470 records with RFP attachments; keep plan/map/floor PDFs."""
    urls: dict[str, None] = {}
    offset = 0
    while offset < max_rows and len(urls) < limit:
        api = (f'https://opendata.usac.org/resource/jt8s-3q52.json?$limit=1000&$offset={offset}')
        try:
            rows = json.loads(fetch_bytes(api, timeout=60))
        except Exception as e:  # noqa: BLE001
            print(f'[usac] page at {offset} failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
            break
        if not rows:
            break
        for row in rows:
            blob = ' '.join(str(v) for v in row.values())
            for match in re.finditer(r'https://\S+?\.pdf', blob, re.I):
                u = match.group(0)
                if FRENCH_DUP_RE.search(u):
                    continue
                if DRAWING_RE.search(urllib.parse.unquote(u.rsplit('/', 1)[-1])):
                    urls.setdefault(u, None)
                    if len(urls) >= limit:
                        return list(urls)
        offset += 1000
        time.sleep(0.3)
    return list(urls)


# ------------------------------------------------------------- one-shot pages

ONESHOT_PAGES = [
    ('adu_encinitas', 'https://aducities.com/pre-approved-adu-plans/'),
    ('adu_directory', 'https://www.aduzoning.org/pre-approved-adu-plans/'),
    ('adu_escondido', 'https://escondido.gov/1207/Pre-Approved-ADU-Program-PAADU'),
    ('adu_fresno', 'https://www.fresno.gov/adu'),
    ('adu_eugene', 'https://www.eugene-or.gov/4979/Select-an-ADU-Design'),
    ('cmhc_catalogue', 'https://www.housingcatalogue.cmhc-schl.gc.ca/'),
    ('nps_etic', 'https://www.nps.gov/orgs/1804/dsctic.htm'),
]


def oneshot_urls() -> list[tuple[str, str]]:
    from bs4 import BeautifulSoup
    found = []
    for slug, page in ONESHOT_PAGES:
        try:
            html = fetch_bytes(page, timeout=60).decode('utf-8', 'ignore')
        except Exception as e:  # noqa: BLE001
            print(f'[{slug}] failed: {type(e).__name__}: {str(e)[:80]}', flush=True)
            continue
        soup = BeautifulSoup(html, 'html.parser')
        n = 0
        for a in soup.find_all('a', href=True):
            href = urllib.parse.urljoin(page, a['href'].strip())
            if not href.lower().split('?')[0].endswith('.pdf'):
                continue
            blob = f"{urllib.parse.unquote(href.rsplit('/', 1)[-1])} {a.get_text(' ', strip=True)}"
            if not DRAWING_RE.search(blob):
                continue
            found.append((slug, href))
            n += 1
        print(f'[{slug}] {n} candidate PDFs', flush=True)
    return found


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--workers', type=int, default=2)
    parser.add_argument('--canadabuys-limit', type=int, default=400)
    parser.add_argument('--usac-limit', type=int, default=400)
    args = parser.parse_args()

    DEST_DIR = BLUEPRINTS_DIR
    DEST_DIR.mkdir(parents=True, exist_ok=True)
    known_shas, _holdout_shas, holdout_tokens = load_known_hashes_and_holdout()
    manifest = SourceManifest('nondot_bulk_harvest',
                              {'description': 'API/CSV-driven non-DOT blueprint sources (CanadaBuys CSV, USAC E-Rate, ADU/CMHC/eTIC one-shots)'})

    items: dict[str, tuple[str, str]] = {}
    for url in canadabuys_drawing_urls(args.canadabuys_limit):
        items.setdefault(url, ('canadabuys', url))
    for url in usac_erate_drawing_urls(args.usac_limit):
        items.setdefault(url, ('usac_erate', url))
    for slug, url in oneshot_urls():
        items.setdefault(url, (slug, url))

    todo = [(slug, urllib.parse.unquote(url.rsplit('/', 1)[-1].split('?')[0]), url)
            for url, (slug, _) in items.items() if not manifest.has_url(url)]
    print(f'Non-DOT bulk: {len(items)} discovered, {len(todo)} pending.', flush=True)

    sha_lock = threading.Lock()
    downloaded = 0

    def worker(item: tuple[str, str, str]) -> dict:
        slug, orig, url = item
        fn = safe_filename(slug, orig, max_len=95)
        return download_and_validate_pdf(
            url, DEST_DIR, fn,
            known_sha256s=known_shas, holdout_tokens=holdout_tokens, sha_lock=sha_lock,
            extra_meta={'source': slug, 'orig_name': orig},
            min_bytes=100_000, min_pages=2, min_large_ratio=0.1, allow_letter_plans=True,
        )

    with ThreadPoolExecutor(max_workers=args.workers) as pool:
        futures = [pool.submit(worker, it) for it in todo]
        for i, fut in enumerate(as_completed(futures), 1):
            res = fut.result()
            manifest.record(res, flush=(i % 10 == 0))
            if res.get('status') == 'ok':
                downloaded += 1
                if downloaded % 10 == 0:
                    print(f'  [progress] {downloaded} saved', flush=True)
            elif res.get('status') not in ('existing',):
                print(f"  [{res.get('status')}] {res.get('file')}: {res.get('reason') or res.get('detail')}", flush=True)

    manifest.save()
    print(f'Non-DOT bulk done: {downloaded} new PDFs saved.', flush=True)


if __name__ == '__main__':
    main()
