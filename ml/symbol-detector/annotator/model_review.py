"""Standalone review server for model proposals — shows nothing else.

Separate from ``annotator.web`` on purpose: this UI shows the full PDF with
only the boxes the detector proposed (``review_source == "model"``, still
unreviewed), so grading is about the model's output and not about the human
labels around it.

It reads and writes a SEPARATE proposal store (``--proposals-dir``), never the
training label store: the pre-labelling scan (scripts_prelabel_batch.py) writes
its proposals there, grading decisions are recorded there, and nothing flows
into training until reviewed pages are explicitly exported.

Pages are rendered straight from the PDF at any zoom (cached), so every
document of the proposals store is reviewable — labelled or not.

Actions per proposal and what they mean for training:

* **accept** — the box is a real, correctly labelled device: it becomes a
  human-verified positive (stored in the proposals store).
* **reject wrong label** — a device IS at that spot but the class is wrong:
  ``reject_reason="wrong_label"`` (a class-negative example).
* **reject no device** — there is nothing at that spot:
  ``reject_reason="no_device"`` (a location negative).
* **mark page blank** — every pending proposal on the page is rejected as
  ``no_device`` and the page is attested ``verified_no_symbols``.
* **resize** — right device, wrong box size: the human drags a corrected
  rectangle; the proposal's geometry is replaced (``geometry_source=human``)
  and it stays pending until accepted.
"""
from __future__ import annotations

import argparse
import fcntl
import ipaddress
import io
import json
import os
import socket
import struct
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import fitz

from blueprint_symbols import shape_priors as shape_priors_mod
from blueprint_symbols.label_schema import CLASS_DEVICE

SIOCGIFADDR = 0x8915
_INTERFACE_IPS_TTL = 5.0
_interface_ip_cache: tuple[float, frozenset[str]] = (0.0, frozenset())

MODEL_SOURCE = "model"
PENDING = "unreviewed"
BASE_DPI = 150
SHAPE_FLAG_DEVIATION = 0.22      # |log aspect deviation| that counts as off-shape


def _shape_note(shape_priors: dict | None, family: str, variant: str, bbox) -> str | None:
    """A short off-shape warning for a proposal, e.g. '1.3:1, ideal 2.0:1'."""
    if not shape_priors:
        return None
    try:
        ideal = shape_priors_mod.ideal_aspect(
            shape_priors_mod.class_name(str(family), str(variant)), shape_priors)
        dev = shape_priors_mod.shape_deviation(bbox, ideal) if ideal else None
    except (TypeError, ValueError):
        return None
    if dev is None or abs(dev) <= SHAPE_FLAG_DEVIATION:
        return None
    observed = shape_priors_mod.aspect_of(bbox)
    return f"{observed:.2f}:1 vs ideal {ideal:.2f}:1"


def _shape_ideal(shape_priors: dict | None, family, variant):
    """The ideal aspect for a class, for snap-to-ideal while dragging."""
    if not shape_priors:
        return None
    try:
        ideal = shape_priors_mod.ideal_aspect(
            shape_priors_mod.class_name(str(family), str(variant)), shape_priors)
    except (TypeError, ValueError):
        return None
    return round(float(ideal), 4) if ideal else None
RENDER_CACHE = Path("/tmp/model_review_cache")
RENDER_CACHE_MAX = 400

_PREFETCH_LOCK = threading.Lock()
_PREFETCH_STATE = {"running": False}


def _prefetch_targets(proposals_root: Path, pdir: Path, page: int,
                      data_root: Path) -> list[tuple[Path, int]]:
    """The pages to warm: the next ones with a pending proposal in this
    document, then the first device page of the next document with pending
    proposals (the review dropdown order)."""
    targets: list[tuple[Path, int]] = []
    pages = _pages(pdir)
    targets.extend((pdir, p) for p in sorted(pages) if p > page and _pending(pages[p]))
    docs = sorted(d for d in proposals_root.iterdir()
                  if d.is_dir() and (d / "document.json").is_file())
    names = [d.name for d in docs]
    if pdir.name in names:
        for other in docs[names.index(pdir.name) + 1:]:
            opages = _pages(other)
            first = [p for p in sorted(opages) if _pending(opages[p])]
            if first:
                targets.append((other, first[0]))
                break
    return targets


def _warm_page(pdir: Path, page: int, data_root: Path) -> None:
    """Render one page into the disk cache (ignores failures)."""
    try:
        pdf = _pdf_for(pdir, data_root)
        if pdf is not None and page >= 1:
            _page_image(pdir.name, pdf, page, 1.0)
    except Exception:
        pass


