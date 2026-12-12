# RoomMapper

Android room scanner modelled on Apple RoomPlan: scan with the camera/depth, get a **parametric** room
(walls, doors, windows, openings, categorised furniture boxes), a 2D floor plan with dimensions, a 3D model,
multi-room structures, and export to USDZ / GLB / OBJ / SVG / DXF / JSON.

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
- Core tests (no SDK needed): `./gradlew :core:test`
- App: install Android SDK (API 35), set `ANDROID_HOME` or `local.properties`, then `./gradlew :app:installDebug`.
  Requires a device with Google Play Services for AR. Depth API devices (ToF or supported depth-from-motion) give best results.

## Known limits vs. RoomPlan
- No LiDAR: accuracy is ARCore depth quality (typically ±3–5 cm at room scale; worse on ToF-less devices).
- Closed doors are flat in the wall plane and are not detected geometrically; open doorways/passages and windows (as holes) are.
- Object categories: COCO-detector classes (chair, sofa, bed, table, toilet, TV, fridge, oven, sink) plus size heuristics (storage, table, bed, sofa, chair). No washer/dryer, bathtub, stairs, fireplace yet.
- Tall furniture flush against a wall can bias the wall plane inward.
- Multi-room: rooms scanned in one continuous AR session share a world frame; no separate-session merging yet.
- The `:app` module has not been compiled in the authoring environment (no Android SDK); the core is test-verified.
