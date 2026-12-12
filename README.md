# RoomMapper

Android room scanner modelled on Apple RoomPlan: scan with the camera/depth, get a **parametric** room
(walls, doors, windows, openings, categorised furniture boxes), a 2D floor plan with dimensions, a 3D model,
multi-room structures, and export to USDZ / GLB / OBJ / SVG / DXF / JSON.

## Pixel 8 Pro profile
No LiDAR/ToF is exposed to ARCore on the Pixel 8 Pro, so depth is ARCore depth-from-motion (needs camera translation; the app coaches
"step or sway sideways" when you only rotate). `DeviceProfile` uses the Tensor G3 headroom: 1080p CPU camera config, 20 Hz depth
fusion, EfficientDet-Lite2 on the GPU delegate (CPU fallback), 2 Hz detection, up to 300 AI keyframes, 600 ms live re-analysis.

## Learned depth fusion (beta)
ARCore depth-from-motion has holes on blank walls/floors. `DepthCompletion` robustly fits MiDaS-small relative inverse depth to ARCore's
confident metric pixels per frame (`1/d = s*rel + t`, RANSAC + inlier-spread check + LS refit), rejects the frame if the fit is poor or
the polarity is wrong, and fills only holes within ~12 px of real ARCore depth (edge-masked, 0.6 weight). The model (66 MB, MIT, SHA-256
pinned) is downloaded on first use from Settings on the home screen and runs on the GPU delegate (CPU fallback).

## Drift handling
Depth is fused into submaps attached to ARCore anchors (`SubmapStore`); when ARCore corrects its world estimate the geometry follows, and keyframe poses are re-expressed through the final anchor poses.

## Layout
- `core/` – pure Kotlin/JVM (no Android deps), unit-tested:
  - `PointAccumulator` – voxel-hash fusion of world-frame points
  - `DepthFusion` – ARCore DEPTH16 → world points
  - `RoomAnalyzer` – floor/ceiling levels → wall RANSAC → Manhattan snap → corner closure → closed loop →
    door/window/opening detection (wall-plane raster + see-through evidence) → object clustering, oriented boxes, categories
  - `SemanticMap` – fuses 2D detector hits (COCO → RoomPlan categories) lifted to 3D
  - `MeshBuilder` + `Exporters` – USDZ, GLB, OBJ, SVG, DXF; `ScanGuidance` – coaching instructions
- `app/` – Compose UI + ARCore (depth API, GL camera/overlay), MediaPipe EfficientDet-Lite0 furniture detector
  (`assets/efficientdet_lite0.tflite`), library, plan/3D viewers, share/export.

## Build
- Open the folder in Android Studio (it creates `local.properties`) and run the `app` configuration, or `./gradlew :app:installDebug`.
- Core tests without an SDK: `ROOMMAPPER_CORE_ONLY=1 ./gradlew :core:test`
  Requires a device with Google Play Services for AR. Depth API devices (ToF or supported depth-from-motion) give best results.

## Post-scan AI pass (optional)
While scanning, keyframes (JPEG + depth + intrinsics + pose) are recorded. In the result screen: **⋮ → Refine with AI** sends
them to the Anthropic Messages API (vision; your own API key, entered in-app; photos leave the device, the dialog says so).
The model returns labelled boxes for doors (incl. closed), windows (incl. curtained), doorways, washer/dryer, bathtub, stairs,
fireplace, stove, dishwasher, fridge, etc. Openings are lifted by intersecting viewing rays with the reconstructed wall planes
(independent of depth quality), objects via depth; both are fused over multiple views (`SemanticRefiner`, tested).

## Merge scans from separate sessions
**⋮ → Merge with another scan**: `StructureMerger` aligns rooms through a shared door/opening (width match, facing opposite,
no floor overlap) and places the second scan in the first one's frame.

## Virtual-house simulation (`core/src/test/.../sim`)
Procedural houses (rect / L-shaped, open + closed doors, windows with glass dropout, furniture) are ray-cast from a guided
scan path with an ARCore-style depth emulator (texture-dependent holes, range-dependent noise, flying pixels), VIO drift
and loop closure, and an emulated MiDaS-style relative-depth stream (unknown affine, low-frequency error, 8% garbage frames).
The full pipeline (`SubmapStore` -> `DepthFusion` -> `RoomAnalyzer`) is scored against ground truth:
`SIM_HOUSES=30 ROOMMAPPER_CORE_ONLY=1 gradle :core:test --tests '*SimulationTest*' -i` prints the report.

Results, 30 houses (sensor model is emulated, not measured; closed doors are flush and not geometrically detectable):

| config | outline closed | area err (median/p90) | corner err | open-door recall | window recall | object recall |
|---|---|---|---|---|---|---|
| ideal poses | 93% | 0.3% / 0.8% | 1.8 cm | 73% | 95% | 98% |
| drift + loop closure | 93% | 0.5% / 2.5% | 3.1 cm | 50% | 93% | 96% |
| drift, no submaps | 90% | 1.0% / 100% | 11.2 cm | 54% | 91% | 93% |
| drift + loop closure + learned-depth fill | 93% | 0.4% / 2.4% | 2.5 cm | 69% | 70% | 96% |

Findings: submaps cut corner error ~3.6x and remove catastrophic outlines; learned-depth fill improves geometry and door
recall but costs window recall (glass/outdoor depth); object category accuracy (~40%) is limited by size heuristics and
solid-box furniture in the sim, so categories rely on the detector/AI pass. Scan path matters: facing only the walls
yields ~25% object recall; turning around to look across the room is required (guidance should enforce it).
No network is trained: the depth net is pretrained, and synthetic untextured renders would not transfer.

## Remaining limits vs. RoomPlan
- No LiDAR: accuracy is ARCore depth quality (about ±3–5 cm at room scale; worse without a depth sensor).
- Closed doors / curtained windows / fireplaces are only found with the AI pass (or the COCO detector for common furniture).
- Merging needs a detected door in each scan (run the AI pass first if doors are closed); separate-session merge assumes the same floor level.
- AI box localisation is approximate; mitigated by multi-view fusion and wall-plane lifting, but a single view of a window is only used if confidence >= 0.85.
- `:app` has not been compiled in the authoring environment (no Android SDK reachable); `:core` is covered by 26 tests; app sources were compile-checked against the real android.jar + API stubs + desktop Compose (see below).
