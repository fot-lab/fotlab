# DESIGN Index

Master index of product requirement documents.

- Entry point and write rules: [`rules/DESIGN.md`](rules/DESIGN.md)
- Detail files: [`rules/DESIGN/detail/`](rules/DESIGN/detail/)

This file contains **only** the item table. No statistics, no changelog — git tracks history.

| ID | Title | Category | Status | Priority | Detail |
| --- | --- | --- | --- | --- | --- |
| `FOTLAB-UIXDES-000001` | Overall UI shell architecture | `UIXDES` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-UIXDES-000001.md) |
| `FOTLAB-UIXDES-000002` | Per-module top app bar and drawer behaviour | `UIXDES` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-UIXDES-000002.md) |
| `FOTLAB-UIXDES-000003` | String resources — multi-language (i18n) structure and naming rules | `UIXDES` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-UIXDES-000003.md) |
| `FOTLAB-DATABS-000001` | Local structured persistence — Room DAO rules | `DATABS` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-DATABS-000001.md) |
| `FOTLAB-DATABS-000002` | Image Library — fs_node schema: node object and node relation tables | `DATABS` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-DATABS-000002.md) |
| `FOTLAB-NATIVE-000001` | Third-party modules — single location under `external/` | `NATIVE` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-NATIVE-000001.md) |
| `FOTLAB-NATIVE-000002` | Running Python on Android — open-source, royalty-free | `NATIVE` | Draft | P2 | [detail](rules/DESIGN/detail/FOTLAB-NATIVE-000002.md) |
| `FOTLAB-NATIVE-000003` | Embedding Python in the host app via p4a-built CPython & packages | `NATIVE` | Draft | P2 | [detail](rules/DESIGN/detail/FOTLAB-NATIVE-000003.md) |
| `FOTLAB-IMGMGR-000001` | Image Library — two-table virtual tree for in-place file management | `IMGMGR` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-IMGMGR-000001.md) |
| `FOTLAB-UIXDES-000004` | Library screen — top bar layout and selection model | `UIXDES` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-UIXDES-000004.md) |
| `FOTLAB-UIXDES-000005` | Icon vocabulary — code, Chinese name and English name | `UIXDES` | Draft | P2 | [detail](rules/DESIGN/detail/FOTLAB-UIXDES-000005.md) |
| `FOTLAB-UIXDES-000006` | Selection mode — long press, top bar state and batch actions | `UIXDES` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-UIXDES-000006.md) |
| `FOTLAB-PIPELN-000001` | Processing pipeline — loader / develop / process | `PIPELN` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-PIPELN-000001.md) |
| `FOTLAB-NATIVE-000004` | First-party RawTherapee demosaic engine — pure-Rust port, rayon-parallel, selectable algorithm surface | `NATIVE` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-NATIVE-000004.md) |
| `FOTLAB-NATIVE-000005` | RawTherapee DCP/LCP parser (extend existing `rawtherapee_fotlab` cxx) + Camera/Lens Profile correction in develop pipeline | `NATIVE` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-NATIVE-000005.md) |
| `FOTLAB-RENDER-000001` | OKLab highlight-chroma compression — short-circuitable camera-space bypass in `calibrate` | `RENDER` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-RENDER-000001.md) |
| `FOTLAB-RENDER-000002` | Highlight recovery (HLRecovery) port feasibility — RT five variants in two tiers; per-pixel tier fits the OKLab camera-space fold | `RENDER` | Draft | P2 | [detail](rules/DESIGN/detail/FOTLAB-RENDER-000002.md) |
| `FOTLAB-RENDER-000003` | Axial CA (ACA) / purple-fringe — pre-demosaic, independent edge detection, RapidRAW raise-G repair | `RENDER` | Draft | P2 | [detail](rules/DESIGN/detail/FOTLAB-RENDER-000003.md) |
| `FOTLAB-RENDER-000004` | Shearlet-domain CA correction — unified LCA + ACA, post-demosaic RGB, Li & Jin (ACCV 2020) | `RENDER` | Draft | P2 | [detail](rules/DESIGN/detail/FOTLAB-RENDER-000004.md) |
| `FOTLAB-DEFRNG-000001` | Oklch post-demosaic defringe — bright-edge chroma (C) + luminance (L) reduction (extends `calibrate_oklab`) | `DEFRNG` | Draft | P2 | [detail](rules/DESIGN/detail/FOTLAB-DEFRNG-000001.md) |
| `FOTLAB-DEFRNG-000002` | Color-space basis of Unpurple — sRGB→ProPhoto swap: no structural failure but sRGB-tuned defaults degrade (gamma & primal shift); OKLab port is the basis-agnostic fix | `DEFRNG` | Draft | P2 | [detail](rules/DESIGN/detail/FOTLAB-DEFRNG-000002.md) |
| `FOTLAB-DEFRNG-000003` | Reference defringe design-philosophy comparison — Unpurple (forward synthesis + bounded subtraction) vs RawTherapee PF_correct_RT (statistical detection + robust chroma replacement) | `DEFRNG` | Draft | P2 | [detail](rules/DESIGN/detail/FOTLAB-DEFRNG-000003.md) |
| `FOTLAB-DEHAZE-000002` | OKLab/OKLCH post-demosaic dehaze — guided-filter haze field inside the OKLab highlight block | `DEHAZE` | Draft | P2 | [detail](rules/DESIGN/detail/FOTLAB-DEHAZE-000002.md) |
| `DOCKER-GHCRIO-000001` | Docker-Android emulator migration & ghcr.io image strategy | `GHCRIO` | Implemented | P1 | [detail](rules/DESIGN/detail/DOCKER-GHCRIO-000001.md) |
| `MANUAL-GHWIKI-000001` | Showcase screenshots from CI smoke tests → GitHub Wiki | `GHWIKI` | Draft | P2 | [detail](rules/DESIGN/detail/MANUAL-GHWIKI-000001.md) |
| `FOTLAB-ROTATE-000001` | Crop & Rotate — Kotlin-side transform on the rendered PNG | `ROTATE` | Draft | P2 | [detail](rules/DESIGN/detail/FOTLAB-ROTATE-000001.md) |
| `FOTLAB-LOTLUT-000001` | LOG / LUT picker — two-tab bottom sheet with persisted Recent history | `LOTLUT` | Draft | P2 | [detail](rules/DESIGN/detail/FOTLAB-LOTLUT-000001.md) |
| `FOTLAB-DEMOSA-000001` | Demosaic picker — two-tab bottom sheet with persisted Recent history | `DEMOSA` | Draft | P2 | [detail](rules/DESIGN/detail/FOTLAB-DEMOSA-000001.md) |
| `FOTLAB-DATABS-000004` | Camera transfer queue — `camera_file_queue` schema and queue semantics | `DATABS` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-DATABS-000004.md) |
| `FOTLAB-FEATUR-000001` | Camera feature — connection management and file management | `FEATUR` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-FEATUR-000001.md) |
| `FOTLAB-UIXDES-000007` | Shared file listing surface — one `filebrowser` package behind camera, library and gallery | `UIXDES` | Draft | P1 | [detail](rules/DESIGN/detail/FOTLAB-UIXDES-000007.md) |
<!-- Next sequence per category: UIXDES 000008, DATABS 000005, NATIVE 000006, IMGMGR 000002, PIPELN 000002, RENDER 000005, DEHAZE 000003, DEFRNG 000004, GHCRIO 000002, GHWIKI 000002, ROTATE 000002, LOTLUT 000002, DEMOSA 000002, FEATUR 000002. Append one row per new item; never reuse or renumber IDs. -->