def _page_image(name: str, pdf: Path, page: int, zoom: float) -> tuple[bytes, str]:
    """The page raster as JPEG (disk-cached, ETagged for the browser).

    Blueprints are big: a PNG of a 150-dpi scan is megabytes, JPEG keeps the
    review snappy. The ETag is the cache file's size-mtime, so an unchanged
    page is a 304 and a repeat view is a browser-cache hit.
    """
    RENDER_CACHE.mkdir(parents=True, exist_ok=True)
    cache = RENDER_CACHE / f"{name}_p{page:04d}_z{int(zoom * 100):03d}.jpg"
    if not cache.is_file():
        pix = fitz.open(pdf)[page - 1].get_pixmap(dpi=int(BASE_DPI * zoom))
        try:
            data = pix.tobytes("jpeg")
        except Exception:
            from PIL import Image

            img = Image.open(io.BytesIO(pix.tobytes("png")))
            buf = io.BytesIO()
            img.convert("RGB").save(buf, "JPEG", quality=85)
            data = buf.getvalue()
        tmp = cache.with_name(f".{cache.name}.{os.getpid()}.{threading.get_ident()}.tmp")
        tmp.write_bytes(data)
        tmp.replace(cache)
        files = sorted(RENDER_CACHE.glob("*.jpg"), key=lambda p: p.stat().st_mtime)
        for old in files[:max(0, len(files) - RENDER_CACHE_MAX)]:
            old.unlink(missing_ok=True)
    st = cache.stat()
    return cache.read_bytes(), f'W/"{st.st_size:x}-{st.st_mtime_ns:x}"'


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


# ------------------------------------------------------------------ proposals store
def _load_json(path: Path) -> dict:
    if path.is_file():
        try:
            return json.loads(path.read_text(encoding="utf-8"))
        except ValueError:
            return {}
    return {}


def _save_json(path: Path, data: dict) -> None:
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, indent=2, default=str), encoding="utf-8")
    tmp.replace(path)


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


def _pdf_for(pdir: Path, data_root: Path) -> Path | None:
    meta = _load_json(pdir / "document.json")
    doc = meta.get("document") or {}
    pdf = doc.get("path") or meta.get("file") or meta.get("source") or ""
    if pdf and Path(pdf).is_file():
        return Path(pdf)
    name = Path(pdf).name if pdf else ""
    for p in data_root.glob("1_blueprints/*.pdf"):
        if p.name == name:
            return p
    return None


def _pid_alive(pid) -> bool:
    try:
        os.kill(int(pid), 0)
        return True
    except (ValueError, TypeError, ProcessLookupError, PermissionError):
        return False


