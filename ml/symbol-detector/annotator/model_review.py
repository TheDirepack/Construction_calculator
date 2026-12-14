"""Standalone review server for model proposals — shows nothing else.

Separate from ``annotator.web`` on purpose: this UI shows the full PDF with
only the boxes the detector proposed (``review_source == "model"``), so grading
is about the model's output and not about the human labels around it.

Pages are rendered straight from the PDF at any zoom (cached), so every
document of the label store is reviewable — labelled or not.

Actions per proposal and what they mean for training:

* **accept** — the box is a real, correctly labelled device: it becomes a
  human-verified positive (``review_status="accepted"``,
  ``review_source="human"``, ``verified_ground_truth=True``, ``uncertain=False``).
* **reject wrong label** — a device IS at that spot but the class is wrong:
  the box moves to ``rejected_proposals`` with ``reject_reason="wrong_label"``
  (a class-negative example, not a location negative).
* **reject no device** — there is nothing at that spot: the box moves to
  ``rejected_proposals`` with ``reject_reason="no_device"`` (a location
  negative: training must not see a symbol there).
* **mark page blank** — the whole page has no devices: every pending proposal
  on it is rejected as ``no_device`` and the page is attested
  ``verified_no_symbols`` (a verified-empty page: the strongest negative).

Rejected proposals are never re-proposed (the annotator's merge rules keep a
box a person rejected anywhere out of future proposals).
"""
from __future__ import annotations

import argparse
import fcntl
import ipaddress
import json
import re
import socket
import struct
import subprocess
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import fitz

from annotator import document_labels, label_store

SIOCGIFADDR = 0x8915
_INTERFACE_IPS_TTL = 5.0
_interface_ip_cache: tuple[float, frozenset[str]] = (0.0, frozenset())

MODEL_SOURCE = "model"
PENDING = "unreviewed"
BASE_DPI = 150          # coordinates in the labels are pixels at this DPI
RENDER_CACHE = Path("/tmp/model_review_cache")


def _local_interface_ips() -> frozenset[str]:
    """The IPv4 addresses this machine's interfaces currently hold (cached)."""
    global _interface_ip_cache
    now = time.monotonic()
    if now - _interface_ip_cache[0] < _INTERFACE_IPS_TTL:
        return _interface_ip_cache[1]
    found: set[str] = set()
    try:
        interfaces = socket.if_nameindex()
    except OSError:
        interfaces = []
    for _index, ifname in interfaces:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            packed = fcntl.ioctl(sock.fileno(), SIOCGIFADDR,
                                 struct.pack("256s", ifname[:15].encode()))
            found.add(socket.inet_ntoa(packed[20:24]))
        except OSError:
            continue
        finally:
            sock.close()
    _interface_ip_cache = (now, frozenset(found))
    return _interface_ip_cache[1]


def _is_trusted_host(host_name: str) -> bool:
    """Loopback, private, or one of this machine's own addresses (Netbird)."""
    host_name = host_name.lower().rstrip(".")
    try:
        ip = ipaddress.ip_address(host_name.strip("[]"))
    except ValueError:
        return False
    return ip.is_loopback or ip.is_private or ip.is_unspecified or (
        host_name in _local_interface_ips())


