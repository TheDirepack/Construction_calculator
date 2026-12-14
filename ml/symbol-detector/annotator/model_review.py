"""Standalone review server for model proposals — shows nothing else.

Separate from ``annotator.web`` on purpose: this UI shows the full PDF with
only the boxes the detector proposed (``review_source == "model"``), so grading
is about the model's output and not about the human labels around it.

Reads proposals from a SEPARATE proposal store (``--proposals-dir``), not the
training label store — scanned proposals don't touch training data until the
user grades them and the reviewed pages are explicitly pushed.

Pages are rendered straight from the PDF at any zoom (cached), so every
document of the label store is reviewable — labelled or not.

Actions per proposal and what they mean for training:

* **accept** — the box is a real, correctly labelled device: it becomes a
  human-verified positive.
* **reject wrong label** — a device IS at that spot but the class is wrong:
  ``reject_reason="wrong_label"`` (a class-negative example).
* **reject no device** — there is nothing at that spot:
  ``reject_reason="no_device"`` (a location negative).
* **mark page blank** — every pending proposal on the page is rejected as
  ``no_device`` and the page is attested ``verified_no_symbols``.
"""
from __future__ import annotations

import argparse
import fcntl
import ipaddress
import json
import math
import os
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

SIOCGIFADDR = 0x8915
_INTERFACE_IPS_TTL = 5.0
_interface_ip_cache: tuple[float, frozenset[str]] = (0.0, frozenset())

MODEL_SOURCE = "model"
PENDING = "unreviewed"
BASE_DPI = 150


def _local_interface_ips() -> frozenset[str]:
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
    host_name = host_name.lower().rstrip(".")
    try:
        ip = ipaddress.ip_address(host_name.strip("[]"))
    except ValueError:
        return False
    return ip.is_loopback or ip.is_private or ip.is_unspecified or (
        host_name in _local_interface_ips())


# ------------------------------------------------------------------ proposal access
def _load_json(path: Path) -> dict:
    if path.is_file():
        return json.loads(path.read_text(encoding="utf-8"))
    return {}


def _save_json(path: Path, data: dict) -> None:
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, indent=2, default=str), encoding="utf-8")
    tmp.replace(path)


def _proposal_dir(proposals_root: Path, pdf_name: str) -> Path:
    """The proposal folder for a PDF: <proposals_root>/<pdf_stem>_<hash12>/."""
    import hashlib
    pdf_path = proposals_root.parent / "1_blueprints" / pdf_name
    if not pdf_path.is_file():
        # search
        for p in proposals_root.parent.glob("1_blueprints/*.pdf"):
            if p.stem == Path(pdf_name).stem:
                pdf_path = p
                break
    h = hashlib.sha256(pdf_path.read_bytes()[:1 << 20]).hexdigest()[:12] if pdf_path.is_file() else "unknown"
    d = proposals_root / f"{Path(pdf_name).stem}_{h}"
    d.mkdir(parents=True, exist_ok=True)
    return d


def _labels_path(pdir: Path) -> Path:
    meta = _load_json(pdir / "document.json")
    prefix = meta.get("json_prefix") or pdir.name
    return pdir / f"{prefix}_labels.json"


def _pages(pdir: Path) -> dict[int, dict]:
    return {int(k): v for k, v in (_load_json(_labels_path(pdir)).get("pages") or {}).items()}


def _pending(pdata: dict) -> list[dict]:
    return [i for i in (pdata.get("instances") or [])
            if i.get("review_source") == MODEL_SOURCE
            and i.get("review_status") == PENDING]


def _pdf_for(pdir: Path, proposals_root: Path) -> Path | None:
    meta = _load_json(pdir / "document.json")
    doc = meta.get("document") or {}
    pdf = doc.get("path") or ""
    if pdf and Path(pdf).is_file():
        return Path(pdf)
    name = Path(pdf).name if pdf else ""
    for p in proposals_root.parent.glob("1_blueprints/*.pdf"):
        if p.name == name:
            return p
    return None


