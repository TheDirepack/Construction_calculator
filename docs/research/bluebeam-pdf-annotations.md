# Bluebeam & ISO 32000 PDF Embedded Markup Format

This document specifies the embedded annotation, measurement, count, and review-state format observed in Bluebeam Revu PDFs—using `Cerity Partners Amber Park As Bulits.pdf` (35 pages; created by `Bluebeam Revu x64` / `Bluebeam PDF Library 21`, markups authored in Bluebeam Revu for iPad `3.10.18.79`) as the verified reference fixture—and defines how Construction Calc should **read** and **write** compatible PDFs.

Related project docs: [PDF tooling research](pdf-tooling.md) · [PDF editor workflows](pdf-editor-workflows.md)

---

## 1. Executive Summary

Bluebeam Revu does **not** store takeoff counts, dimensions, callouts, or markup statuses in `/EmbeddedFiles` or a sidecar JSON blob. Instead, it embeds them directly inside standard **ISO 32000-1 (PDF 1.7) Page Annotations (`/Annots`)** and **Page Viewports (`/VP`)**, layering a small set of **Bluebeam-proprietary dictionary keys** on top of standard PDF annotation dictionaries and appearance streams (`/AP /N`).

Because every markup carries a pre-rendered `/AP /N` vector appearance stream, standard PDF renderers (Android `PdfRenderer`, Poppler, Chrome, Preview, Acrobat) draw the checkmarks, callouts, clouds, and dimension lines visually, while Bluebeam Revu—and any parser that understands the keys below—recovers the full structured takeoff data.

### Inventory of the Reference PDF

| Location | Embedded Structure | Count / Details |
|---|---|---|
| Document Catalog | `/PageLabels` + `/Outlines` | 35 named sheets (e.g., Page 25 = `E1.01 FOURTH FLOOR PLAN -ELECTRICAL`), grouped by discipline bookmarks |
| Pages 16, 18–24 | `/VP` (Page Viewports) | 22 AutoCAD/Revit `/Viewport` dictionaries per page with `/Measure /RL` scale dictionaries |
| Pages 17, 25–35 | `/VP` | Present as empty array `[]` |
| Page 11 (`A2.01`) | `/Annots` | 1 `/FreeText` (Text Box) |
| Page 14 (`A6.01`) | `/Annots` | 1 `/Line` (`/IT /LineDimension` calibrated Length Measurement with embedded `/Measure`) |
| Page 17 (`E0.02`) | `/Annots` | 18 annots: 1 `/Square` (`/IT /SquareImage` with `/Image` XObject), 13 `/FreeText`, 3 `/Polygon` (`/IT /PolygonCount`, 1 group of 3), 1 hidden `/Text` (`StateModel=Marked`) |
| **Page 25 (`E1.01`)** | `/Annots` | **96 annots**: 50 `/Polygon` (`/IT /PolygonCount` → 14 count groups: 14 roots + 36 children), 12 hidden `/Text` (`StateModel=Marked`), 25 `/FreeText` (`/IT /FreeTextCallout`), 5 `/Square` (Rectangle), 4 `/Polygon` (`/IT /PolygonCloud`) |
| Page 26 (`E2.01`) | `/Annots` | 4 annots: 2 `/Polygon` (`/IT /PolygonCloud`), 2 `/FreeText` (`/IT /FreeTextCallout`) |

Not present in this fixture: `/EmbeddedFiles`, `/OCProperties` (optional-content layers), `/PieceInfo`, `/StructTreeRoot`, or `/BSIColumnData` (Bluebeam Custom Columns).

---

## 2. Standard ISO 32000 Keys vs. Bluebeam Proprietary Extensions

| Category | Standard ISO 32000-1 / 32000-2 | Bluebeam Proprietary Extension |
|---|---|---|
| Core annotation | `/Type /Annot`, `/Subtype`, `/Rect`, `/P`, `/NM`, `/F`, `/M`, `/CreationDate`, `/AP` | `/Rotation` (on `/Stamp` objects; standard `/FreeText` uses `/Rotate`) |
| Markup metadata | `/T` (author), `/Subj` (subject), `/Contents`, `/RC` (XFA XHTML), `/DS`, `/DA`, `/C`, `/IC`, `/BS`, `/BE`, `/RD` | `/Label` (Markups List *Label* column), `/Version` (integer `1`), `/BSIColumnData` *(custom columns array; documented externally, not in sample)* |
| Intent (`/IT`) | `/LineDimension`, `/PolyLineDimension`, `/PolygonDimension`, `/FreeTextCallout`, `/PolygonCloud` | `/PolygonCount`, `/SquareImage`, `/StampSnapshot` |
| Grouping & replies | `/IRT` (indirect ref to parent annot), `/RT` (`/Group` or `/R`, default `/R`) | `/GroupNesting` (array on group root listing subject + `/<NM>` of all members) |
| Review / checkmark state | Hidden `/Text` annot with `/IRT`, `/StateModel` (`Marked` or `Review`), `/State` (`Marked`/`Unmarked` or `Accepted`/`Rejected`/`Cancelled`/`Completed`/`None`) | Uses standard ISO 32000 state-change `/Text` annotations with `/F 30` |
| Measurements & scale | Page `/VP` array of `/Viewport` dicts; `/Measure` (`/Subtype /RL`, `/R`, `/X`, `/D`, `/A`, `/T`, `/V`) + `/NumberFormat` (`/U`, `/C`, `/D`, `/F`, `/FD`, `/PS`, `/SS`) | `/MeasurementTypes` (bitmask integer), `/NumCounts`, `/CountStyle`, `/TargetUnitConversion`, `/PitchRun`, `/SlopeType` |
| Embedded images | Standard Form/Image XObject in `/AP /N` | `/Image` (direct ref to Image XObject on `/Square` with `/IT /SquareImage`) |

