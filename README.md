# Skull Jungle 3D

> A native Android cinematic in pure Kotlin + OpenGL ES 3.0 — no game engine, no downloaded assets, everything procedural.

![Demo](docs/demo.gif)

*The reference video this app recreates — greybox terrain, abstract shapes, jungle morph, giant skull statue, three horsemen, moody fog.*

A 12-second looping cinematic that recreates a reference clip: a greybox checker terrain under a cloudy sky morphs into a lush jungle — purple flowers, instanced trees, a giant mossy skull statue with gold-trimmed shoulder armour — while three horsemen stand in the field and the light sinks into moody fog. Then it loops.

**Download the APK:** [Releases](../../releases) — `app-debug.apk` (see [v1.2.0](../../releases/tag/v1.2.0)).

---

## What's new in v1.2.0

- **Auto quality drop REMOVED** — v1.1.0 lowered the quality by itself when
  the frame time blew the budget; that was never requested. Quality
  (Rendah / Sedang / Tinggi) and target FPS (60 / 90 / 120) are now
  **manual-only** — the app never changes them on its own. The FPS counter
  still shows the real FPS (green/amber), it just doesn't act on it.
- **1 km map** — terrain 200 m → **1000 × 1000 m**, with a real procedural
  heightmap: rolling hills, valleys, gentle slopes, mounds, and a raised
  rim so the edge melts into the fog. NPCs, animals and paths all follow
  the terrain height; normals are computed once at build time.
- **Village** — a small settlement of 6 low-poly houses (walls + prism
  roofs + doors + windows + chimneys, 3 variants) on flattened ground
  at (-80, 90), each facing the village centre.
- **Dirt paths** — flat geometry strips laid on the terrain (cheap, no
  heavy mesh) linking the village, the clearing, the skull and the river
  bank; edges fade into the grass. NPCs walk *on* the paths.
- **NPCs** — 6 low-poly villagers walking the paths (leg swing + bob,
  one standing idle in the village), plus the birds, butterflies and
  deer from before.
- **River + lake** — a meandering river in the east flowing into a lake,
  carved into low ground with sandy banks; animated water (flow stripes,
  sparkle, fresnel — no expensive real reflections).
- **Everything alive, still optimal** — 6×6 chunk grid + distance LOD
  (full detail near the camera, thinned far away), frustum culling,
  fog hiding the map edge, zero per-frame allocation.

## What's new in v1.1.0

- **Immersive fullscreen** — system bars hidden, the 3D scene fills the whole screen.
- **Record / export** — the **● Rekam** button exports one 12 s loop as an MP4
  (720p/30fps, saved to `Movies/SkullJungle3D`). The FBO texture is blitted
  straight into a MediaRecorder surface — no readback, no extra render pass.
- **Better graphics** — three-stop sky gradient with a warm sun-side tint,
  layered drifting clouds, a hazy mountain ridge on the horizon, gusty grass
  sway, a sun that travels across the sky (gold morning → neutral noon →
  warm dusk), and trees with a fuller canopy that shiver gently.
- **Wider map** — terrain 120 m → 200 m, more trees/grass/flowers, chunks
  split finer so frustum culling still works.
- **Tour mode** — the **Tour** button flies the camera around the scene
  automatically; the jungle is alive with birds circling overhead,
  butterflies over the flowers, and two deer walking the clearing.
- **Target FPS 60 / 90 / 120** — the **60 FPS** button cycles the target and
  asks the system for a matching display mode (POCO X6 Pro panel is 120 Hz).
  The FPS counter turns amber while the target is missed.

## What it does

| Moment (timeline) | Scene |
|---|---|
| 0–2 s | Greybox checker terrain, cloudy sky, a tiny figure in the distance |
| 2–3.5 s | Abstract grey shapes rise — a giant sphere, two pillars, a tilted block |
| 3.5–6 s | The morph: checker fades to grass, trees and purple flowers grow in |
| 6–8 s | The skull statue is revealed — cranium, jaw, teeth, gold collar, moss |
| 8–10 s | Three low-poly horsemen fade into the field |
| 10–12 s | Light dims, fog thickens, the scene goes moody — then loops with a fade |

**Controls**

- **▶ / ❚❚** — play / pause the cinematic.
- **Drag** — orbit the camera (pauses the cinematic, exits Tour); **pinch** — zoom.
- **Speed slider** — 0.25×–2× morph speed.
- **Quality (Rendah / Sedang / Tinggi)** — render resolution + instance counts.
  Manual-only: the app never changes it by itself.