def _is_scan_pid(pid) -> bool:
    try:
        raw = Path(f"/proc/{int(pid)}/cmdline").read_bytes().split(b"\0")
    except (OSError, ValueError):
        return False
    return any(b"scripts_prelabel_batch" in part for part in raw)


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
 .acc{background:#1c4d1c}.wl{background:#5a4a1c}.nd{background:#5a1c1c}.blk{background:#333}.shp{background:#4a3418}
 #main{display:flex;height:calc(100vh - 46px)}
 #side{width:170px;background:#1b1b1b;overflow-y:auto;padding:6px;font-size:11px}
 @media (max-width: 1100px){ #side{width:110px;font-size:10px;padding:4px} }
 @media (max-width: 700px){ #side{width:76px;font-size:9px;padding:3px} }
 #side .prop{padding:3px 4px;border-bottom:1px solid #333;cursor:pointer;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
 #side .prop.sel{background:#444}
 #side .prop .cls{color:#8cf}
 #side .prop .conf{float:right}
 #stage{flex:1;overflow:auto;position:relative;text-align:center;overflow-anchor:none}
 #stack{position:relative;display:inline-block}
 #stack img{display:block}
 canvas{position:absolute;inset:0;width:100%;height:100%;cursor:crosshair}
 #status{position:fixed;bottom:0;left:0;right:0;background:#1b1b1b;padding:6px 14px;color:#9f9;min-height:18px;font-size:13px}
 #picker{display:none;position:fixed;top:46px;left:180px;right:20px;bottom:30px;background:#1b1b1be8;
  border:1px solid #555;border-radius:10px;z-index:20;padding:10px;overflow:auto}
 #picker.on{display:block}
 #picker .pk-head{display:flex;justify-content:space-between;align-items:center;margin-bottom:8px}
 #picker .pk-fam{display:inline-block;margin:3px;padding:5px 10px;border-radius:6px;background:#2a2a2a;
  border:1px solid #444;cursor:pointer}
 #picker .pk-fam:hover{background:#3a3a3a}
 #picker .pk-fam.sel{outline:2px solid #8cf}
 #picker .pk-var{display:inline-block;margin:3px;padding:5px 10px;border-radius:6px;background:#23303a;
  border:1px solid #356;cursor:pointer;color:#cfe}
 #picker .pk-var:hover{background:#2f4a5e}
 #picker .pk-foot{position:sticky;bottom:0;padding-top:8px}
</style></head><body>
<header>
 <label>Doc <select id="doc"></select></label>
 <button id="prev">&#8592;</button><input id="pg" style="width:52px"><span id="pc"></span><button id="next">&#8594;</button>
 <button id="zout">-</button><span id="zoomv">1.0x</span><button id="zin">+</button><button id="zfit">fit</button>
 <span style="flex:1"></span>
 <button data-act="accept" class="acc" title="real device, correct class">Accept (A)</button>
 <button data-act="wrong_label" class="wl" title="a device is there but the class is wrong">Wrong label (W)</button>
 <button data-act="no_device" class="nd" title="nothing at this spot">No device (N)</button>
 <button data-act="blank" class="blk" title="this page has no devices at all">Page blank (K)</button>
 <button data-act="flag" class="flg" title="flag this page for a full labelling pass">Flag page (F)</button>
 <button data-act="shape" class="shp" title="edit the selected box's corners: right device, wrong box shape">Wrong shape (E)</button>
 <button id="nextdev" title="jump to the next pending proposal — next box, next page with proposals, or next document">Next device (J)</button>
 <button id="labels" title="show/hide the box labels; the selected box always keeps its label">Labels (L)</button>
 <span id="pending"></span>
 <button id="scan" title="Run one GPU batch: the next 16 unscanned PDFs">Scan 16 more</button>
</header>
<div id="main">
 <div id="side"><b>Model proposals on this page</b><div id="list"></div></div>
 <div id="stage"><div id="stack"><img id="pageimg"><canvas id="cv"></canvas></div></div>
</div>
<div id="status">drag the sheet to pan &middot; click a box to select &middot; E wrong shape: drag its corners &middot; Enter commits (snapped to the ideal) &middot; Esc cancels &middot; A accept &middot; W wrong label &middot; N no device &middot; K page blank &middot; F flag page &middot; J next device &middot; L labels</div>
<div id="picker"><div class="pk-head"><span id="pk-title">Pick the correct device type</span>
 <button id="pk-close">&#10005;</button></div>
 <div id="pk-families"></div>
 <div id="pk-variants"></div>
 <div class="pk-foot"><button id="pk-none">no suggestion (class negative only)</button></div>
</div>
<script src="/ui.js"></script></body></html>"""

UI_JS = r"""let docs=[], doc=null, pageCount=1, page=1, zoom=1.0, boxes=[], sel=-1,
    imgW=1, imgH=1, dimW=0, dimH=0;
const $=id=>document.getElementById(id);
function api(path, body){return fetch(path, body?{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)}:undefined)
 .then(r=>{if(!r.ok)return r.json().then(e=>Promise.reject(new Error(e.error||r.status)));return r.json()})}
function status(s){$('status').textContent=s}
function scaleF(){ return (dimW>0 && imgW>0) ? imgW/dimW : 1; }
function sbox(b){ return b.bbox.map(v=>v*scaleF()); }
async function loadDocs(){
  docs=await api('/docs');
  const sel=$('doc'); sel.innerHTML='';
  for(const d of [...docs.filter(x=>x.pending>0), ...docs.filter(x=>!x.pending)]){
    const o=document.createElement('option'); o.value=d.name;
    o.textContent=`${d.pdf_name} (${d.pending})`; sel.appendChild(o);
  }
}
function viewKeep(){
  const stage=$('stage'), stack=$('stack');
  return {sl: stage.scrollLeft, st: stage.scrollTop,
          w: stack.offsetWidth||1, h: stack.offsetHeight||1};
}
function restoreView(k){
  if(!k) return;
  const stage=$('stage'), stack=$('stack');
  stage.scrollLeft = k.sl * (stack.offsetWidth||1) / k.w;
  stage.scrollTop  = k.st * (stack.offsetHeight||1) / k.h;
}
function centerOnBox(b, select){
  const stage=$('stage'), stack=$('stack'), c=$('cv');
  const k=stack.getBoundingClientRect(), s=stage.getBoundingClientRect();
  const px=c.getBoundingClientRect().width/(c.width||1);
  const [x0,y0,x1,y1]=sbox(b);
  const cx=k.left + (x0+(x1-x0)/2)*px, cy=k.top + (y0+(y1-y0)/2)*px;
  stage.scrollBy({left: cx-(s.left+s.width/2), top: cy-(s.top+s.height/2)});
  if(select){ sel=boxes.indexOf(b); draw(); renderList(); }
}
async function show(d, p, opts){
  opts=opts||{};
  if(d!==undefined&&d!==null)doc=d; if(p)page=p;
  const keep=opts.focusFirst ? null : viewKeep();
  const meta=await api('/page?d='+encodeURIComponent(doc)+'&p='+page+'&zoom='+zoom);
  pageCount=meta.page_count||1; boxes=meta.boxes||[]; dimW=meta.image_width||0; dimH=meta.image_height||0; sel=-1;
  $('pg').value=page; $('pc').textContent='/ '+pageCount;
  $('pending').textContent=boxes.length+' pending';
  const img=$('pageimg');
  img.onload=()=>{imgW=img.naturalWidth; imgH=img.naturalHeight;
    const c=$('cv'); c.width=imgW; c.height=imgH; draw(); renderList();
    if(opts.focusFirst && boxes.length){ sel=0; draw(); renderList(); centerOnBox(boxes[0]); }
    else restoreView(keep);
  };
  img.src='/render?d='+encodeURIComponent(doc)+'&p='+page+'&z='+zoom;
  if(img.complete) img.onload();
  // warm the next device page (this doc) and the next document's first one
  fetch('/prefetch?d='+encodeURIComponent(doc)+'&p='+page).catch(()=>{});
}
let showLabels = localStorage.getItem('bps_boxlabels') === '1';
function draw(){const c=$('cv'),g=c.getContext('2d');g.clearRect(0,0,c.width,c.height);
 boxes.forEach((b,i)=>{const [x0,y0,x1,y1]=sbox(b);const s=i===sel;
  g.strokeStyle=s?'#ff3b3b':(b.conf>=0.5?'#22cc44':'#ff8800');g.lineWidth=s?6:3;
  g.strokeRect(x0,y0,x1-x0,y1-y0);
  if(showLabels||s){
   g.fillStyle=s?'#ff3b3b':(b.conf>=0.5?'#22cc44':'#ff8800');
   g.font=`${Math.max(11,Math.round(c.width/160))}px sans-serif`;
   g.fillText(`${b.family}.${b.variant} ${b.conf.toFixed(2)}`,x0,Math.max(14,y0-6));
   if(b.shape){g.fillStyle='#ffd24d';
    g.fillText(b.shape,x0,Math.max(14,y0-6)+Math.max(13,Math.round(c.width/160)));}
  }});
 if(edit){                        // shape-edit mode: dashed box + corner handles
  const g2=c.getContext('2d');
  const [x0,y0,x1,y1]=sbox(edit.box);
  g2.strokeStyle='#ff9a3b';g2.lineWidth=3;g2.setLineDash([8,5]);
  g2.strokeRect(x0,y0,x1-x0,y1-y0);g2.setLineDash([]);
  const r=9*scaleF();
  for(const h of handlePoint(edit.box)){
    g2.fillStyle='#ff9a3b';g2.fillRect(h.x-r,h.y-r,2*r,2*r);
    g2.strokeStyle='#000';g2.lineWidth=2;g2.strokeRect(h.x-r,h.y-r,2*r,2*r);
  }
  if(edit.box.ideal){            // the shape-correct guide
   const inv=1/scaleF();
   const sn=snapStore(edit.box.bbox.map(v=>v*inv),edit.box.ideal);
   g2.strokeStyle='#6f6';g2.lineWidth=2;g2.setLineDash([4,4]);
   g2.strokeRect(sn[0]*scaleF(),sn[1]*scaleF(),(sn[2]-sn[0])*scaleF(),(sn[3]-sn[1])*scaleF());
   g2.setLineDash([]);
  }
 }
}
function toggleLabels(){
 showLabels=!showLabels; localStorage.setItem('bps_boxlabels', showLabels?'1':'0');
 $('labels').classList.toggle('on', showLabels); draw();
 status(showLabels?'labels shown':'labels hidden (the selected box keeps its label)');
}
function renderList(){const l=$('list');
 l.innerHTML=boxes.length?'':'<i>no pending proposals on this page</i>';
 boxes.forEach((b,i)=>{const tr=document.createElement('div');
  tr.className='prop'+(i===sel?' sel':'');
  tr.innerHTML=`<span class="cls">${b.family}.${b.variant}</span><span class="conf">${b.conf.toFixed(2)}</span>`
    + (b.shape?`<div style="color:#ffd24d">${b.shape}</div>`:'');
  tr.addEventListener('click',()=>{sel=i;draw();renderList();});
  l.appendChild(tr);});}
async function act(action,extra){ if(sel<0){status('select a box first (click it)');return;}
 const b=boxes[sel];
 const res=await api('/act',Object.assign({d:doc,page:page,action:action,instance_id:b.instance_id},extra||{}));
 status(res.note||res.error||('failed: '+action));
 if(res.note){ boxes.splice(sel,1); sel=-1;
  $('pending').textContent=boxes.length+' pending'; draw(); renderList(); }
}
document.querySelectorAll('[data-act]').forEach(b=>b.addEventListener('click',()=>{
 const a=b.dataset.act;
 if(a==='blank'){ if(!confirm('Mark this page as having NO devices? Every pending proposal is rejected as no-device.'))return;
   api('/act',{d:doc,page:page,action:'blank'}).then(r=>{status(r.note||r.error);show(doc,page);}); return;}
 if(a==='flag'){ api('/act',{d:doc,page:page,action:'flag'}).then(r=>{
     status(r.note||r.error); if(r.note)loadDocs().then(()=>show(doc,page)); }); return;}
 if(a==='wrong_label'){ if(sel<0){status('select a proposal first (click it)');return;}
   openPicker(); return;}
 if(a==='shape'){ enterShapeEdit(); return;}
 act(a);
}));
// Wrong-label picker: the other labeler's device vocabulary, family by family
let catalog=null;
function openPicker(){
 if(!catalog){ api('/catalog').then(c=>{catalog=c;drawPicker();}).catch(e=>status(String(e.message||e))); }
 else drawPicker();
}
function drawPicker(){
 const fam=$('pk-families'); fam.innerHTML='';
 for(const f of Object.keys(catalog.families)){
  const b=document.createElement('button'); b.className='pk-fam'; b.textContent=f;
  b.addEventListener('click',()=>{ fam.querySelectorAll('.pk-fam').forEach(x=>x.classList.remove('sel'));
    b.classList.add('sel'); showVariants(f); });
  fam.appendChild(b);
 }
 $('pk-variants').innerHTML='<i style="color:#888">pick a family</i>';
 $('picker').classList.add('on');
}
function showVariants(family){
 const v=$('pk-variants'); v.innerHTML='';
 for(const variant of catalog.families[family]){
  const b=document.createElement('button'); b.className='pk-var'; b.textContent=variant;
  b.addEventListener('click',()=>{ $('picker').classList.remove('on');
    act('wrong_label',{family:family,variant:variant}); });
  v.appendChild(b);
 }
}
$('pk-close').addEventListener('click',()=>$('picker').classList.remove('on'));
$('pk-none').addEventListener('click',()=>{ $('picker').classList.remove('on');
 act('wrong_label',{family:null,variant:''}); });
function cvsPoint(e){
 const c=$('cv'),r=c.getBoundingClientRect();
 return {x:(e.clientX-r.left)*c.width/r.width, y:(e.clientY-r.top)*c.height/r.height};
}
function snapStore(store, ideal){     // centre+area kept, ratio set to the class ideal
 if(!ideal) return store;
 const w=store[2]-store[0], h=store[3]-store[1];
 const cx=(store[0]+store[2])/2, cy=(store[1]+store[3])/2;
 const nh=Math.sqrt(w*h/ideal), nw=nh*ideal;
 return [Math.round((cx-nw/2)*100)/100, Math.round((cy-nh/2)*100)/100,
         Math.round((cx+nw/2)*100)/100, Math.round((cy+nh/2)*100)/100];
}
function clickSelect(e){
 const p=cvsPoint(e); const tol=24*scaleF(); let best=-1, bd=tol*tol;
 boxes.forEach((b,i)=>{const [x0,y0,x1,y1]=sbox(b);
  const dx=Math.max(x0-p.x,0,p.x-x1), dy=Math.max(y0-p.y,0,p.y-y1);
  const d=dx*dx+dy*dy; if(d<bd){bd=d;best=i;}});
 if(edit){                       // shape-edit mode: a plain click picks another
   if(best<0)return;            // box (cancelling the edit) or does nothing
   cancelShapeEdit();
 }
 if(best>=0){sel=best; draw(); renderList();}
}
let drag=null, edit=null;
// drag = pan the sheet, or move a corner handle in shape-edit mode
function handlePoint(b){
 // the four corner handles of a box, in canvas px (hit-test radius 12)
 const s=scaleF(); const [x0,y0,x1,y1]=sbox(b);
 return [[x0,y0],[x1,y0],[x0,y1],[x1,y1]].map(([x,y])=>({x,y}));
}
function hitHandle(p){
 if(!edit)return -1;
 const r=14*scaleF();
 for(let i=0;i<4;i++){const h=handlePoint(edit.box)[i];
  if(Math.abs(p.x-h.x)<=r&&Math.abs(p.y-h.y)<=r)return i;}
 return -1;
}
function enterShapeEdit(){
 if(sel<0){status('select a proposal first (click it)');return;}
 const b=boxes[sel];
 edit={box:b, original:[...b.bbox]};
 drag=null;
 draw();
 status('shape edit: drag the corner handles - Enter commits (snapped to the ideal), Esc cancels');
}
function commitShapeEdit(){
 if(!edit)return;
 const b=edit.box;
 const store=snapStore([...b.bbox],b.ideal);
 b.bbox=store;
 const editBox=b;
 edit=null;
 api('/act',{d:doc,page:page,action:'resize',instance_id:editBox.instance_id,bbox:store})
  .then(r=>{ if(!r.note){status(r.error||'resize failed');draw();return null;}
    return api('/act',{d:doc,page:page,action:'accept',instance_id:editBox.instance_id}); })
  .then(r=>{ if(r&&r.note){
      boxes.splice(boxes.indexOf(editBox),1); sel=-1;
      $('pending').textContent=boxes.length+' pending';
      status('shape corrected and accepted: '+editBox.family+'.'+editBox.variant);
    } else if(r&&r.error){ status('resized but accept failed: '+r.error); }
    draw(); renderList(); })
  .catch(err=>status(String(err.message||err)));
}
function cancelShapeEdit(){
 if(!edit)return;
 edit.box.bbox=[...edit.original];
 edit=null; draw();
 status('shape edit cancelled');
}
$('cv').addEventListener('mousedown',e=>{
 if(e.button!==0)return;
 const stage=$('stage');
 if(edit){                        // shape-edit mode: handles or pan
  const h=hitHandle(cvsPoint(e));
  if(h>=0){ drag={kind:'handle',corner:h}; e.preventDefault(); return; }
 }
 drag={kind:'pan',x:e.clientX,y:e.clientY,sl:stage.scrollLeft,st:stage.scrollTop,moved:false};
 e.preventDefault();
});
window.addEventListener('mousemove',e=>{
 if(!drag)return;
 const c=$('cv');
 if(drag.kind==='pan'){
  const dx=e.clientX-drag.x, dy=e.clientY-drag.y;
  if(Math.abs(dx)+Math.abs(dy)>4)drag.moved=true;
  if(drag.moved){
    const stage=$('stage');
    stage.scrollLeft=drag.sl-dx; stage.scrollTop=drag.st-dy;
  }
  return;
 }
 // handle drag: move that corner of the box (store coords through the scale)
 const p=cvsPoint(e);
 const inv=1/scaleF();
 const b=edit.box;
 const x0=Math.min(b.bbox[0],b.bbox[2]), x1=Math.max(b.bbox[0],b.bbox[2]);
 const y0=Math.min(b.bbox[1],b.bbox[3]), y1=Math.max(b.bbox[1],b.bbox[3]);
 let nx0=x0,ny0=y0,nx1=x1,ny1=y1;
 if(drag.corner===0){nx0=p.x*inv;ny0=p.y*inv;}
 if(drag.corner===1){nx1=p.x*inv;ny0=p.y*inv;}
 if(drag.corner===2){nx0=p.x*inv;ny1=p.y*inv;}
 if(drag.corner===3){nx1=p.x*inv;ny1=p.y*inv;}
 if(nx1-nx0>2&&ny1-ny0>2) b.bbox=[Math.round(nx0*100)/100,Math.round(ny0*100)/100,
                                  Math.round(nx1*100)/100,Math.round(ny1*100)/100];
 draw();
});
window.addEventListener('mouseup',e=>{
 if(!drag)return;
 const d=drag; drag=null;
 if(d.kind==='pan'&&!d.moved)clickSelect(e);
 draw();
});
async function nextDevice(){
 if(boxes.length){
  const nxt=sel+1;          // sel=-1 -> first box; else the following one
  if(nxt<boxes.length){centerOnBox(boxes[nxt],true);return;}
 }
 try{
  const pages=await api('/pages?d='+encodeURIComponent(doc));
  const next=pages.filter(p=>p.pending>0&&p.page>page).map(p=>p.page);
  if(next.length){await show(doc,next[0],{focusFirst:true});return;}
 }catch(e){}
 const i=docs.map(x=>x.name).indexOf(doc);
 for(let k=1;k<=docs.length;k++){
  const cand=docs[(i+k)%docs.length];
  if(cand.pending>0){$('doc').value=cand.name;await openDoc(cand.name,cand.first_pending);return;}
 }
 status('no pending proposals left anywhere');
}
$('nextdev').addEventListener('click',()=>{nextDevice();});
$('labels').addEventListener('click',toggleLabels);
$('labels').classList.toggle('on', showLabels);
document.addEventListener('keydown',e=>{
 if(e.target.tagName==='INPUT'||e.target.tagName==='SELECT')return;
 const k=e.key.toLowerCase();
 if(k==='a')act('accept');
 else if(k==='w')document.querySelector('[data-act=wrong_label]').click();
 else if(k==='n')document.querySelector('[data-act=no_device]').click();
 else if(k==='k')document.querySelector('[data-act=blank]').click();
 else if(k==='j')nextDevice();
 else if(k==='l')toggleLabels();
 else if(k==='f')document.querySelector('[data-act=flag]').click();
 else if(k==='e')document.querySelector('[data-act=shape]').click();
 else if(k==='enter'&&edit)commitShapeEdit();
 else if(k==='escape'&&edit)cancelShapeEdit();
 else if(k==='arrowright'||k==='pagedown'){page=Math.min(pageCount,page+1);show();}
 else if(k==='arrowleft'||k==='pageup'){page=Math.max(1,page-1);show();}
});
$('prev').addEventListener('click',()=>{page=Math.max(1,page-1);show();});
$('next').addEventListener('click',()=>{page=Math.min(pageCount,page+1);show();});
$('pg').addEventListener('change',()=>{page=Math.max(1,Math.min(pageCount,parseInt($('pg').value)||1));show();});
$('zin').addEventListener('click',()=>{zoom=Math.min(4,zoom*1.25);zoomLabel();show();});
$('zout').addEventListener('click',()=>{zoom=Math.max(0.25,zoom/1.25);zoomLabel();show();});
$('zfit').addEventListener('click',()=>{zoom=1.0;zoomLabel();show();});
function zoomLabel(){$('zoomv').textContent=zoom.toFixed(2).replace(/0+$/,'').replace(/\.$/,'')+'x';}
$('doc').addEventListener('change',()=>{
  const d=docs.find(x=>x.name===$('doc').value);
  openDoc($('doc').value, d?d.first_pending:1);
});
$('scan').addEventListener('click',()=>{
 status('starting a scan batch on the GPU…');
 fetch('/scan').then(r=>r.json()).then(r=>{
   if(!r.ok){status(r.error||'could not start');return;}
   status('scan batch started (pid '+r.pid+')'); pollScan(); });
});
function pollScan(){ fetch('/scan_status').then(r=>r.json()).then(st=>{
  if(st.running){ $('scan').textContent='scanning…'; $('scan').classList.add('on');
    setTimeout(pollScan, 15000); }
  else { $('scan').textContent='Scan 16 more'; $('scan').classList.remove('on');
    if(st.last) status('last scan: '+JSON.stringify(st.last));
    loadDocs().then(()=>show(doc,page)); }
});}
pollScan();
function openDoc(name, firstPending){
  page=firstPending&&firstPending>0?firstPending:1;
  show(name, page);
}
loadDocs().then(()=>{ if(docs.length){
  const d=docs.find(x=>x.pending>0)||docs[0];
  openDoc(d.name, d.first_pending); } });"""


class Handler(BaseHTTPRequestHandler):
    server_version = "ModelReview/1.3"
    proposals_root: Path = Path(".")
    data_root: Path = Path(".")
    store: Path = Path(".")
    weights: Path | None = None
    shape_priors: dict | None = None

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
            if d.is_dir() and d.name == name and (d / "document.json").is_file():
                return d
        raise ValueError(f"unknown document {name!r}")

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
                    if not d.is_dir() or not (d / "document.json").is_file():
                        continue
                    pages = _pages(d)
                    n = sum(len(_pending(p)) for p in pages.values())
                    pdf = _pdf_for(d, self.data_root)
                    first = min((int(p) for p, data in pages.items() if _pending(data)),
                                default=0)
                    out.append({"name": d.name, "pdf_name": pdf.name if pdf else d.name,
                                "pending": n, "first_pending": first})
                self._json(200, out)
            elif url.path == "/pages":
                pdir = self._pdir(q.get("d"))
                pages = _pages(pdir)
                out = [{"page": int(p), "pending": len(_pending(pages[p]))}
                       for p in sorted(pages)]
                pdf = _pdf_for(pdir, self.data_root)
                count = fitz.open(pdf).page_count if pdf else 0
                known = {o["page"] for o in out}
                out.extend({"page": i, "pending": 0}
                           for i in range(1, count + 1) if i not in known)
                out.sort(key=lambda o: o["page"])
                self._json(200, out)
            elif url.path == "/page":
                pdir = self._pdir(q.get("d"))
                page = int(q.get("p") or 1)
                pages = _pages(pdir)
                pdata = pages.get(page) or {}
                boxes = [{"instance_id": i["instance_id"],
                          "bbox": [float(v) for v in i["bbox_xyxy"]],
                          "family": i.get("symbol_family", "?"),
                          "variant": i.get("symbol_variant", ""),
                          "conf": float(i.get("model_confidence") or i.get("proposal_score") or 0),
                          "shape": _shape_note(self.shape_priors, i.get("symbol_family", "?"),
                                               i.get("symbol_variant", ""), i["bbox_xyxy"]),
                          "ideal": _shape_ideal(self.shape_priors, i.get("symbol_family", "?"),
                                                i.get("symbol_variant", ""))}
                         for i in _pending(pdata)]
                pdf = _pdf_for(pdir, self.data_root)
                page_count = fitz.open(pdf).page_count if pdf else 1
                self._json(200, {"doc": pdir.name, "page": page,
                                 "page_count": page_count,
                                 "image_width": pdata.get("image_width"),
                                 "image_height": pdata.get("image_height"),
                                 "boxes": boxes})
            elif url.path == "/render":
                pdir = self._pdir(q.get("d"))
                page = int(q.get("p") or 1)
                zoom = max(0.25, min(4.0, float(q.get("z") or 1.0)))
                pdf = _pdf_for(pdir, self.data_root)
                if pdf is None:
                    raise FileNotFoundError(f"PDF for {pdir.name} not found")
                body, etag = _page_image(pdir.name, pdf, page, zoom)
                if self.headers.get("If-None-Match") == etag:
                    self.send_response(304)
                    self.send_header("ETag", etag)
                    self.send_header("Cache-Control", "private, max-age=604800")
                    self.end_headers()
                    return
                self.send_response(200)
                self.send_header("Content-Type", "image/jpeg")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("ETag", etag)
                self.send_header("Cache-Control", "private, max-age=604800")
                self.end_headers()
                self.wfile.write(body)
            elif url.path == "/catalog":
                # The same device vocabulary the other labeler uses (its
                # electrical catalog is the single source of truth), so the
                # wrong-label picker offers exactly the applicable types.
                try:
                    from annotator.web import _load_neca_subtypes
                    raw = _load_neca_subtypes()
                except Exception:
                    from annotator.model import load_electrical_device_catalog
                    raw = {}
                    for dev in load_electrical_device_catalog().get("devices", []):
                        raw.setdefault(dev["symbol_family"], []).append(dev["symbol_variant"])
                families = {family: sorted(set(variants))
                            for family, variants in raw.items() if variants}
                self._json(200, {"families": families})
            elif url.path == "/prefetch":
                # Warm the render cache for the next page that has a device
                # (this document) and the first device page of the next
                # document, so the reviewer's next jumps are instant.
                pdir = self._pdir(q.get("d"))
                self._spawn_prefetch(pdir, int(q.get("p") or 1))
                self._json(200, {"ok": True})
            elif url.path == "/scan":
                self._json(200, self._start_scan())
            elif url.path == "/scan_status":
                state = _scan_state(self.proposals_root)
                pid = state.get("scan_pid")
                running = bool(pid and _pid_alive(pid) and _is_scan_pid(pid))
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
            elif action == "flag":
                # Flag this page for a full manual / semi-automatic labelling
                # pass: it goes on the flag list for the human to work through.
                pdata["flagged_for_labeling"] = True
                pdata["flagged_at"] = time.strftime("%Y-%m-%dT%H:%M:%S")
                flags = _load_json(self.proposals_root / "flagged_pages.json")
                entries = flags.get("flagged") if isinstance(flags.get("flagged"), list) else []
                if not any(e.get("doc") == pdir.name and e.get("page") == page for e in entries):
                    entries.append({"doc": pdir.name, "page": page,
                                    "pdf_name": _pdf_for(pdir, self.data_root).name
                                    if _pdf_for(pdir, self.data_root) else pdir.name,
                                    "flagged_at": pdata["flagged_at"]})
                _save_json(self.proposals_root / "flagged_pages.json", {"flagged": entries})
                note = f"page flagged for labelling ({len(entries)} on the flag list)"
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
            elif action == "resize":
                # right device, wrong box size: the human redraws the box; the
                # proposal keeps its class and stays pending until accepted.
                hit = next((i for i in _pending(pdata)
                            if i.get("instance_id") == instance_id), None)
                if hit is None:
                    raise ValueError(f"no pending proposal {instance_id!r}")
                bbox = [float(v) for v in (body.get("bbox") or [])]
                if len(bbox) != 4:
                    raise ValueError("resize needs bbox [x0, y0, x1, y1] in page pixels")
                w = float(pdata.get("image_width") or 0)
                h = float(pdata.get("image_height") or 0)
                if w > 0 and h > 0:
                    bbox = [min(max(bbox[0], 0.0), w), min(max(bbox[1], 0.0), h),
                            min(max(bbox[2], 0.0), w), min(max(bbox[3], 0.0), h)]
                if bbox[2] - bbox[0] < 2 or bbox[3] - bbox[1] < 2:
                    raise ValueError("resized box is too small")
                hit["bbox_xyxy"] = [round(v, 2) for v in bbox]
                hit["geometry_source"] = "human"
                note = "box resized; A accepts it with the new geometry"
            else:
                raise ValueError(f"unknown action {action!r}")

            pages[page] = pdata
            raw = _load_json(_labels_path(pdir))
            raw["pages"] = {str(k): v for k, v in pages.items()}
            _save_json(_labels_path(pdir), raw)
            self._json(200, {"ok": True, "note": note,
                             "remaining": len(_pending(pdata))})
        except (ValueError, KeyError, FileNotFoundError, RuntimeError) as exc:
            self._json(409, {"error": str(exc)})

    def _spawn_prefetch(self, pdir: Path, page: int) -> None:
        with _PREFETCH_LOCK:
            if _PREFETCH_STATE["running"]:
                return
            _PREFETCH_STATE["running"] = True
        threading.Thread(target=self._prefetch, args=(pdir, page), daemon=True).start()

    def _prefetch(self, pdir: Path, page: int) -> None:
        try:
            for target_dir, target_page in _prefetch_targets(
                    self.proposals_root, pdir, page, self.data_root):
                _warm_page(target_dir, target_page, self.data_root)
        finally:
            with _PREFETCH_LOCK:
                _PREFETCH_STATE["running"] = False

    def _start_scan(self) -> dict:
        weights = self.weights
        if weights is None or not Path(weights).is_file():
            return {"ok": False, "error": f"detector weights not found: {weights}"}
        state = _scan_state(self.proposals_root)
        pid = state.get("scan_pid")
        if pid and _pid_alive(pid) and _is_scan_pid(pid):
            return {"ok": False, "error": f"a scan batch is already running (pid {pid})"}
        script = Path(__file__).resolve().parent.parent / "scripts_prelabel_batch.py"
        cmd = [sys.executable, str(script),
               "--store", str(self.store),
               "--proposals-dir", str(self.proposals_root),
               "--data-root", str(self.data_root),
               "--weights", str(weights),
               "--model-tag", os.environ.get("MODEL_TAG", "prelabel_v10_r1")]
        log = self.proposals_root / "prelabel_scan.log"
        log.parent.mkdir(parents=True, exist_ok=True)
        lf = open(log, "ab")
        proc = subprocess.Popen(cmd, stdout=lf, stderr=subprocess.STDOUT,
                                start_new_session=True)
        state = _scan_state(self.proposals_root)
        state["scan_pid"] = proc.pid
        state["scan_started"] = time.strftime("%Y-%m-%dT%H:%M:%S")
        _save_scan_state(self.proposals_root, state)
        return {"ok": True, "pid": proc.pid, "log": str(log)}

    def log_message(self, fmt: str, *args) -> None:
        pass


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--proposals-dir", type=Path, required=True,
                   help="separate proposal store root (NOT the training label store)")
    p.add_argument("--data-root", type=Path, required=True,
                   help="blueprints_and_libraries root (locates each PDF and the 1_blueprints store)")
    p.add_argument("--weights", type=Path,
                   help="detector checkpoint the pre-labeller scans with (or $MODEL_WEIGHTS)")
    p.add_argument("--shape-priors", type=Path,
                   help="shape-priors JSON (scripts_build_shape_priors.py) for off-shape flags")
    p.add_argument("--host", default="0.0.0.0")
    p.add_argument("--port", type=int, default=8766)
    args = p.parse_args(argv)

    proot = args.proposals_dir.expanduser().resolve()
    data_root = args.data_root.expanduser().resolve()
    proot.mkdir(parents=True, exist_ok=True)
    weights = args.weights or (
        Path(os.environ["MODEL_WEIGHTS"]) if os.environ.get("MODEL_WEIGHTS") else None)
    if weights is not None:
        weights = weights.expanduser().resolve()
    shape_priors = None
    priors_path = args.shape_priors or (
        Path(os.environ["BPS_SHAPE_PRIORS"]) if os.environ.get("BPS_SHAPE_PRIORS") else None)
    if priors_path and Path(priors_path).is_file():
        shape_priors = shape_priors_mod.load_priors(priors_path)

    class S(ThreadingHTTPServer):
        daemon_threads = True

    # Handler reads these as class attributes; instances never see attributes
    # set on the server object.
    Handler.proposals_root = proot
    Handler.data_root = data_root
    Handler.store = data_root / "1_blueprints"
    Handler.weights = weights
    Handler.shape_priors = shape_priors
    server = S((args.host, args.port), Handler)
    print(f"model proposal review: http://{args.host}:{args.port}/  proposals={proot}",
          flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