---

## 3. Wire Format Specifications

### 3.1 Count Measurements (`/Subtype /Polygon`, `/IT /PolygonCount`)

Every placed count symbol is an individual `/Polygon` annotation whose `/Vertices` trace the symbol glyph (e.g., a 6-vertex checkmark) and whose `/IT` is `/PolygonCount`.

There are three structural roles:

1. **Singleton Count (`NumCounts == 1`)** — one `/Polygon` annotation; **no** `/IRT`, **no** `/RT`, **no** `/GroupNesting`.
2. **Multi-Pin Count Root (`NumCounts >= 2`)** — the primary `/Polygon` annotation; **no** `/IRT`, **no** `/RT`; carries `/Label`, `/NumCounts`, `/Contents` (`"<Label>\r<N>"`), and `/GroupNesting`.
3. **Multi-Pin Count Child** — each additional pin in the group; carries `/IRT <indirect ref to root>` and `/RT /Group`; does **not** carry `/GroupNesting`.

#### Verified Example — Group Root (Page 25, Object 1023, `Duplex × 15`)

```pdf
<<
  /Type /Annot
  /Subtype /Polygon
  /IT /PolygonCount
  /Subj (Count Measurement)
  /Label (Duplex)
  /NumCounts 15
  /CountStyle /Checkmark
  /MeasurementTypes 128
  /Version 1
  /NM (YDFLXQJKEDJUACEV)
  /T (iPad)
  /Contents (Duplex\r15)
  /RC (<?xml version="1.0"?><body xmlns:xfa="http://www.xfa.org/schema/xfa-data/1.0/"
       xfa:contentType="text/html" xfa:APIVersion="BluebeamPDFRevu:3.10.18.79"
       xfa:spec="2.2.0" style="font:Helvetica 12pt; text-align:center;
       line-height:13.8pt; color:#FF0000" xmlns="http://www.w3.org/1999/xhtml">
       <p>Duplex</p><p>15</p></body>)
  /DS (font: Helvetica 12pt; text-align:center; line-height:13.8pt; color:#FF0000)
  /C [0 0.5019608 0]
  /IC [0 0.5019608 0]
  /BS << /Type /Border /S /S /W 0 >>
  /F 4
  /Rect [1440.828 1061.246 1463.304 1088.246]
  /Vertices [1451.882 1083.746 1453.921 1081.708 1449.398 1077.19
             1458.804 1067.789 1456.77 1065.746 1445.328 1077.185]
  /GroupNesting [
    (Count Measurement)
    /YDFLXQJKEDJUACEV /ROZQCFVJJQYDKAOY /SCQECXSHXZNCRBVC /YRUYMXAOSBALQBKR
    /FBTXTEFDIGJLQOJE /RIKPFDMRDFHDACSK /ZUDIPRKIEKCZUKPD /HLXFGVGKRFEDVBJK
    /BTRZWXCVIVTFUVTN /LNTEYVGNGZDYXXLF /TPLYZQOAVHRJSDDW /CCXKMMTMCKATBNZH
    /DXTNIZXWOGXZFSCA /ABVCIOWUDJWZELLA /ISUOSOGGNVCKRWMN
  ]
  /CreationDate (D:20260915161004-04'00')
  /M (D:20260922164543-04'00')
  /AP << /N 1024 0 R >>
>>
```

#### Verified Example — Group Child (Page 25, Object 1026)

```pdf
<<
  /Type /Annot
  /Subtype /Polygon
  /IT /PolygonCount
  /Subj (Count Measurement)
  /Label ()
  /NumCounts 15
  /CountStyle /Checkmark
  /MeasurementTypes 128
  /Version 1
  /NM (ROZQCFVJJQYDKAOY)
  /IRT 1023 0 R
  /RT /Group
  /T (iPad)
  /Contents (15)
  /C [0 0.5019608 0]
  /IC [0 0.5019608 0]
  /F 4
  /Rect [1120.031 1061.594 1142.507 1088.594]
  /Vertices [1131.085 1084.094 1133.123 1082.056 1128.601 1077.538
             1138.007 1068.137 1135.973 1066.094 1124.531 1077.532]
  /AP << /N 1027 0 R >>
>>
```

#### Field Notes