# ---------------------------------------------------------------- label access
class Doc:
    """One label-store document folder, its labels file and its source PDF."""

    def __init__(self, folder: Path, data_root: Path) -> None:
        self.folder = folder
        meta = json.loads((folder / "document.json").read_text(encoding="utf-8"))
        self.name = folder.name
        doc_meta = meta.get("document") or {}
        pdf = doc_meta.get("path") or doc_meta.get("file") or meta.get("file") or ""
        self.pdf = Path(pdf)
        self.prefix = meta.get("json_prefix") or folder.name

    @staticmethod
    def _pdf_stem(path_like: str) -> str:
        return Path(path_like).name

    def labels_file(self) -> Path:
        return self.folder / f"{self.prefix}_labels.json"

    def labels(self) -> dict:
        if self.labels_file().is_file():
            return json.loads(self.labels_file().read_text(encoding="utf-8"))
        return {}

    def pages(self) -> dict[int, dict]:
        return {int(k): v for k, v in (self.labels().get("pages") or {}).items()}

    def page_count(self) -> int:
        pages = self.pages()
        if pages:
            return max(pages)
        meta = json.loads((self.folder / "document.json").read_text(encoding="utf-8"))
        return int((meta.get("document") or {}).get("page_count") or 1)

    def pending(self, page: int) -> list[dict]:
        entry = self.pages().get(page) or {}
        return [i for i in (entry.get("instances") or [])
                if i.get("review_source") == MODEL_SOURCE
                and i.get("review_status") == PENDING]

    def image_path(self, page: int) -> Path | None:
        entry = self.pages().get(page) or {}
        name = entry.get("image_path")
        return (self.folder / name) if name else None

    def render(self, page: int, zoom: float) -> bytes:
        """The page as PNG at BASE_DPI * zoom, cached on disk."""
        cache_key = RENDER_CACHE / f"{self.name}_p{page:04d}_z{int(zoom*100)}.png"
        if cache_key.is_file():
            return cache_key.read_bytes()
        doc = fitz.open(self.pdf)
        pg = doc[page - 1]
        pix = pg.get_pixmap(dpi=int(BASE_DPI * zoom))
        cache_key.parent.mkdir(parents=True, exist_ok=True)
        tmp = cache_key.with_suffix(".tmp")
        tmp.write_bytes(pix.tobytes("png"))
        tmp.replace(cache_key)
        return cache_key.read_bytes()


def iter_docs(store: Path, data_root: Path) -> list[Doc]:
    docs: list[Doc] = []
    for doc in label_store.iter_documents(store, skip_missing=True):
        try:
            docs.append(Doc(doc.folder, data_root))
        except Exception:
            continue
    return docs


def pending_count(doc: Doc, page: int) -> int:
    return len(doc.pending(page))


# ------------------------------------------------------------------ batch scan
_scan_proc: subprocess.Popen | None = None


def start_scan() -> dict:
    """One GPU batch: the next 16 documents by review state (unlabelled first,
    then partial, then labelled). Refuses while training runs or when disk is
    below the floor; safe to press repeatedly — each press is one batch."""
    global _scan_proc
    if _scan_proc is not None and _scan_proc.poll() is None:
        return {"ok": False, "error": "a scan batch is already running",
                "log": str(_SCAN_LOG)}
    batch = Path(__file__).resolve().parent.parent / "scripts_prelabel_batch.py"
    cmd = [sys.executable, str(batch), "--store", str(_STORE),
           "--data-root", str(_DATA_ROOT), "--weights", str(_WEIGHTS),
           "--model-tag", "prelabel_v10_r1", "--out", str(_OUT)]
    _SCAN_LOG.parent.mkdir(parents=True, exist_ok=True)
    log = open(_SCAN_LOG, "ab")
    _scan_proc = subprocess.Popen(cmd, stdout=log, stderr=subprocess.STDOUT,
                                  start_new_session=True)
    return {"ok": True, "pid": _scan_proc.pid, "log": str(_SCAN_LOG)}


def stop_scan() -> dict:
    global _scan_proc
    if _scan_proc is None or _scan_proc.poll() is not None:
        return {"ok": True, "note": "no scan running"}
    _scan_proc.terminate()
    try:
        _scan_proc.wait(timeout=30)
    except subprocess.TimeoutExpired:
        _scan_proc.kill()
    return {"ok": True, "note": "scan stopped"}


