"""Standalone review server for model proposals — shows nothing else.

Separate from ``annotator.web`` on purpose: this UI shows only the boxes the
detector proposed (``review_source == "model"``), so grading is about the
model's output and not about the human labels around it.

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

Hosted on the training box (the GPU) and reached over Netbird, so
``--host 0.0.0.0`` is the default; the Host-header guard is the same one the
main labeller uses (loopback, private, or one of this machine's own addresses).
"""
from __future__ import annotations

import argparse
import fcntl
import ipaddress
import json
import re
import socket
import struct
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from annotator import document_labels, label_store

SIOCGIFADDR = 0x8915
_INTERFACE_IPS_TTL = 5.0
_interface_ip_cache: tuple[float, frozenset[str]] = (0.0, frozenset())

MODEL_SOURCE = "model"
PENDING = "unreviewed"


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
    """One label-store document folder and its labels file."""

    def __init__(self, folder: Path) -> None:
        self.folder = folder
        meta = json.loads((folder / "document.json").read_text(encoding="utf-8"))
        self.name = folder.name
        pdf = meta.get("document", {}).get("file") or meta.get("file") or ""
        self.pdf_name = Path(pdf).name if pdf else folder.name
        self.prefix = meta.get("json_prefix") or folder.name

    def page_entry(self, page: int) -> tuple[dict | None, str | None]:
        entry, revision = document_labels.get_page(self.folder, self.prefix, page)
        if entry is None:
            labels = self.folder / f"{self.prefix}_labels.json"
            if labels.is_file():
                raw = json.loads(labels.read_text(encoding="utf-8"))
                entry = (raw.get("pages") or {}).get(str(page))
        return entry, revision

    def pending_model_boxes(self, page: int) -> list[dict]:
        entry, _ = self.page_entry(page)
        if not entry:
            return []
        return [i for i in (entry.get("instances") or [])
                if i.get("review_source") == MODEL_SOURCE
                and i.get("review_status") == PENDING]

    def image_path(self, page: int) -> Path | None:
        entry, _ = self.page_entry(page)
        name = (entry or {}).get("image_path")
        return (self.folder / name) if name else None

    def page_count(self) -> int:
        raw = self.folder / f"{self.prefix}_labels.json"
        if raw.is_file():
            data = json.loads(raw.read_text(encoding="utf-8"))
            return len(data.get("pages") or {})
        meta = json.loads((folder_meta(self.folder)).read_text(encoding="utf-8")) \
            if folder_meta(self.folder).is_file() else {}
        return int((meta.get("document") or {}).get("page_count") or 0)


def folder_meta(folder: Path) -> Path:
    return folder / "document.json"


def iter_docs(store: Path) -> list[Doc]:
    docs: list[Doc] = []
    for doc in label_store.iter_documents(store, skip_missing=True):
        try:
            docs.append(Doc(doc.folder))
        except Exception:
            continue
    return docs


def pending_by_doc(docs: list[Doc]) -> dict[str, int]:
    counts: dict[str, int] = {}
    for doc in docs:
        raw = doc.folder / f"{doc.prefix}_labels.json"
        if not raw.is_file():
            continue
        data = json.loads(raw.read_text(encoding="utf-8"))
        n = 0
        for entry in (data.get("pages") or {}).values():
            for inst in (entry.get("instances") or []):
                if (inst.get("review_source") == MODEL_SOURCE
                        and inst.get("review_status") == PENDING):
                    n += 1
        counts[doc.name] = n
    return counts


def apply_action(doc: Doc, page: int, action: str, instance_id: str | None = None,
                 family: str | None = None, variant: str | None = None) -> dict:
    """Accept / reject (wrong label or no device) one pending model proposal."""
    entry, revision = doc.page_entry(page)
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
    stored, _ = document_labels.get_page(doc.folder, doc.prefix, page)
    merged = dict(stored or {}, **{k: entry[k] for k in ("instances", "rejected_proposals")})
    document_labels.write_page(doc.folder, doc.prefix, page, merged,
                               expected_revision=revision)
    return {"ok": True, "note": note, "remaining": len([
        i for i in instances
        if i.get("review_source") == MODEL_SOURCE and i.get("review_status") == PENDING])}