- **`/NM`**: Unique 16-character uppercase ASCII identifier (e.g., `YDFLXQJKEDJUACEV`). Referenced as PDF Name objects (`/<NM>`) inside `/GroupNesting`.
- **`/GroupNesting`**: Present only when a group has ≥ 2 members. Element `0` is the group subject string (`(Count Measurement)`); elements `1..N` are PDF Name objects for the root's `/NM` followed by every child's `/NM`.
- **`/CountStyle`**: Observed value `/Checkmark`. *(Other Bluebeam count styles such as circles, triangles, squares, diamonds, or custom symbols use other names here; not observed in this sample.)*
- **`/MeasurementTypes`**: Bitmask integer. Observed values: `128` (`0x80`) on Count Measurements; `130` (`0x82 = 128 + 2`) on Length Measurements. *(Exact definitions of other bits are Bluebeam-internal and unverified without additional fixtures.)*
- **Critical Bluebeam "Resume Count" Quirk (Verified on Page 25):**
  When a user resumes or merges into an existing Count group in Bluebeam Revu, Bluebeam updates the **root** annotation's `/NumCounts`, `/Contents`, and `/GroupNesting`, but **does not reliably update child annotations**:
  - `Ded duplex` (root `1074`): root has `NumCounts=5`, `GroupNesting` has 5 IDs, 4 children point to `1074` via `/IRT` — but 3 children still carry `NumCounts=4, Contents='4'` and the 4th resumed child (`1094`) carries `NumCounts=1, Contents='1'`.
  - `Data` (root `1110`): root has `NumCounts=7`, `GroupNesting` has 7 IDs, 6 children point to `1110` via `/IRT` — but 5 children still carry `NumCounts=6, Contents='6'` and the 6th resumed child (`1203`) still carries `NumCounts=1, Label='Data', Contents='Data\r1'`.
  - **Parser rule:** Never sum `/NumCounts` across all annotations, and never trust child `/NumCounts`, `/Label`, or `/Contents`. Always group by root (no `/IRT`), count actual members (`1 + children.size`), and cross-check against root `/NumCounts` and `GroupNesting.size - 1`.

#### Checkmark Geometry & Page Rotation

Bluebeam bakes the page's `/Rotate` into `/Vertices` and `/Rect` in unrotated PDF user space so the symbol appears upright when viewed:

- **Page 17 (`Rotate = 0`)**: `/Rect` is `27.000 × 22.476 pt` (`4.5 pt` padding around an `18.0 × 13.476 pt` checkmark). Relative vertices:
  `(4.5, 11.054), (6.538, 13.092), (11.056, 8.570), (20.457, 17.976), (22.5, 15.942), (11.062, 4.5)`.
- **Page 25 (`Rotate = 270`)**: `/Rect` is `22.476 × 27.000 pt`. Each relative vertex `(x, y)` is rotated 90° clockwise in unrotated PDF space to `(y, 27.0 - x)` so that applying the page's 270° rotation renders the checkmark upright.

The `/AP /N` stream simply fills the same polygon with `/IC` (interior color) and `/C` (stroke color) at `0 w`:
```pdf
0 0.5019608 0 RG 0 w 0 0.5019608 0 rg
1451.882 1083.746 m 1453.921 1081.708 l ... h f
```

---

### 3.2 Review & Checkmark Status (`/Subtype /Text`, `/StateModel`)

Bluebeam tracks Markups List checkmarks and review statuses using the standard **ISO 32000-1 §12.5.6.2 & §12.5.6.4** state-change annotation pattern: a **hidden** `/Text` annotation linked to the target markup (the root annotation of a count group) via `/IRT`.

#### Verified Example (Page 25, Object 1167, marking `Duplex` root `1023`)

```pdf
<<
  /Type /Annot
  /Subtype /Text
  /Name /Note
  /Subj (Note)
  /IRT 1023 0 R
  /StateModel (Marked)
  /State (Marked)
  /Contents (Marked set by iPad)
  /T (iPad)
  /F 30
  /C [1 1 0]
  /NM (FDHYWAPDFUFEDFOC)
  /Rect [1440.828 1061.246 1458.828 1081.246]
  /CreationDate (D:20260922164543-04'00')
  /M (D:20260922164543-04'00')
>>
```

- **`/F 30`**: Bitmask `0b11110 = 2 (Hidden) + 4 (Print) + 8 (NoZoom) + 16 (NoRotate)` (ISO 32000-1 Table 165). Because bit 2 (`Hidden`) is set, PDF viewers do not draw the yellow sticky-note icon on the sheet.
- **`/RT`**: Omitted, which defaults to `/R` (Reply) per ISO 32000-1 Table 170.
- **`/StateModel` & `/State`** (ISO 32000-1 Table 171):
  - `Marked` model → `"Marked"` or `"Unmarked"` (used for the Markups List checkbox).
  - `Review` model → `"Accepted"`, `"Rejected"`, `"Cancelled"`, `"Completed"`, or `"None"`.
- **Multiple state changes:** ISO 32000 allows a history of state-change `/Text` annotations pointing to the same `/IRT`. The **active state** for a given `(target, StateModel)` is the one with the latest `/M` (modification date; fallback to `/CreationDate`, then last in `/Annots` order).

---

### 3.3 Calibrated Length Measurements (`/Subtype /Line`, `/IT /LineDimension`) & `/Measure`

Measurements use ISO 32000-1 §12.9 **Measurement Properties** (`/Measure` dictionary, Table 261–263) attached directly to the annotation (and/or to a page `/VP` viewport, Table 260).