def _scan_state(proposals_root: Path) -> dict:
    return _load_json(proposals_root / "scan_state.json")


def _save_scan_state(proposals_root: Path, state: dict) -> None:
    _save_json(proposals_root / "scan_state.json", state)


# ------------------------------------------------------------------ web server
UI = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Model proposal review</title>
<style>
 body{font-family:system-ui,sans-serif;margin:0;background:#141414;color:#eee;overflow:hidden}
 header{display:flex;gap:8px;align-items:center;padding:6px 10px;background:#1b1b1b;flex-wrap:wrap}
 select,input,button{font-size:13px;padding:4px 8px;border-radius:6px;border:1px solid #444;background:#2a2a2a;color:#eee}
 button{cursor:pointer} button:hover{background:#3a3a3a} button.on{outline:2px solid #8cf}
 #main{display:flex;height:calc(100vh - 46px)}
 #side{width:270px;background:#1b1b1b;overflow-y:auto;padding:8px;font-size:12px}
 #side .prop{padding:4px 6px;border-bottom:1px solid #333;cursor:pointer}
 #side .prop.sel{background:#444}
 #side .prop .cls{color:#8cf}
 #side .prop .conf{float:right}
 #stage{flex:1;overflow:auto;position:relative;text-align:center}
 #stack{position:relative;display:inline-block}
 #stack img{display:block}
 canvas{position:absolute;inset:0;width:100%;height:100%}
 #status{position:fixed;bottom:0;left:0;right:0;background:#1b1b1b;padding:6px 14px;color:#9f9;min-height:18px;font-size:13px}
 .acc{background:#1c4d1c}.wl{background:#5a4a1c}.nd{background:#5a1c1c}.blk{background:#333}
</style></head><body>
<header>
 <label>Doc <select id="doc"></select></label>
 <button id="prev">&#8592;</button><input id="pg" style="width:52px"><span id="pc"></span><button id="next">&#8594;</button>
 <button id="zout">-</button><span id="zoomv">1.0x</span><button id="zin">+</button><button id="zfit">fit</button>
 <span style="flex:1"></span>
 <span id="pending"></span>
 <button id="scan" title="Run one GPU batch: the next 16 unlabelled PDFs">Scan 16 more</button>
</header>
<div id="main">
 <div id="side"><b>Model proposals on this page</b><div id="list"></div></div>
 <div id="stage"><div id="stack"><img id="pageimg"><canvas id="cv"></canvas></div></div>
</div>
<div id="status">click a box to select &middot; A accept &middot; W wrong label &middot; N no device &middot; K page blank</div>
<script src="/ui.js"></script></body></html>"""

UI_JS = r"""let docs=[], doc=null, pageCount=1, page=1, zoom=1.0, boxes=[], sel=-1, imgW=1, imgH=1;
const $=id=>document.getElementById(id);
function api(path, body){return fetch(path, body?{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)}:path)
 .then(r=>{if(!r.ok)return r.json().then(e=>Promise.reject(new Error(e.error||r.status)));return r.json()})}
function status(s){$('status').textContent=s}
async function loadDocs(){
  docs=await api('/docs');
  const sel=$('doc'); sel.innerHTML='';
  for(const d of [...docs.filter(x=>x.pending>0), ...docs.filter(x=>!x.pending)]){
    const o=document.createElement('option'); o.value=d.name;
    o.textContent=`${d.pdf_name} (${d.pending})`; sel.appendChild(o);
  }
}
async function show(d, p){
  if(d!==undefined&&d!==null)doc=d; if(p)page=p;
  const meta=await api('/page?d='+encodeURIComponent(doc)+'&p='+page+'&zoom='+zoom);
  pageCount=meta.page_count||1; boxes=meta.boxes||[]; sel=-1;
  $('pg').value=page; $('pc').textContent='/ '+pageCount;
  $('pending').textContent=boxes.length+' pending';
  const img=$('pageimg');
  img.onload=()=>{const c=$('cv'); imgW=img.naturalWidth; imgH=img.naturalHeight;
    c.width=imgW; c.height=imgH; draw(); renderList();};
  img.src='/render?d='+encodeURIComponent(doc)+'&p='+page+'&z='+zoom+'&t='+Date.now();
  if(img.complete) img.onload();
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
  tr.className='prop'+(i===sel?' sel':'');
  tr.innerHTML=`<span class="cls">${b.family}.${b.variant}</span><span class="conf">${b.conf.toFixed(2)}</span>`;
  tr.addEventListener('click',()=>{sel=i;draw();renderList();});
  l.appendChild(tr);});}
async function act(action,extra){ if(sel<0){status('select a box first (click it)');return;}
 const b=boxes[sel];
 const res=await api('/act',Object.assign({d:doc,page:page,action:action,instance_id:b.instance_id},extra||{}));
 status(res.note); boxes.splice(sel,1); sel=-1;
 $('pending').textContent=boxes.length+' pending'; draw(); renderList();
}
document.querySelectorAll('[data-act]').forEach(b=>b.addEventListener('click',()=>{
 const a=b.dataset.act;
 if(a==='blank'){ if(!confirm('Mark this page as having NO devices? Every pending proposal is rejected as no-device.'))return;
   api('/blank',{d:doc,page:page}).then(r=>{status(r.note);show(doc,page);}); return;}
 if(a==='wrong_label'){ const c=prompt('Correct class (family.variant, blank = class-negative only):');
   if(c===null)return; const [f,v]=c?c.split('.'):[null,null];
   act('wrong_label',{family:f,variant:v||''}); return;}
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
$('doc').addEventListener('change',()=>{page=1;show($('doc').value,1);});
$('scan').addEventListener('click',()=>{
 status('starting a scan batch on the GPU…');
 api('/scan',{}).then(r=>{ if(!r.ok){status(r.error||'could not start');return;}
   status('scan batch started (pid '+r.pid+')'); pollScan(); });
});
function pollScan(){ fetch('/scan_status').then(r=>r.json()).then(st=>{
  if(st.running){ $('scan').textContent='scanning…'; $('scan').classList.add('on');
    setTimeout(pollScan, 15000); }
  else { $('scan').textContent='Scan 16 more'; $('scan').classList.remove('on');
    status('scan finished: '+JSON.stringify(st.last||{}));
    loadDocs().then(()=>show(doc,page)); }
});}
pollScan();
loadDocs().then(()=>{ if(docs.length){doc=docs.find(x=>x.pending>0)?.name||docs[0].name; show(doc,1);} });"""


class Handler(BaseHTTPRequestHandler):
    server_version = "ModelReview/1.2"
    proposals_root: Path = Path(".")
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

    def _pdir(self, name: str) -> Path:
        for d in self.proposals_root.iterdir():
            if d.is_dir() and d.name == name:
                return d
        raise ValueError(f"unknown document {name!r}")

    def _pdf(self, pdir: Path) -> Path:
        meta = _load_json(pdir / "document.json")
        doc = meta.get("document") or {}
        pdf = doc.get("path") or meta.get("file") or ""
        if pdf and Path(pdf).is_file():
            return Path(pdf)
        for p in self.data_root.glob("1_blueprints/*.pdf"):
            if p.stem == pdir.name.split("_")[0]:
                return p
        raise FileNotFoundError(f"PDF for {pdir.name} not found")

    def do_GET(self) -> None:
        if not self._trusted_host():
            self._json(403, {"error": "trusted host header required"})
            return
        url = urlsplit(self.path)
        q = {k: v[0] for k, v in parse_qs(url.query).items()}
        try:
            if url.path == "/":
                self._send(200, UI.encode(), "text/html; charset=utf-8")
            elif url.path == "/ui.js":
                self._send(200, UI_JS.encode(), "text/javascript")
            elif url.path == "/docs":
                out = []
                for d in sorted(self.proposals_root.iterdir()):
                    if not d.is_dir() or d.name.startswith("."):
                        continue
                    lp = _labels_path(d)
                    pages = _pages(d)
                    n = sum(len(_pending(p)) for p in pages.values())
                    pdf = _pdf_for(d, self.proposals_root)
                    out.append({"name": d.name, "pdf_name": pdf.name if pdf else d.name, "pending": n})
                self._json(200, out)
            elif url.path == "/pages":
                pdir = self._pdir(q.get("d"))
                pages = _pages(pdir)
                out = []
                for pno in sorted(pages):
                    out.append({"page": pno, "pending": len(_pending(pages[pno]))})
                for i in range(1, (_pdf_for(pdir, self.proposals_root) and fitz.open(self._pdf_for(pdir, self.proposals_root)).page_count or 1) + 1):
                    if i not in pages:
                        out.append({"page": i, "pending": 0})
                self._json(200, sorted(out, key=lambda x: x["page"]))
            elif url.path == "/page":
                pdir = self._pdir(q.get("d"))
                page = int(q.get("p") or 1)
                pages = _pages(pdir)
                pdata = pages.get(page) or {}
                boxes = [{"instance_id": i["instance_id"],
                          "bbox": [float(v) for v in i["bbox_xyxy"]],
                          "family": i.get("symbol_family", "?"),
                          "variant": i.get("symbol_variant", ""),
                          "conf": float(i.get("model_confidence") or i.get("proposal_score") or 0)}
                         for i in _pending(pdata)]
                pdf = self._pdf(pdir)
                page_count = fitz.open(pdf).page_count if pdf else 1
                self._json(200, {"doc": pdir.name, "page": page,
                                 "page_count": page_count, "boxes": boxes})
            elif url.path == "/render":
                pdir = self._pdir(q.get("d"))
                page = int(q.get("p") or 1)
                zoom = max(0.25, min(4.0, float(q.get("z") or 1.0)))
                pdf = self._pdf(pdir)
                cache_key = Path("/tmp/model_review_cache") / f"{pdir.name}_p{page:04d}_z{int(zoom*100)}.png"
                if cache_key.is_file():
                    self._send(200, cache_key.read_bytes(), "image/png")
                    return
                pg = fitz.open(pdf)[page - 1]
                pix = pg.get_pixmap(dpi=int(BASE_DPI * zoom))
                cache_key.parent.mkdir(parents=True, exist_ok=True)
                cache_key.write_bytes(pix.tobytes("png"))
                self._send(200, pix.tobytes("png"), "image/png")
            elif url.path == "/scan":
                self._json(200, self._start_scan())
            elif url.path == "/scan_status":
                state = _scan_state(self.proposals_root)
                running = state.get("scan_running") is True
                self._json(200, {"running": running, "last": state.get("last_scan_result")})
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
        try:
            pdir = self._pdir(body.get("d"))
            page = int(body.get("page") or 1)
            pages = _pages(pdir)
            pdata = pages.get(page)
            if pdata is None:
                raise ValueError(f"no page {page}")
            action = body.get("action")
            instance_id = body.get("instance_id")
            if action == "accept":
                hit = next((i for i in _pending(pdata)
                            if i.get("instance_id") == instance_id), None)
                if hit is None:
                    raise ValueError(f"no pending proposal {instance_id!r}")
                if body.get("family"):
                    hit["symbol_family"] = body["family"]
                if body.get("variant"):
                    hit["symbol_variant"] = body["variant"]
                hit.update(review_status="accepted", review_source="human",
                           verified_ground_truth=True, uncertain=False,
                           reviewed_at=time.strftime("%Y-%m-%dT%H:%M:%S"))
                note = "accepted as human-verified positive"
            elif action in ("wrong_label", "no_device"):
                hit = next((i for i in _pending(pdata)
                            if i.get("instance_id") == instance_id), None)
                if hit is None:
                    raise ValueError(f"no pending proposal {instance_id!r}")
                pdata["instances"] = [i for i in pdata["instances"]
                                      if i.get("instance_id") != instance_id]
                rej = list(pdata.get("rejected_proposals") or [])
                hit.update(review_status="rejected", review_source="human",
                           verified_ground_truth=False, uncertain=False,
                           reject_reason=action,
                           reviewed_at=time.strftime("%Y-%m-%dT%H:%M:%S"))
                if body.get("family"):
                    hit["suggested_family"] = body["family"]
                if body.get("variant"):
                    hit["suggested_variant"] = body["variant"]
                rej.append(hit)
                pdata["rejected_proposals"] = rej
                note = f"rejected as {action}"
            elif action == "blank":
                n = 0
                rej = list(pdata.get("rejected_proposals") or [])
                for i in _pending(pdata):
                    i.update(review_status="rejected", review_source="human",
                             verified_ground_truth=False, uncertain=False,
                             reject_reason="no_device",
                             reviewed_at=time.strftime("%Y-%m-%dT%H:%M:%S"))
                    rej.append(i)
                    n += 1
                pdata["instances"] = [i for i in pdata.get("instances") or []
                                      if i.get("review_source") != MODEL_SOURCE
                                      or i.get("review_status") != PENDING]
                pdata["rejected_proposals"] = rej
                pdata["verified_no_symbols"] = True
                pdata["annotation_completeness_verified"] = True
                note = f"page marked blank; {n} proposals rejected as no_device"
            else:
                raise ValueError(f"unknown action {action!r}")

            pages[page] = pdata
            _save_json(_labels_path(pdir), {"pages": {str(k): v for k, v in pages.items()},
                                           "document": _load_json(pdir / "document.json").get("document", {})})
            remaining = len(_pending(pdata))
            self._json(200, {"ok": True, "note": note, "remaining": remaining})
        except (ValueError, KeyError, FileNotFoundError, RuntimeError) as exc:
            self._json(409, {"error": str(exc)})

    def _start_scan(self) -> dict:
        script = Path(__file__).resolve().parent.parent / "scripts_prelabel_batch.py"
        store = self.data_root / "1_blueprints"
        cmd = [sys.executable, str(script),
               "--store", str(store),
               "--data-root", str(self.data_root),
               "--weights", str(self.server.weights),
               "--model-tag", "prelabel_v10_r1",
               "--out", str(self.proposals_root)]
        log = self.proposals_root / "prelabel_scan.log"
        log.parent.mkdir(parents=True, exist_ok=True)
        lf = open(log, "ab")
        proc = subprocess.Popen(cmd, stdout=lf, stderr=subprocess.STDOUT,
                                start_new_session=True)
        return {"ok": True, "pid": proc.pid, "log": str(log)}

    def log_message(self, fmt: str, *args) -> None:
        pass


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--proposals-dir", type=Path, required=True,
                   help="separate proposal store root (NOT the training label store)")
    p.add_argument("--data-root", type=Path, required=True,
                   help="blueprints_and_libraries root (locates each PDF)")
    p.add_argument("--host", default="0.0.0.0")
    p.add_argument("--port", type=int, default=8766)
    p.add_argument("--weights", type=Path, required=True,
                   help="the detector checkpoint the pre-labeller scans with")
    args = p.parse_args(argv)

    proot = args.proposals_dir.expanduser().resolve()
    data_root = args.data_root.expanduser().resolve()
    proot.mkdir(parents=True, exist_ok=True)

    class S(ThreadingHTTPServer):
        daemon_threads = True

    server = S((args.host, args.port), Handler)
    server.proposals_root = proot
    server.data_root = data_root
    server.weights = args.weights.resolve() if args.weights else None
    print(f"model proposal review: http://{args.host}:{args.port}/  proposals={proot}",
          flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