def mark_blank(doc: Doc, page: int) -> dict:
    """The page has no devices: reject every pending proposal as no_device
    and attest the page verified-empty (the strongest negative)."""
    entry, revision = doc.page_entry(page)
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
    stored, _ = document_labels.get_page(doc.folder, doc.prefix, page)
    merged = dict(stored or {}, **{k: entry[k] for k in
                                   ("instances", "rejected_proposals",
                                    "verified_no_symbols",
                                    "annotation_completeness_verified")})
    document_labels.write_page(doc.folder, doc.prefix, page, merged,
                               expected_revision=revision)
    return {"ok": True, "note": f"page marked blank; {n} proposals rejected as no_device",
            "remaining": 0}


# ------------------------------------------------------------------ web server
UI = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Model proposal review</title>
<style>
 body{font-family:system-ui,sans-serif;margin:0;background:#111;color:#eee}
 header{display:flex;gap:12px;align-items:center;padding:8px 14px;background:#1b1b1b;position:sticky;top:0}
 select,input,button{font-size:14px;padding:6px 10px;border-radius:6px;border:1px solid #444;background:#2a2a2a;color:#eee}
 button{cursor:pointer} button:hover{background:#3a3a3a}
 #bar{margin-left:auto;display:flex;gap:8px;align-items:center}
 #stage{position:relative;display:inline-block} #stage img{display:block;max-width:100%}
 canvas{position:absolute;inset:0;width:100%;height:100%}
 #wrap{padding:10px;text-align:center}
 #status{padding:8px 14px;color:#9f9;min-height:20px}
 .acc{background:#1c4d1c}.wl{background:#5a4a1c}.nd{background:#5a1c1c}.blk{background:#333}
 table{border-collapse:collapse} td,th{padding:4px 10px;border-bottom:1px solid #333;text-align:left}
 a{color:#8cf}
</style></head><body>
<header>
 <label>Document <select id="doc"></select></label>
 <button id="prev">&#8592; Prev</button><span id="pageno"></span><button id="next">Next &#8594;</button>
 <button id="nextPending">Review &#8250; pending</button>
 <span id="bar"><span id="pending"></span></span>
</header>
<div id="status"></div>
<div id="wrap"><div id="stage"><img id="pageimg"><canvas id="cv"></canvas></div></div>
<div style="padding:8px 14px">
 <button class="acc" data-act="accept">A accept</button>
 <button class="wl" data-act="wrong_label">W reject: wrong label</button>
 <button class="nd" data-act="no_device">N reject: no device</button>
 <button class="blk" data-act="blank">K mark page blank (no devices)</button>
 <span id="boxinfo"></span>
</div>
<script src="/ui.js"></script></body></html>"""

UI_JS = r"""let docs=[], doc=null, page=1, boxes=[], sel=-1, imgW=1, imgH=1;
const $=id=>document.getElementById(id);
function api(path, body){return fetch(path, body?{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)}:path).then(r=>{if(!r.ok)return r.json().then(e=>Promise.reject(e.error||r.status));return r.json()})}
function status(s){$('status').textContent=s}
async function loadDocs(){
  docs=await api('/docs'); const sel=$('doc'); sel.innerHTML='';
  for(const d of docs.filter(d=>d.pending>0).concat(docs.filter(d=>!d.pending))){
    const o=document.createElement('option'); o.value=d.name;
    o.textContent=`${d.name} (${d.pending} pending)`; sel.appendChild(o);
  }
}
async function loadPages(){ if(!doc)return;
  const pages=await api('/pages?d='+encodeURIComponent(doc));
  return pages;
}
async function show(d, p){
  doc=d||doc; page=p||page;
  const data=await api('/page?d='+encodeURIComponent(doc)+'&p='+page);
  boxes=data.boxes||[]; sel=-1;
  $('pageimg').src='/img?d='+encodeURIComponent(doc)+'&p='+page+'&t='+Date.now();
  $('pageimg').onload=()=>{const c=$('cv');imgW=$('pageimg').naturalWidth;imgH=$('pageimg').naturalHeight;
    c.width=imgW;c.height=imgH;draw();};
  $('pageno').textContent=`${doc} page ${page}`;
  $('pending').textContent=boxes.length+' pending';
  status('');
}
function draw(){const c=$('cv'),g=c.getContext('2d');g.clearRect(0,0,c.width,c.height);
 boxes.forEach((b,i)=>{const [x0,y0,x1,y1]=b.bbox;const s=i===sel;
  g.strokeStyle=s?'#ff4444':(b.conf>=0.5?'#22cc44':'#ff8800');g.lineWidth=s?6:3;
  g.strokeRect(x0,y0,x1-x0,y1-y0);
  g.fillStyle=s?'#ff4444':(b.conf>=0.5?'#22cc44':'#ff8800');
  g.font=`${Math.max(14,c.width/90)}px sans-serif`;
  g.fillText(`${b.family}.${b.variant} ${b.conf.toFixed(2)}`,x0,Math.max(18,y0-6));});}
$('cv').addEventListener('click',e=>{const r=$('cv').getBoundingClientRect();
 const x=(e.clientX-r.left)*imgW/r.width, y=(e.clientY-r.top)*imgH/r.height;
 sel=boxes.findIndex(b=>x>=b.bbox[0]-4&&x<=b.bbox[2]+4&&y>=b.bbox[1]-4&&y<=b.bbox[3]+4);
 $('boxinfo').textContent=sel>=0?('selected: '+boxes[sel].family+'.'+boxes[sel].variant+' @ '+boxes[sel].conf.toFixed(2)):'';
 draw();});
async function act(action,extra){ if(sel<0){status('select a box first (click it)');return;}
 const b=boxes[sel];
 const res=await api('/act',Object.assign({d:doc,page:page,action:action,instance_id:b.instance_id},extra||{}));
 status(res.note); boxes.splice(sel,1); sel=-1; $('pending').textContent=boxes.length+' pending'; draw();
 $('boxinfo').textContent='';
}
document.querySelectorAll('[data-act]').forEach(b=>b.addEventListener('click',()=>{
 const a=b.dataset.act;
 if(a==='blank'){ if(!confirm('Mark this page as having NO devices? Every pending proposal is rejected as no-device.'))return;
   api('/blank',{d:doc,page:page}).then(r=>{status(r.note);boxes=[];$('pending').textContent='0 pending';}); return;}
 if(a==='wrong_label'){ const c=prompt('Correct class (family.variant, blank = keep box as class-negative):');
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
});
$('prev').addEventListener('click',()=>{page=Math.max(1,page-1);show();});
$('next').addEventListener('click',()=>{page=page+1;show();});
$('nextPending').addEventListener('click',async()=>{
 const counts=await api('/docs'); const d=counts.find(x=>x.pending>0);
 if(!d){status('no pending proposals anywhere');return;}
 $('doc').value=d.name; page=1; show(d.name, 1);
});
$('doc').addEventListener('change',()=>{page=1;show($('doc').value,1);});
loadDocs().then(()=>{ if(docs.length){doc=docs.find(x=>x.pending>0)?.name||docs[0].name; show(doc,1);} });
"""


class Handler(BaseHTTPRequestHandler):
    server_version = "ModelReview/1.0"
    store: Path = Path(".")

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

    def do_GET(self) -> None:
        if not self._trusted_host():
            self._json(403, {"error": "trusted host header required"})
            return
        url = urlsplit(self.path)
        q = {k: v[0] for k, v in parse_qs(url.query).items()}
        docs = iter_docs(self.server.store)
        try:
            if url.path == "/":
                self._send(200, UI.encode(), "text/html; charset=utf-8")
            elif url.path == "/ui.js":
                self._send(200, UI_JS.encode(), "text/javascript")
            elif url.path == "/docs":
                counts = pending_by_doc(docs)
                self._json(200, [{"name": n, "pending": c} for n, c in
                                 sorted(counts.items(), key=lambda kv: (-kv[1], kv[0]))])
            elif url.path == "/pages":
                doc = self._doc(docs, q.get("d"))
                raw = doc.folder / f"{doc.prefix}_labels.json"
                data = json.loads(raw.read_text(encoding="utf-8")) if raw.is_file() else {}
                out = []
                for pno, entry in sorted((data.get("pages") or {}).items(),
                                         key=lambda kv: int(kv[0])):
                    n = sum(1 for i in (entry.get("instances") or [])
                            if i.get("review_source") == MODEL_SOURCE
                            and i.get("review_status") == PENDING)
                    out.append({"page": int(pno), "pending": n,
                                "blank": entry.get("verified_no_symbols") is True})
                self._json(200, out)
            elif url.path == "/page":
                doc = self._doc(docs, q.get("d"))
                page = int(q.get("p") or 1)
                boxes = [{"instance_id": i["instance_id"],
                          "bbox": [float(v) for v in i["bbox_xyxy"]],
                          "family": i.get("symbol_family", "?"),
                          "variant": i.get("symbol_variant", ""),
                          "conf": float(i.get("model_confidence") or i.get("proposal_score") or 0)}
                         for i in doc.pending_model_boxes(page)]
                self._json(200, {"doc": doc.name, "page": page, "boxes": boxes})
            elif url.path == "/img":
                doc = self._doc(docs, q.get("d"))
                img = doc.image_path(int(q.get("p") or 1))
                if img is None or not img.is_file():
                    self._json(404, {"error": "page image not rendered"})
                    return
                self._send(200, img.read_bytes(), "image/png")
            elif url.path == "/next":
                for doc in docs:
                    raw = doc.folder / f"{doc.prefix}_labels.json"
                    if not raw.is_file():
                        continue
                    data = json.loads(raw.read_text(encoding="utf-8"))
                    for pno, entry in sorted((data.get("pages") or {}).items(),
                                             key=lambda kv: int(kv[0])):
                        if any(i.get("review_source") == MODEL_SOURCE
                               and i.get("review_status") == PENDING
                               for i in (entry.get("instances") or [])):
                            self._json(200, {"d": doc.name, "page": int(pno)})
                            return
                self._json(200, {"d": None, "page": None})
            else:
                self._json(404, {"error": "unknown endpoint"})
        except (ValueError, KeyError, FileNotFoundError) as exc:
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
        docs = iter_docs(self.server.store)
        try:
            if self.path == "/act":
                doc = self._doc(docs, body.get("d"))
                self._json(200, apply_action(doc, int(body["page"]), body["action"],
                                             body.get("instance_id"),
                                             body.get("family"), body.get("variant")))
            elif self.path == "/blank":
                doc = self._doc(docs, body.get("d"))
                self._json(200, mark_blank(doc, int(body["page"])))
            else:
                self._json(404, {"error": "unknown endpoint"})
        except (ValueError, KeyError, FileNotFoundError) as exc:
            self._json(409, {"error": str(exc)})

    def _doc(self, docs: list[Doc], name: str | None) -> Doc:
        if not name:
            raise ValueError("missing document")
        for doc in docs:
            if doc.name == name:
                return doc
        raise ValueError(f"unknown document {name!r}")

    def log_message(self, fmt: str, *args) -> None:  # keep the console quiet
        pass


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--store", type=Path, required=True,
                   help="label-store root whose devices/ folders hold the proposals")
    p.add_argument("--host", default="0.0.0.0")
    p.add_argument("--port", type=int, default=8766)
    args = p.parse_args(argv)

    store = args.store.expanduser().resolve()
    if not store.is_dir():
        raise SystemExit(f"label store not found: {store}")

    class S(ThreadingHTTPServer):
        daemon_threads = True

    server = S((args.host, args.port), Handler)
    server.store = store
    print(f"model proposal review: http://{args.host}:{args.port}/  store={store}",
          flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