#### Verified Example (Page 14, Object 922, `12'-1/8"`)

```pdf
<<
  /Type /Annot
  /Subtype /Line
  /IT /LineDimension
  /Subj (Length Measurement)
  /Label ()
  /L [2304.912 320.379 2629.159 320.379]
  /LE [/ClosedArrow /ClosedArrow]
  /LL 10
  /LLE 2
  /Cap true
  /Contents (12'-1/8")
  /MeasurementTypes 130
  /PitchRun 12
  /SlopeType 0
  /Measure <<
    /Type /Measure
    /Subtype /RL
    /R (3/8 in = 1 ft' in")
    /TargetUnitConversion 0.001157407
    /X [<< /Type /NumberFormat /U (') /C 0.03703704 /F /F /D 16 /FD true /SS () >>]
    /D [
      << /Type /NumberFormat /U (') /C 1  /F /F /D 16 /FD true /PS () /SS (-) >>
      << /Type /NumberFormat /U (") /C 12 /F /F /D 16 /FD true /PS () /SS () >>
    ]
    /A [<< /Type /NumberFormat /U (sf)    /C 1 /D 10000 /FD true /SS () >>]
    /T [<< /Type /NumberFormat /U (°)     /C 1 /D 10000 /FD true /PS () /SS () >>]
    /V [<< /Type /NumberFormat /U (cu ft) /C 1 /D 10000 /FD true /SS () >>]
  >>
  /F 4
  /Rect [2299.412 314.879 2634.659 342.779]
  /AP << /N 923 0 R >>
>>
```

#### Scale & Conversion Math (Verified Against Page 14)

PDF default user space is `72 pt = 1 in` (unless page `/UserUnit` is set, in which case `1 user unit = UserUnit / 72 in`).

1. **Raw Euclidean length in PDF user space:**
   $$d_{\text{pt}} = \sqrt{(x_2 - x_1)^2 + (y_2 - y_1)^2} = |2629.159 - 2304.912| = 324.247\text{ pt}$$
2. **Conversion to drawing units via `/Measure /X[0] /C`:**
   For architectural scale `3/8 in = 1 ft`, `1 ft` on paper is $\frac{3}{8} \times 72 = 27\text{ pt}$, so:
   $$C_X = \frac{1}{27} \approx 0.03703704\text{ ft/pt}$$
   $$d_{\text{ft}} = d_{\text{pt}} \times C_X = 324.247 \times 0.03703704 = 12.009149\text{ ft}$$
3. **Hierarchical `/D` formatting (ISO 32000-1 Table 263):**
   - `/D[0]`: `/C 1`, `/U "'"`, `/SS "-"` → integer part `12`, remainder `0.009149 ft`
   - `/D[1]`: `/C 12`, `/U "\""`, `/F /F` (fraction), `/D 16` (1/16th denominator), `/FD true` (reduce fractions) → `0.009149 × 12 = 0.1098 in` → `round(0.1098 × 16) = 2/16` → reduced to `1/8"`
   - Combined output: **`12'-1/8"`**, matching `/Contents` exactly.
4. **`/TargetUnitConversion`** (Bluebeam extension): `0.001157407 = 1 / 864 = 1 / (72 × 12)` — converts 1:1 paper points to the target base unit (feet).
5. **Other standard measurement intents (ISO 32000-1 Table 178):**
   - `/PolyLine` + `/IT /PolyLineDimension` → perimeter / polyline length (sum of segment lengths across `/Vertices`).
   - `/Polygon` + `/IT /PolygonDimension` → area (shoelace formula on `/Vertices`, multiplied by $C_X \times C_Y$, where $C_Y = C_X$ if `/Y` is absent) and perimeter.

#### Page Viewports (`/VP`, ISO 32000-1 Table 260)

Pages 16 and 18–24 contain 22 `/Viewport` entries each (exported from AutoCAD/Revit), e.g.:
```pdf
<<
  /Type /Viewport
  /BBox [36 738 2123 2951]
  /Measure << /Type /Measure /Subtype /RL /R ( ) /X [<< /C 0.44443 /U ( ) >>] /D [<< /C 1 /U ( ) >>] /A [<< /C 1 /U ( ) >>] >>
>>
```
Per ISO 32000-1 §12.9, when a page has multiple viewports, the **last** viewport in `/VP` whose `/BBox` contains the point takes precedence. Notice that AutoCAD/Revit viewports frequently carry blank unit strings `( )` and overlapping/duplicate boxes; an annotation's own `/Measure` dictionary always overrides `/VP`.

---

### 3.4 Callouts (`/Subtype /FreeText`, `/IT /FreeTextCallout`)

Used heavily on Page 25 (25 circuit/equipment callouts such as `L4B-2,4,6,8`, `Refrigerator\rL4A-34`) and Page 26 (2 callouts).