# ------------------------------------------------------------------ web server
UI = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Model proposal review</title>
<style>
 body{font-family:system-ui,sans-serif;margin:0;background:#141414;color:#eee;overflow:hidden}
 header{display:flex;gap:8px;align-items:center;padding:6px 10px;background:#1b1b1b;flex-wrap:wrap}
 select,input,button{font-size:13px;padding:4px 8px;border-radius:6px;border:1px solid #444;background:#2a2a2a;color:#eee}
 button{cursor:pointer} button:hover{background:#3a3a3a} button.on{outline:2px solid #8cf}
 #zoom{width:64px}
 #main{display:flex;height:calc(100vh - 46px)}
 #side{width:270px;background:#1b1b1b;overflow-y:auto;padding:8px;font-size:12px}
 #side table{border-collapse:collapse;width:100%} #side td,#side th{padding:3px 6px;border-bottom:1px solid #333;cursor:pointer;text-align:left}
 #side tr.sel{background:#333}
 #stage{flex:1;overflow:auto;position:relative;text-align:center}
 #stack{position:relative;display:inline-block}
 #stack img{display:block}
 canvas{position:absolute;inset:0;width:100%;height:100%}
 #status{position:fixed;bottom:0;left:0;right:0;background:#1b1b1b;padding:6px 14px;color:#9f9;min-height:18px;font-size:13px}
 #pending{margin-left:auto}
 .acc{background:#1c4d1c}.wl{background:#5a4a1c}.nd{background:#5a1c1c}.blk{background:#333}
</style></head><body>
<header>
 <label>Doc <select id="doc"></select></label>
 <button id="prev">&#8592;</button><input id="pg" style="width:52px"><span id="pc"></span><button id="next">&#8594;</button>
 <button id="zout">-</button><span id="zoomv">1.0x</span><button id="zin">+</button><button id="zfit">fit</button>
 <span style="flex:1"></span>
 <span id="pending"></span>
 <button id="scan" title="Run one GPU batch: the next 16 documents by review state">Scan 16 more PDFs</button>
</header>
<div id="main">
 <div id="side"><b>Proposals on this page</b><div id="list"></div></div>
 <div id="stage"><div id="stack"><img id="pageimg"><canvas id="cv"></canvas></div></div>
</div>
<div id="status">click a box to select; keyboard: A accept &middot; W wrong label &middot; N no device &middot; K page blank</div>
<script src="/ui.js"></script></body></html>"""

UI_JS = r"""let docs=[], doc=null, pageCount=1, page=1, zoom=1.0, boxes=[], sel=-1, imgW=1, imgH=1;
const $=id=>document.getElementById(id);
function api(path, body){return fetch(path, body?{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)}:path).then(r=>{if(!r.ok)return r.json().then(e=>Promise.reject(e.error||r.status));return r.json()})}
function status(s){$('status').textContent=s}
function zoomLabel(){$('zoomv').textContent=zoom.toFixed(2)+'x'}
async function loadDocs(){
  docs=await api('/docs'); const sel=$('doc'); sel.innerHTML='';
  for(const d of [...docs.filter(x=>x.pending>0), ...docs.filter(x=>!x.pending)]){
    const o=document.createElement('option'); o.value=d.name;
    o.textContent=`${d.pdf_name} (${d.pending} pending)`; sel.appendChild(o);
  }
}
async function show(d, p, keepZoom){
  doc=(d!==undefined&&d!==null)?d:doc; page=p||page;
  const meta=await api('/page?d='+encodeURIComponent(doc)+'&p='+page+'&zoom='+zoom);
  pageCount=meta.page_count; boxes=meta.boxes||[]; sel=-1;
  $('pg').value=page; $('pc').textContent='/ '+pageCount;
  $('pending').textContent=boxes.length+' pending on this page';
  const img=$('pageimg');
  img.onload=()=>{const c=$('cv'); imgW=img.naturalWidth; imgH=img.naturalHeight;
    c.width=imgW; c.height=imgH; draw(); buildList();};
  img.src='/render?d='+encodeURIComponent(doc)+'&p='+page+'&z='+zoom+'&t='+Date.now();
  renderList();
}
function draw(){const c=$('cv'),g=c.getContext('2d');g.clearRect(0,0,c.width,c.height);
 boxes.forEach((b,i)=>{const [x0,y0,x1,y1]=b.bbox;const s=i===sel;
  g.strokeStyle=s?'#ff3b3b':(b.conf>=0.5?'#22cc44':'#ff8800');g.lineWidth=s?6:3;
  g.strokeRect(x0,y0,x1-x0,y1-y0);
  g.fillStyle=s?'#ff3b3b':(b.conf>=0.5?'#22cc44':'#ff8800');
  g.font=`${Math.max(14,c.width/90)}px sans-serif`;
  g.fillText(`${b.family}.${b.variant} ${b.conf.toFixed(2)}`,x0,Math.max(18,y0-6));});}
function renderList(){const l=$('list');
 l.innerHTML=boxes.length?'':'<i>no pending proposals on this page</i>';
 boxes.forEach((b,i)=>{const tr=document.createElement('div');
  tr.innerHTML=`<b>#${i}</b> ${b.family}.${b.variant} — ${b.conf.toFixed(2)}`;
  tr.style.padding='3px'; tr.style.cursor='pointer';
  tr.addEventListener('click',()=>{sel=i;draw();renderList();$('boxinfo').textContent='';});
  l.appendChild(tr);});}
function buildList(){renderList();}
async function act(action,extra){ if(sel<0){status('select a box first (click it)');return;}
 const b=boxes[sel];
 const res=await api('/act',Object.assign({d:doc,page:page,action:action,instance_id:b.instance_id},extra||{}));
 status(res.note); boxes.splice(sel,1); sel=-1;
 $('pending').textContent=boxes.length+' pending on this page'; draw(); renderList();
}
document.querySelectorAll('[data-act]').forEach(b=>b.addEventListener('click',()=>{
 const a=b.dataset.act;
 if(a==='blank'){ if(!confirm('Mark this page as having NO devices? Every pending proposal is rejected as no-device.'))return;
   api('/blank',{d:doc,page:page}).then(r=>{status(r.note);show(doc,page,true);}); return;}
 if(a==='wrong_label'){ const c=prompt('Correct class (family.variant, blank = keep the box as a class-negative only):');
   if(c===null)return; const [f,v]=c?c.split('.'):[null,null];
   act('wrong_label',{family:f||null,variant:v||null}); return;}
 act(a);
}));
document.addEventListener('keydown',e=>{
 if(e.target.tagName==='INPUT'||e.target.tagName==='SELECT')return;
 const k=e.key.toLowerCase();
 if(k==='a')act('accept');
 else if(k==='w')document.querySelector('[data-act=wrong_label]').click();
 else if(k==='n')document.querySelector('[data-act=no_device]').click();
 else if(k==='k')document.querySelector('[data-act=blank]').click();
 else if(k==='arrowright'||k==='pagedown'){page=Math.min(pageCount,page+1);show();}
 else if(k==='arrowleft'||k==='pageup'){page=Math.max(1,page-1);show();}
});
$('prev').addEventListener('click',()=>{page=Math.max(1,page-1);show();});
$('next').addEventListener('click',()=>{page=Math.min(pageCount,page+1);show();});
$('pg').addEventListener('change',()=>{page=Math.max(1,Math.min(pageCount,parseInt($('pg').value)||1));show();});
$('zin').addEventListener('click',()=>{zoom=Math.min(4,zoom*1.25);zoomLabel();show();});
$('zout').addEventListener('click',()=>{zoom=Math.max(0.25,zoom/1.25);zoomLabel();show();});
$('zfit').addEventListener('click',()=>{zoom=1.0;zoomLabel();show();});
$('doc').addEventListener('change',()=>{page=1;show($('doc').value,1,true);});
$('scan').addEventListener('click',()=>{
 status('starting a scan batch on the GPU…');
 api('/scan',{}).then(r=>{ if(!r.ok){status(r.error||'could not start');return;}
   status('scan batch started (pid '+r.pid+')'); checkScan(); });
});
function checkScan(){ fetch('/scan_status').then(r=>r.json()).then(st=>{
  if(st.running){ $('scan').textContent='scanning…'; $('scan').classList.add('on');
    setTimeout(checkScan, 15000); }
  else { $('scan').textContent='Scan 16 more PDFs'; $('scan').classList.remove('on');
    loadDocs().then(()=>show(doc,page,true)); }
});}
checkScan();
loadDocs().then(()=>{ if(docs.length){doc=docs.find(x=>x.pending>0)?.name||docs[0].name; show(doc,1);} });"""


class Handler(BaseHTTPRequestHandler):
    server_version = "ModelReview/1.1"
    store: Path = Path(".")
    data_root: Path = Path(".")

    def _trusted_host(self) -> bool:
        host = self.headers.get("Host", "").lower()
        name = host.split(":", 1)[0] if ":" in host else host
        if ":" in host and host.split(":", 1)[1] not in ("", str(self.server.server_port)):
            return False
        return _is_trusted_host(name)

    def _send(self, code: int, body: bytes, mime: str) -> None:
        self.send_response(code)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _json(self, code: int, payload) -> None:
        self._send(code, json.dumps(payload, default=str).encode(), "application/json")

    def _doc(self, docs: list[Doc], name: str | None) -> Doc:
        if not name:
            raise ValueError("missing document")
        for doc in docs:
            if doc.name == name:
                return doc
        raise ValueError(f"unknown document {name!r}")

    def do_GET(self) -> None:
        if not self._trusted_host():
            self._json(403, {"error": "trusted host header required"})
            return
        url = urlsplit(self.path)
        q = {k: v[0] for k, v in parse_qs(url.query).items()}
        docs = iter_docs(self.server.store, self.server.data_root)
        try:
            if url.path == "/":
                self._send(200, UI.encode(), "text/html; charset=utf-8")
            elif url.path == "/ui.js":
                self._send(200, UI_JS.encode(), "text/javascript")
            elif url.path == "/docs":
                out = []
                for doc in docs:
                    n = sum(pending_count(doc, p) for p in doc.pages())
                    out.append({"name": doc.name, "pdf_name": doc.pdf.name, "pending": n})
                self._json(200, out)
            elif url.path == "/page":
                doc = self._doc(docs, q.get("d"))
                page = int(q.get("p") or 1)
                boxes = [{"instance_id": i["instance_id"],
                          "bbox": [float(v) for v in i["bbox_xyxy"]],
                          "family": i.get("symbol_family", "?"),
                          "variant": i.get("symbol_variant", ""),
                          "conf": float(i.get("model_confidence") or i.get("proposal_score") or 0)}
                         for i in doc.pending(page)]
                self._json(200, {"doc": doc.name, "page": page,
                                 "page_count": doc.page_count(), "boxes": boxes})
            elif url.path == "/scan_status":
                running = _scan_proc is not None and _scan_proc.poll() is None
                self._json(200, {"running": running,
                                 "last": _scan_proc.poll() if _scan_proc else None})
            elif url.path == "/render":
                doc = self._doc(docs, q.get("d"))
                page = int(q.get("p") or 1)
                zoom = max(0.25, min(4.0, float(q.get("z") or 1.0)))
                self._send(200, doc.render(page, zoom), "image/png")
            else:
                self._json(404, {"error": "unknown endpoint"})
        except (ValueError, KeyError, FileNotFoundError, RuntimeError) as exc:
            self._json(409, {"error": str(exc)})

    def do_POST(self) -> None:
        if not self._trusted_host():
            self._json(403, {"error": "trusted host header required"})
            return
        length = int(self.headers.get("Content-Length") or 0)
        try:
            body = json.loads(self.rfile.read(length) or b"{}")
        except json.JSONDecodeError:
            self._json(400, {"error": "bad json"})
            return
        docs = iter_docs(self.server.store, self.server.data_root)
        try:
            if self.path == "/act":
                doc = self._doc(docs, body.get("d"))
                self._json(200, apply_action(doc, int(body["page"]), body["action"],
                                             body.get("instance_id"),
                                             body.get("family"), body.get("variant")))
            elif self.path == "/blank":
                doc = self._doc(docs, body.get("d"))
                self._json(200, mark_blank(doc, int(body["page"])))
            elif self.path == "/scan":
                self._json(200, start_scan())
            elif self.path == "/stop_scan":
                self._json(200, stop_scan())
            else:
                self._json(404, {"error": "unknown endpoint"})
        except (ValueError, KeyError, FileNotFoundError) as exc:
            self._json(409, {"error": str(exc)})

    def log_message(self, fmt: str, *args) -> None:
        pass


def apply_action(doc: Doc, page: int, action: str, instance_id: str | None = None,
                 family: str | None = None, variant: str | None = None) -> dict:
    """Accept / reject (wrong label or no device) one pending model proposal."""
    pages = doc.pages()
    entry = pages.get(page)
    if entry is None:
        raise ValueError(f"no page {page} in {doc.name}")
    instances = list(entry.get("instances") or [])
    rejected = list(entry.get("rejected_proposals") or [])
    hit = next((i for i in instances
                if i.get("instance_id") == instance_id
                and i.get("review_source") == MODEL_SOURCE
                and i.get("review_status") == PENDING), None)
    if hit is None:
        raise ValueError(f"no pending model proposal {instance_id!r} on page {page}")
    instances.remove(hit)

    if action == "accept":
        if family:
            hit["symbol_family"], hit["symbol_variant"] = family, variant
        hit.update(review_status="accepted", review_source="human",
                   verified_ground_truth=True, uncertain=False,
                   reviewed_at=time.strftime("%Y-%m-%dT%H:%M:%S"))
        instances.append(hit)
        note = "accepted as human-verified positive"
    elif action in ("wrong_label", "no_device"):
        hit.update(review_status="rejected", review_source="human",
                   verified_ground_truth=False, uncertain=False,
                   reject_reason=action,
                   reviewed_at=time.strftime("%Y-%m-%dT%H:%M:%S"))
        if family:
            hit["suggested_family"], hit["suggested_variant"] = family, variant
        rejected.append(hit)
        note = f"rejected as {action}"
    else:
        raise ValueError(f"unknown action {action!r}")

    entry["instances"] = instances
    entry["rejected_proposals"] = rejected
    stored = doc.pages().get(page) or {}
    merged = dict(stored, **{k: entry[k] for k in ("instances", "rejected_proposals")})
    entry_, revision = None, None
    raw = doc.labels_file()
    data = json.loads(raw.read_text(encoding="utf-8"))
    revision = data.get("revision")
    document_labels.write_page(doc.folder, doc.prefix, page, merged,
                               expected_revision=revision)
    remaining = sum(1 for i in merged.get("instances", [])
                    if i.get("review_source") == MODEL_SOURCE
                    and i.get("review_status") == PENDING)
    return {"ok": True, "note": note, "remaining": remaining}


def mark_blank(doc: Doc, page: int) -> dict:
    """The page has no devices: reject every pending proposal as no_device
    and attest the page verified-empty (the strongest negative)."""
    pages = doc.pages()
    entry = pages.get(page)
    if entry is None:
        raise ValueError(f"no page {page} in {doc.name}")
    instances = list(entry.get("instances") or [])
    rejected = list(entry.get("rejected_proposals") or [])
    kept: list[dict] = []
    n = 0
    for inst in instances:
        if (inst.get("review_source") == MODEL_SOURCE
                and inst.get("review_status") == PENDING):
            inst.update(review_status="rejected", review_source="human",
                        verified_ground_truth=False, uncertain=False,
                        reject_reason="no_device",
                        reviewed_at=time.strftime("%Y-%m-%dT%H:%M:%S"))
            rejected.append(inst)
            n += 1
        else:
            kept.append(inst)
    entry["instances"] = kept
    entry["rejected_proposals"] = rejected
    entry["verified_no_symbols"] = True
    entry["annotation_completeness_verified"] = True
    raw = doc.labels_file()
    data = json.loads(raw.read_text(encoding="utf-8"))
    document_labels.write_page(doc.folder, doc.prefix, page, entry,
                               expected_revision=data.get("revision"))
    return {"ok": True, "note": f"page marked blank; {n} proposals rejected as no_device",
            "remaining": 0}


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--store", type=Path, required=True,
                   help="label-store root whose devices/ folders hold the proposals")
    p.add_argument("--data-root", type=Path, required=True,
                   help="blueprints_and_libraries root (locates each PDF)")
    p.add_argument("--host", default="0.0.0.0")
    p.add_argument("--port", type=int, default=8766)
    p.add_argument("--weights", type=Path, required=True,
                   help="the detector checkpoint the pre-labeller scans with")
    p.add_argument("--out", type=Path, default=None,
                   help="pre-labeller summary/output root (default work/model_proposals)")
    args = p.parse_args(argv)

    store = args.store.expanduser().resolve()
    data_root = args.data_root.expanduser().resolve()
    if not store.is_dir():
        raise SystemExit(f"label store not found: {store}")

    class S(ThreadingHTTPServer):
        daemon_threads = True

    global _STORE, _DATA_ROOT, _WEIGHTS, _OUT, _SCAN_LOG
    _STORE, _DATA_ROOT = store, data_root
    _WEIGHTS = args.weights.resolve() if args.weights else None
    _OUT = args.out.resolve() if args.out else Path("work/model_proposals")
    _SCAN_LOG = _OUT / "prelabel_scan.log"
    server = S((args.host, args.port), Handler)
    server.store = store
    server.data_root = data_root
    print(f"model proposal review: http://{args.host}:{args.port}/  store={store}",
          flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
