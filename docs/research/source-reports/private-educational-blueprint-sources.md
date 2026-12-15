# Verified non-government blueprint sources — US/Canada (subagent, 2026-12-14)

All URLs fetched this session; PDFs downloaded and inspected (pdfinfo/pdftotext); pages vector (CAD-plot) unless noted.

## A. Full construction sets publicly hosted by contractors / designers (best realism)

1. **Floyd Construction bid portal** — `https://floydconst.com/wp-content/uploads/2024/01/08_100_Electrical-Drawings.pdf` — 22-page electrical volume of a 100% Bid Set, medical clinic: E-000 legend, ED101 demo, EL101/102 lighting, power plans, single-line legend, panelboards. Vector (Bluebeam), 10 MB, 24×36. VERIFIED.
   Scraping pattern: contractor sites hosting "…%Electrical-Drawings.pdf" bid volumes — queries like `"100% BID SET" electrical drawings pdf`.
2. **MDM Construction (Fargo)** — `http://www.mdm-construction.com/wp-content/uploads/36C26319B0010-009-Electrical-Drawings.pdf` — 14-page electrical volume (of 69): E1 symbol legend, E2 site plan, E4/E5 lighting, E6/E7 power, E10 one-lines (25 kV + building), schedules. Vector, 3.7 MB. VERIFIED.
3. **Brumbaugh Construction (ODOT Eaton Outpost)** — `https://brumbaughconstruction.com/Portals/0/ProjectsBidding/uploads/2022/3/31/Eaton%20Outpost%20-%20Conformed%20Drawings.pdf` — 57-page conformed IFC set: E000 legends, E101 lighting, E201 power, E500 single-line, E501 panel schedules, E601 details. Vector, 32.7 MB. Sheet-copyrighted (architect) — internal data only. VERIFIED.
4. **Freelance portfolio (Firebase)** — `https://firebasestorage.googleapis.com/v0/b/jdfolio.firebasestorage.app/o/work-samples%2Fmultifamily-residential-electrical-permit-set.pdf?alt=media` — 17-sheet electrical permit set, 3-story Jersey City addition: E2.0–E2.3 layouts, E3.0–E3.4 reflected ceiling, E4.0/E5.1 service + one-line, FA-1 fire alarm plan, FA-2 riser. Vector, 5.3 MB, ARCH D. VERIFIED.

## B. Manufacturer / industry sample sets

5. **Schneider Electric data-center reference-design "Conceptual Drawings"** — `https://media.distributordatasolutions.com/schneider2/2020q3/documents/0d85baea3628042158bdcfdcc1fde64381cde45d.pdf` — 9-sheet complete electrical set (E101 site layout, E104 lighting plan, E400 one-line, E500 feeder sizing schedules, E600/601 panel schedules); more configurations under the same CDN; fuller Engineering Packages (DWG+PDF) free via referencedesigns@se.com. Proprietary notice on sheets. VERIFIED.
6. **Eaton Consulting Application Guide CA08104001E** — canonical Tab PDFs on eaton.com; worked example Power System One-Line + standardized drawing symbols (§1.2); full book 2,414 pp / 223 MB. eaton.com 403s automated fetches — browser needed. PARTIAL (content confirmed via indexed text).
7. **Siemens "Industrial Plants Applications for Electric Power Distribution"** — `https://assets.new.siemens.com/siemens/assets/api/uuid:7527313a-e9d7-43bd-9455-0c435fb61310/power-distribution-industrial-plants.pdf` — sample single-line diagrams + dimensioned layouts (one-line classes, not floor plans). VERIFIED.

## C. CAD/BIM sample projects