Key fields:
- `/Subtype /FreeText`, `/IT /FreeTextCallout`, `/Subj (Callout)`
- `/CL [x1 y1 x2 y2 x3 y3]` — callout leader line (4 or 6 floats): arrow tip `(x1, y1)` → knee `(x2, y2)` → text box anchor `(x3, y3)`.
- `/LE /OpenArrow` — line ending at `(x1, y1)`.
- `/RD [left bottom right top]` — inset from `/Rect` to the inner text box rectangle.
- `/Contents` — plain text with `\r` (CR, `0x0D`) line breaks.
- `/RC` — XFA XHTML rich text string (ISO 32000-1 §12.7.3.4) with `xfa:APIVersion="BluebeamPDFRevu:..."`.
- `/DA` (default appearance, e.g., `1 0 0 rg /Helv 12 Tf`) and `/DS` (CSS-like default style string).
- `/Rotate 270` — matches the page's `/Rotate` so text reads upright; `/AP /N` applies the corresponding CTM (`0 -1 1 0 0 0 cm` for 270°).

---

### 3.5 Clouds, Rectangles, Text Boxes, and Embedded Images

- **Revision Cloud** (Page 25 `#80–82, 88`, Page 26 `#0, 2`):
  `/Subtype /Polygon`, `/IT /PolygonCloud`, `/Subj (Cloud)`, `/BE << /S /C /I 2 >>` (cloudy border effect, intensity `2`), `/Vertices [...]`, `/C [r g b]`.
- **Rectangle** (Page 25 `#62, 64, 66, 74, 76`):
  `/Subtype /Square`, `/Subj (Rectangle)`, `/RD [0.5 0.5 0.5 0.5]`, `/C [r g b]`.
- **Text Box** (Page 11 `#0`, Page 17 `#1–2, 6–16`):
  `/Subtype /FreeText`, no `/IT`, `/Subj (Text Box)`, `/Contents`, `/RC`, `/DA`, `/DS`.
- **Embedded Image Markup** (Page 17 `#0`, Object 931):
  `/Subtype /Square`, `/IT /SquareImage`, `/Subj (Image)`, `/Image <indirect ref to Image XObject>` (here `526×93` RGB `FlateDecode` with alpha `/SMask`), plus `/AP /N` drawing the XObject across `/Rect` via `w 0 0 h x y cm /Image Do`.
- **Other ISO 32000 annotation inputs:** `/Highlight`, `/Underline`, `/StrikeOut`, and `/Squiggly` carry their geometry in `/QuadPoints`; `/Stamp` can carry the same image XObject pattern as `/SquareImage`; internal `/Link` annotations use `/A << /S /GoTo /D [<page ref> /Fit] >>` (or an equivalent `/Dest` array), and `/A << /S /Named /N (NextPage|PrevPage|FirstPage|LastPage) >>` navigates relative to the current page. Named destinations resolve through the catalog (`/Names /Dests` name tree, falling back to the legacy `/Dests` dictionary), including nested `/Kids` subtrees.

---

## 4. How to Read Embedded Data Properly

### 4.1 Deterministic Parsing Algorithm

To read Bluebeam and ISO 32000 markup/takeoff data reliably on every page:

1. **Read Sheet Identity**
   - Resolve `/Catalog /PageLabels` (ISO 32000-1 §12.4.2 number tree) to map 0-based page index → sheet label (e.g., `24 → E1.01 FOURTH FLOOR PLAN -ELECTRICAL`).
   - Record page `/MediaBox`, `/CropBox` (defaults to `/MediaBox`), `/Rotate` (defaults to `0`), and `/UserUnit` (defaults to `1.0`).

2. **Index All Annotations on the Page**
   - Iterate `/Page /Annots`. Store each annotation by **indirect object ID** (`objId`) and by **`/NM`** string.

3. **Extract Hidden State Replies First**
   - Identify annotations where `/Subtype == /Text` AND `/StateModel` is present AND `/IRT` is present.
   - Do **not** surface these as standalone user notes.
   - Group them by `(targetObjId = IRT.objId, stateModel = /StateModel)`.
   - Sort each group by `/M` (fallback `/CreationDate`, then `/Annots` index) ascending; the **last** entry is the current state (e.g., `Marked` → `Marked`), and the full list is the audit trail.

4. **Reconstruct Count Groups (`/IT == /PolygonCount`)**
   - Partition all `/PolygonCount` annotations into:
     - **Roots**: no `/IRT` entry.
     - **Children**: has `/IRT` (typically with `/RT == /Group`).
   - Attach each child to its root by `IRT.objId`.
   - *Defensive fallback:* If a root has `/GroupNesting` containing `/<NM>` entries not already attached via `/IRT`, resolve them by `/NM` lookup.
   - For each root, derive:
     - **`label`**: root `/Label` if non-empty; otherwise first line of root `/Contents` (split on `\r\n`, `\r`, or `\n`) if non-numeric; otherwise root `/Subj`.
     - **`pins`**: `[root] + children`, each with its centroid (`rect` center or average of `/Vertices`) and bounding box.
     - **`count`**: `pins.size` (authoritative). Compare with root `/NumCounts` and log a warning if they diverge.
     - **`color`**: root `/IC` (fallback `/C`).
     - **`marked` / `reviewState`**: from Step 3 keyed by `root.objId`.