- **60 / 90 / 120 FPS** — target frame rate (requests the matching display mode).
  Manual-only, same as quality.
- **Tour** — automatic cinematic orbit; drag to take over.
- **● Rekam** — record one 12 s loop to MP4; tap again to stop early.
- **FPS counter** — live, top-right; green while the target is met, amber while it lags.

## Architecture

```
app/src/main/java/com/hozinking/skulljungle/
├── MainActivity.kt    UI: splash, FPS, play/pause, speed, quality, tour, record, touch
├── JungleRenderer.kt  GLSurfaceView.Renderer — timeline, camera, FBO, culling, tour, recording
├── VideoRecorder.kt   MediaRecorder setup + MediaStore output for the 12 s export
├── Scene.kt           procedural world: 1 km heightfield, river + lake, village, paths, NPCs, animals…
├── Mesh.kt            mesh builders (box/sphere/cylinder/cone) + VAO/instancing
└── Shaders.kt         5 GLSL ES 3.00 programs: lit, terrain, sky, water, blit (video)
```

- **One shader program** (`lit`) draws every opaque mesh. Static meshes get
  instance attributes as constants; instanced meshes get per-instance
  offset / scale / tint with `glVertexAttribDivisor`.
- **Terrain** is coloured procedurally in the fragment shader: a 2 m checker
  in greybox mode, grass with per-cell variation in jungle mode, mixed by a
  `uMorph` uniform — zero CPU cost per frame.
- **The skull statue** is assembled from ~30 primitives (ellipsoid cranium,
  jaw box, eye sockets, teeth, cheek bones, shoulder domes, gold trim
  rings, back plates). Moss is a per-vertex tint driven by the same value
  noise as the terrain, so patches look organic.
- **Camera** follows keyframed positions with smoothstep interpolation;
  a fade overlay hides the loop point.

## Optimizations

This app was built to be *as optimal as possible* for a phone GPU:

| Technique | Effect |
|---|---|
| **Instanced rendering** (`glDrawElementsInstanced`) | 24,000 grass blades, 2,000 flowers, 900 trees and 20 clouds cost a few draw calls each |
| **~60–80 draw calls total** for the whole scene | No per-object overhead (animals + NPCs are small extra draws) |
| **Frustum culling per chunk + distance LOD** | Trees/grass live in a 6×6 chunk grid over the 1 km map; off-screen chunks are skipped, far chunks draw fewer instances (near 100% / mid 55% / far 30%) |
| **FBO resolution scaling** | Low/Medium/High render at 0.6×/0.8×/1.0× into an offscreen framebuffer and `glBlitFramebuffer` upscales — real GPU savings, no shader recompile |
| **Zero allocation in the render loop** | All matrices, frustum planes and instance staging arrays are reused fields; horsemen bob and cloud drift rewrite buffers via `glBufferSubData` |
| **Fog hides the map edge** | Density tuned so the 500 m terrain edge melts into haze while the near scene stays clear |
| **Face culling on** | All primitives use verified CCW winding (box faces checked analytically, sphere/cylinder copied from the three.js layout) |
| **No textures, no assets** | Vertex colours + procedural fragment shading — the APK stays small |
| **Single small VBO per mesh, indexed** | Minimal memory bandwidth |

Measured on a POCO X6 Pro (Dimensity 8300): v1.0.0 ran 60 FPS on High.
*(Numbers are device-dependent; the counter is the honest source of truth.)*

## Reference frames

| Greybox | Skull statue | Horsemen |
|---|---|---|
| ![greybox](docs/ref-greybox.jpg) | ![skull](docs/ref-skull.jpg) | ![horsemen](docs/ref-horsemen.jpg) |

These stills are frames from the reference video the scene was built from.

## Build

```bash
./gradlew :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Requirements: JDK 17, Android SDK 34, Gradle 8.7. CI builds the APK on
every push to `main` (`.github/workflows/android.yml`) and attaches it to
the [v1.2.0 release](../../releases/tag/v1.2.0).

## Tech stack

- **Kotlin** + **OpenGL ES 3.0** (`GLSurfaceView`, custom renderer)
- No engine, no WebView, no third-party dependencies
- `minSdk 24` · `targetSdk 34`

## License

MIT — see [LICENSE](LICENSE).