8. **Chief Architect samples** — `https://cloud.chiefarchitect.com/1/samples/projects/lake-point/lake-point.pdf` (30-sheet residential set incl. ELECTRICAL PLAN sheets, AFCI/GFCI/smoke-CO notes, device schedules), `.../stone-creek/stone-creek.pdf`; gallery `https://www.chiefarchitect.com/products/samples.html` (~15+ plans). Restrictive demo license — terms-unclear for training. VERIFIED (Lake Point 28 MB downloaded).
9. **Autodesk Revit sample projects** — `https://revit.downloads.autodesk.com/download/2024RVT_RTM/Docs/InProd/rmebasicsampleproject.rvt` (32 MB; rme_advanced 39 MB; `Samples/Snowdon%20Towers%20Sample%20Electrical.rvt` 41 MB; 2024–2027 folders live). Full MEP systems models; **.rvt not PDF** — needs Revit/IFC export to get sheets. CC BY-NC-SA 3.0 (clearest BIM sample license). Files live; sheet contents unverified without Revit.

## D. Association / training-organization plan sets

10. **Michigan Municipal League "The Capitol" sample set** — `https://mml.org/wp-content/uploads/2023/12/v1.0_THE-CAPITOL_15Oct23.pdf` — 22-page "Substantially Complete" set with E1.1 lighting, E2.1 power, E5.1 details, E7.1 schedules. Vector, 2.7 MB. VERIFIED.
11. **Nor Cal Carpenters Training Unit 702** — `https://www.ctcnc.org/uploads/3/7/7/8/37780929/unit_702_blueprint_1_student_manual_1.pdf` — 73-pp apprenticeship manual around a real print set (E-0.1 symbols, E-1.1 power, E-3.1 lighting, E-6.1–6.3 panel schedules); embedded 280-dpi raster excerpts. VERIFIED.
12. **NECA-IBEW ETI "Blueprints Project 1"** — `https://nietc.org/download/blueprints-project-1/` — full drawing set for takeoff training; DNS did not resolve this session (archived copy confirmed 2026-05). PARTIAL.

## E. Utility sample interconnection documents

13. **Southern California Edison sample commercial load-schedule package** — `https://www.sce.com/sites/default/files/custom-files/PDF_Files/load_schedule__sample_commercial.pdf` — 5 pages: one-line (1200A MSB, ATS, generator, 8 panels) + filled panel/feeder schedules, PE-sealed. VERIFIED.

## F. Small but genuinely free practice sets

14. **Easy Takeoffs** — `https://easytakeoffs.com/samples/sample-office-electrical-plans.pdf` (+ office/mechanical samples) — E1.1 lighting plan + fixture schedule + home-runs, E2.1 power plan + filled 30-circuit panel schedule. "Free to use for practice." VERIFIED (best license clarity).
15. **BuildingGreen/LEEDuser real NYC lighting plan** — `https://leeduser.buildinggreen.com/sites/default/files/credit_documentation/TSC%20Lighting%20Plan%20and%20Schedule.pdf` — real Manhattan office lighting plan + fixture schedule (Hubbell/Cree parts). VERIFIED.

## G. ML datasets (electrical-symbol transfer)

16. **HF `kunalnchemtech/digitize-pid-symbols`** — 500 annotated P&ID sheets, bbox labels, 1.29 GB. VERIFIED.
17. **HF `maxs-m87/pandid_dataset`** (30,000 rows, 1.66 GB) + **`maxs-m87/pid-icons-merged`** (66,561 rows, 13.4 GB, Digitize-PID + Siemens ISO/PIP). License unknown. VERIFIED.
18. **Kaggle `hristohristov21/pid-symbols`** — 2.44 GB YOLO-format P&ID symbols. Account needed. VERIFIED (page).
19. **Kaggle `mollous/p-and-id-symbols-for-computer-vision`** — 3,314 images, 203 classes, YOLO, **CC BY 4.0** (cleanest). VERIFIED (page).

Dead end: "SLED" SLD dataset (ICSET 2023) — on request only.

## H. Not verified / not qualifying

GrabCAD (JS SPA + bot-block), PLTW CEA curriculum (paid portal), home-plan vendors (watermarked previews only), NECA 100 zip ($144), Lutron/Hubbell/Legrand/Acuity samples (symbol libraries/wiring diagrams, not plan sets).

**Best-bet ranking for the detector:** the three contractor bid volumes (Floyd/MDM/Brumbaugh, ~93 vector E-sheets), the Jersey City permit set (fire-alarm sheets), Schneider 9-sheet set, SCE one-line sample; datasets above for transfer.