5. **Extract Calibrated Measurements (`/LineDimension`, `/PolyLineDimension`, `/PolygonDimension`)**
   - Locate `/Measure` on the annotation; if absent, find the last `/Viewport` in page `/VP` whose `/BBox` encloses the annotation's geometry and use its `/Measure`.
   - Compute real-world quantity from `/L` (for `/Line`) or `/Vertices` (for `/PolyLine` / `/Polygon`) using `X[0].C` (and `Y[0].C` if present, else `X[0].C`), scaled by `/UserUnit`.
   - Keep both the **recomputed numeric value** and the **display string** (`/Contents`, normalizing `\r` → `\n`).

6. **Extract Callouts, Clouds, Text Boxes, Rectangles, and Images**
   - Read `/Contents` (normalizing `\r` → `\n`); fall back to stripping XML tags from `/RC` if `/Contents` is empty.
   - For `/FreeTextCallout`, extract leader points from `/CL` (anchor = last pair, tip = first pair).
   - For `/SquareImage` and image-bearing `/Stamp`, resolve `/Image` first, then `/AP /N /Resources /XObject`. Preserve `DCTDecode` JPEG bytes verbatim, including a `[/ASCIIHexDecode|/ASCII85Decode|/RunLengthDecode|/FlateDecode|/LZWDecode /DCTDecode]` prefix chain, or decode non-JPEG raster data into a PNG: 8-bit `FlateDecode`/`LZWDecode` DeviceGray/RGB/CMYK (and `ICCBased`-flavored equivalents) with an optional `/SMask`, 1-bit bi-level images, `/Indexed` color spaces (palette expanded; gray and CMYK palettes are converted to RGB), and the `/Decode` remap for any of these. Import those bytes into `PlanPhotos` by SHA-256 and create a `PHOTO` pin at the annotation's displayed `/Rect` center, preserving caption, color, and review status.
   - For `/Highlight`, `/Underline`, `/StrikeOut`, and `/Squiggly`, convert each 8-number `/QuadPoints` quadrilateral to a displayed-space stroke/highlight; for `/Link`, resolve the target page to a `DETAIL_LINK` — from an explicit `[<page ref> /Fit]` destination array, from a named destination (`/D (name)`) looked up in the catalog `/Names /Dests` name tree (including nested `/Kids`) or the legacy `/Dests` dictionary, or from the `/Named` navigation actions (`NextPage`, `PrevPage`, `FirstPage`, `LastPage`). External actions (`/URI`, `/Launch`, `/SubmitForm`, `/JavaScript`) are not turned into marks.

7. **Coordinate Normalization**
   - All PDF annotation coordinates (`/Rect`, `/Vertices`, `/L`, `/CL`) are in **unrotated PDF user space** (origin bottom-left, +Y up, in points).
   - Transform to viewer/screen coordinates by subtracting `/CropBox` origin `(cropX0, cropY0)`, applying `/Rotate` (`0`, `90`, `180`, `270`), and flipping Y for top-left UI canvases (Compose / Android `PdfRenderer`).

### 4.2 Verified Extraction Output on the Reference PDF

Running the algorithm above against `Cerity Partners Amber Park As Bulits.pdf` yields:

- **Page 14 (`A6.01`)**: 1 Length Measurement — `12'-1/8"` (`12.009 ft` from `324.247 pt` at `3/8 in = 1 ft`).
- **Page 17 (`E0.02`)**: 1 Count Group — `GFCI breaker` = **3** (`Marked`), plus 1 `/SquareImage` (`526×93`) and 13 text boxes.
- **Page 25 (`E1.01 FOURTH FLOOR PLAN -ELECTRICAL`)**: 14 Count Groups (**50 pins total**), 25 Callouts, 5 Rectangles, 4 Revision Clouds:

| Label | Pins (Authoritative) | Root `/NumCounts` | Child `/NumCounts` (Raw) | Color (RGB) | State (`Marked`) |
|---|---:|---:|---|---|---|
| `Duplex` | 15 | 15 | 14× `15` | Green `[0, 0.50, 0]` | `Marked` |
| `Quad` | 6 | 6 | 5× `6` | Green `[0, 0.50, 0]` | `Marked` |
| `8AT` | 1 | 1 | *(singleton)* | Green `[0, 0.50, 0]` | `Marked` |
| `TV` | 1 | 1 | *(singleton)* | Green `[0, 0.50, 0]` | `Marked` |
| `FF-wall` | 2 | 2 | 1× `2` | Green `[0, 0.50, 0]` | `Marked` |
| `Gfci` | 3 | 3 | 2× `3` | Green `[0, 0.50, 0]` | `Marked` |
| `Ded duplex` | 5 | 5 | `4, 4, 4, 1` *(stale)* | Green `[0, 0.50, 0]` | `Marked` |
| `Ded Gfci` | 2 | 2 | 1× `2` | Green `[0, 0.50, 0]` | `Marked` |
| `PIU` | 1 | 1 | *(singleton)* | Green `[0, 0.50, 0]` | `Marked` |
| `FA` | 4 | 4 | 3× `4` | Red `[1, 0, 0]` | *(unmarked)* |
| `WH` | 1 | 1 | *(singleton)* | Green `[0, 0.50, 0]` | `Marked` |
| `Floodstop` | 1 | 1 | *(singleton)* | Green `[0, 0.50, 0]` | `Marked` |
| `Exhaust fan` | 1 | 1 | *(singleton)* | Green `[0, 0.50, 0]` | `Marked` |
| `Data` | 7 | 7 | `6, 6, 6, 6, 6, 1` *(stale)* | Blue `[0, 0, 1]` | *(unmarked)* |

