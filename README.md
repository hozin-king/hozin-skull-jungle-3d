# Skull Jungle 3D

> A native Android cinematic in pure Kotlin + OpenGL ES 3.0 — no game engine, no downloaded assets, everything procedural.

![Demo](docs/demo.gif)

*The reference video this app recreates — greybox terrain, abstract shapes, jungle morph, giant skull statue, three horsemen, moody fog.*

A 12-second looping cinematic that recreates a reference clip: a greybox checker terrain under a cloudy sky morphs into a lush jungle — purple flowers, instanced trees, a giant mossy skull statue with gold-trimmed shoulder armour — while three horsemen stand in the field and the light sinks into moody fog. Then it loops.

**Download the APK:** [Releases](../../releases) — `app-debug.apk` (see [v1.0.0](../../releases/tag/v1.0.0)).

---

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
- **Drag** — orbit the camera (pauses the cinematic); **pinch** — zoom.
- **Speed slider** — 0.25×–2× morph speed.
- **Quality (Rendah / Sedang / Tinggi)** — render resolution + instance counts.
- **FPS counter** — live, top-right.

## Architecture

```
app/src/main/java/com/hozinking/skulljungle/
├── MainActivity.kt    UI: splash, FPS, play/pause, speed, quality, touch
├── JungleRenderer.kt  GLSurfaceView.Renderer — timeline, camera, FBO, culling
├── Scene.kt           procedural world: heightfield, skull, trees, horsemen…
├── Mesh.kt            mesh builders (box/sphere/cylinder/cone) + VAO/instancing
└── Shaders.kt         3 GLSL ES 3.00 programs: lit, terrain, sky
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
| **Instanced rendering** (`glDrawElementsInstanced`) | 7,000 grass blades, 900 flowers, 150 trees and 12 clouds cost 1 draw call each |
| **~14 draw calls total** for the whole scene | No per-object overhead |
| **Frustum culling per chunk** | Grass (4 quadrants) and trees (2 halves) are skipped entirely when their bounding sphere is outside the 6 frustum planes |
| **FBO resolution scaling** | Low/Medium/High render at 0.6×/0.8×/1.0× into an offscreen framebuffer and `glBlitFramebuffer` upscales — real GPU savings, no shader recompile |
| **Zero allocation in the render loop** | All matrices, frustum planes and instance staging arrays are reused fields; horsemen bob and cloud drift rewrite buffers via `glBufferSubData` |
| **Face culling on** | All primitives use verified CCW winding (box faces checked analytically, sphere/cylinder copied from the three.js layout) |
| **No textures, no assets** | Vertex colours + procedural fragment shading — the APK stays small |
| **Single small VBO per mesh, indexed** | Minimal memory bandwidth |

Measured on a POCO X6 Pro (Dimensity 8300): see the in-app FPS counter.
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
the [v1.0.0 release](../../releases/tag/v1.0.0).

## Tech stack

- **Kotlin** + **OpenGL ES 3.0** (`GLSurfaceView`, custom renderer)
- No engine, no WebView, no third-party dependencies
- `minSdk 24` · `targetSdk 34`

## License

MIT — see [LICENSE](LICENSE).