---

## 5. How to Write Compatible Annotations

When Construction Calc exports annotated PDFs (e.g., via `PdfBox-Android` on Android or `pypdf` in desktop tools), follow these rules so the output opens cleanly in **Bluebeam Revu**, **Adobe Acrobat**, **Android `PdfRenderer`**, and **Construction Calc's own reader**.

### 5.1 Universal Writer Requirements

1. **Always generate `/AP /N` (Normal Appearance Stream).**
   Non-Bluebeam viewers (and Android's `PdfRenderer`) rely on `/AP /N` to draw annotations. Never omit `/AP /N` expecting the viewer to synthesize it from `/Vertices`, `/L`, or `/CL`.
2. **Always set `/F 4` (`Print`)** on visible markups so they appear in prints and flattened exports, and **`/F 30` (`Hidden | Print | NoZoom | NoRotate`)** on state-change `/Text` replies.
3. **Generate unique 16-char uppercase `/NM` IDs** (e.g., random `[A-Z]{16}` or UUID-derived) for every annotation, and keep `/CreationDate` and `/M` in PDF date format `D:YYYYMMDDHHmmSSOHH'mm'`.
4. **Respect page `/Rotate` and `/CropBox`** when generating `/Vertices`, `/Rect`, `/L`, `/CL`, and `/AP /N` streams.
5. **Use custom `COSName` keys in PDFBox-Android** for Bluebeam extensions:
   ```kotlin
   val cos = annot.cosObject
   cos.setName(COSName.getPDFName("IT"), "PolygonCount")
   cos.setString(COSName.getPDFName("Label"), label)
   cos.setInt(COSName.getPDFName("NumCounts"), totalCount)
   cos.setName(COSName.getPDFName("CountStyle"), "Checkmark")
   cos.setInt(COSName.getPDFName("MeasurementTypes"), 128)
   cos.setInt(COSName.getPDFName("Version"), 1)
   ```
6. **Populate the standard interchange fields too:** every new annotation gets an indirect `/P` reference to its owning page and `/T (Construction Calc)`. Text-bearing annotations get `/Contents`, `/DA`, `/DS` (the CSS-like default style), and `/RC` (branded `xfa:APIVersion="ConstructionCalc:1.0"` while preserving the exact XFA XHTML format); appearance resources use `/Font << /Helv ... /Encoding /WinAnsiEncoding >>` and `/ProcSet [/PDF /Text]` so `/DA` and the appearance stream use the same font resource name.
7. **Embed photos and links as standard PDF objects:** a `PHOTO` pin becomes `/Square` + `/IT /SquareImage` with an `/Image` XObject and an `/AP /N` stream that executes `/Image Do`. JPEG bytes are embedded directly as `/DCTDecode`; stored PNGs are decoded and written as `/FlateDecode` RGB/gray plus `/SMask` when alpha is present. Captions remain in `/Contents`, `/DS`, and `/RC`. Same-document detail links become `/Link` annotations with `/Border [0 0 0]` and `/A << /S /GoTo /D [<target page> /Fit] >>`, and every link destination is also registered as a named destination in the catalog `/Names /Dests` name tree (sorted, `/Fit` view), so the links resolve in viewers that prefer named destinations over inline page references.

### 5.2 Emitting a Count Group

For a takeoff group with label `L`, color `(r, g, b)`, and `N` pin positions `p_0 .. p_{N-1}`:

1. Create `N` `/Polygon` annotations with unique `/NM` values `nm_0 .. nm_{N-1}`.
2. On **every** pin `i`:
   - `/Subtype /Polygon`, `/IT /PolygonCount`, `/Subj (Count Measurement)`, `/CountStyle /Checkmark`, `/MeasurementTypes 128`, `/Version 1`, `/F 4`
   - `/C [r g b]`, `/IC [r g b]`, `/BS << /Type /Border /S /S /W 0 >>`
   - `/Vertices` = checkmark polygon centered at `p_i`, rotated to compensate for page `/Rotate`; `/Rect` = tight bbox padded by `4.5 pt`
   - `/AP /N` = Form XObject with `/BBox = /Rect`, `/Matrix = [1 0 0 1 -x0 -y0]`, painting `/Vertices` with `r g b RG 0 w r g b rg ... h f`
   - `/NumCounts N` (keep all children synchronized with `N`)
3. On the **root** pin (`i = 0`):
   - `/Label L`, `/Contents "$L\r$N"`, `/RC` XFA XHTML with `<p>$L</p><p>$N</p>`
   - If `N >= 2`, add `/GroupNesting [(Count Measurement) /nm_0 /nm_1 ... /nm_{N-1}]`
4. On each **child** pin (`i = 1 .. N-1`):
   - `/IRT <indirect ref to root>`, `/RT /Group`
   - `/Label ()`, `/Contents "$N"`, `/RC` XFA XHTML with `<p>$N</p>`
5. Optionally, if the group is checked off, emit one hidden `/Text` annotation (`/F 30`, `/IRT <root ref>`, `/StateModel (Marked)`, `/State (Marked)`, `/Contents (Marked set by Construction Calc)`).

### 5.3 Emitting a Calibrated Length / Polyline / Area Measurement

1. Choose the standard ISO 32000 subtype + intent:
   - Single segment: `/Subtype /Line`, `/IT /LineDimension`, `/L [x1 y1 x2 y2]`, `/LE [/ClosedArrow /ClosedArrow]`, `/LL`, `/LLE`, `/Cap true`
   - Multi-segment route: `/Subtype /PolyLine`, `/IT /PolyLineDimension`, `/Vertices [...]`
   - Area: `/Subtype /Polygon`, `/IT /PolygonDimension`, `/Vertices [...]`
2. Attach a `/Measure` dictionary (`/Type /Measure`, `/Subtype /RL`) with:
   - `/R` human-readable scale string (e.g., `1/8 in = 1 ft`)
   - `/X` array with `/NumberFormat` where `/C = real_units_per_pdf_point`
   - `/D` array with display formatting (e.g., feet + fractional inches `/D 16 /F /F /FD true`, or decimal feet)
   - `/A` (area) and `/T` (angle) `/NumberFormat` arrays
   - For Bluebeam compatibility on lengths, optionally include `/TargetUnitConversion` (`1 / 864` for feet) and `/MeasurementTypes 130`.
3. If the sheet has calibrated zones, also write standard `/VP` `/Viewport` dictionaries on the page with `/BBox` and `/Measure` so any ISO 32000 viewer recognizes the sheet scale.
4. Render the dimension line, extension lines, arrowheads, and formatted caption into `/AP /N`.

### 5.4 Interoperability Boundary with Construction Calc's Native Model

- **What round-trips natively in PDF annotations:** Counts (groups, pin coordinates, labels, colors, all four review states), calibrated lengths/polylines/areas (`/Measure` + `/VP`), callouts, text boxes, rectangles, clouds, ink/highlights/lines/arrows, embedded image pins and captions, and same-document detail links. Standard `/Highlight`, `/Underline`, `/StrikeOut`, `/Squiggly`, and image `/Stamp` annotations are also imported.
- **What stays in Construction Calc JSON / Project ZIP:** Conduit bend geometry, elevations/risers, pull-point topology, circuit assignments, wire sizing, and project revision history (see [PDF editor workflows](pdf-editor-workflows.md)). Keep stable `/NM` IDs on exported annotations so re-importing an annotated PDF can match markups back to existing project items. Named destinations and `/Named` navigation actions are supported; external URI/launch/form/JavaScript link actions, `/Circle`, and `/Popup` remain outside the current import bridge and are skipped without aborting the rest of the import. Image encodings outside the set above (for example JPEG 2000 or DCT with a non-standard component count) are also skipped without aborting the rest of the import.

---

## 6. External Standards & References

- **ISO 32000-1:2008 (PDF 1.7)** / **ISO 32000-2:2020 (PDF 2.0)**:
  - §12.4.2 *Page Labels* (`/PageLabels`)
  - §12.5.2 *Annotation Dictionaries* (Table 164), §12.5.3 *Annotation Flags* (Table 165 — `/F` bitmask)
  - §12.5.6.2 *Markup Annotations* (Table 170 — `/T`, `/Subj`, `/IRT`, `/RT`, `/RC`, `/DS`)
  - §12.5.6.4 *Text Annotations* (Table 171 — `/State`, `/StateModel`: `Marked` and `Review`)
  - §12.5.6.6 *Free Text Annotations* (Table 174 — `/IT /FreeTextCallout`, `/CL`, `/RD`, `/DA`, `/DS`, `/RC`)
  - §12.5.6.7 *Line Annotations* (Table 175 — `/L`, `/LE`, `/LL`, `/LLE`, `/Cap`, `/IT /LineDimension`, `/Measure`)
  - §12.5.6.8–9 *Square & Polygon/PolyLine Annotations* (Tables 177–178 — `/Vertices`, `/BE`, `/IT /PolygonCloud`, `/IT /PolygonDimension`, `/IT /PolyLineDimension`)
  - §12.7.3.4 *Rich Text Strings* (XFA XHTML `/RC` format)
  - §12.9 *Measurement Properties* (Table 260 `/Viewport`, Table 261 `/Measure`, Table 262 Rectilinear `/RL`, Table 263 `/NumberFormat`)
- **Bluebeam Revu Documentation**:
  - [Count Measurement Tool](https://support.bluebeam.com/online-help/revu20/Content/RevuHelp/Menus/Tools/Measure/Count.htm)
  - [Markups List & Statuses](https://support.bluebeam.com/revu/how-to/track-and-manage-markups-using-markups-list.html)
  - [Measurement Tools](https://support.bluebeam.com/online-help/revu20/Content/RevuHelp/Menus/Window/Panels/Measurements/Measure-Tab--MV.htm)
  - [Multiple Scale Viewports](https://support.bluebeam.com/online-help/revu20/Content/RevuHelp/Menus/Window/Panels/Measurements/Defining-Multiple-Scale-Viewports.htm)
