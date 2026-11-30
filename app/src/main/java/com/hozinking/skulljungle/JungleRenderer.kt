package com.hozinking.skulljungle

import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.Surface
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The whole scene, rendered with one GLSurfaceView + OpenGL ES 3.0.
 *
 * Cinematic: a 12 s looping timeline that follows the reference video —
 * greybox checker terrain -> abstract grey shapes -> morph to jungle ->
 * skull statue reveal -> three horsemen -> dark moody fog. Dragging the
 * screen pauses the cinematic and switches to orbit control; pinch zooms.
 * Tour mode orbits the scene automatically; animals (birds, butterflies,
 * deer) live in the jungle phase.
 *
 * Recording: the scene is rendered into an FBO, so a video is just the
 * same texture blitted to a MediaRecorder surface through the same GL
 * context (EGL14 surface switch) — no readback, no extra render pass.
 *
 * Performance (the point of this app):
 *  - ~60-80 draw calls total; trees/grass/flowers/clouds are instanced
 *    (glDrawElementsInstanced), so 24,000 grass blades cost a few calls.
 *  - Grass/trees are split into a 6x6 grid of spatial chunks; each chunk's
 *    bounding sphere is tested against the 6 frustum planes every frame,
 *    off-screen chunks are skipped, and far chunks draw fewer instances
 *    (distance LOD) — the 1 km map stays cheap.
 *  - Quality Low/Med/High changes the offscreen render resolution via
 *    an FBO (glBlitFramebuffer upscales to the screen) plus instance
 *    counts — no shader recompiles, no mesh rebuilds.
 *  - Target FPS 60/90/120: the display mode is requested by the
 *    Activity. Quality and target FPS are MANUAL ONLY — the app never
 *    changes them by itself, whatever the frame time does.
 *  - Zero allocation inside onDrawFrame: every matrix, plane and
 *    staging array is a reused field.
 */
class JungleRenderer(
    private val onFps: (Int) -> Unit,
    private val onFade: (Float) -> Unit,
    private val onRecordEvent: (RecordEvent) -> Unit = {}
) : GLSurfaceView.Renderer {

    enum class RecordEvent { STARTED, STOPPED, FAILED }

    enum class Quality(
        val renderScale: Float, val trees: Int, val grass: Int,
        val flowers: Int, val clouds: Int
    ) {
        LOW(0.60f, 300, 6000, 500, 12),
        MEDIUM(0.80f, 600, 14000, 1200, 16),
        HIGH(1.00f, 900, 24000, 2000, 20)
    }

    companion object {
        const val LOOP = 12f
        const val REC_WIDTH = 1280
        const val REC_HEIGHT = 720
        const val REC_FPS = 30
    }

    // ---- Public state (driven by the Activity) ----
    @Volatile var playing = true
    @Volatile var speed = 1f
    @Volatile var quality = Quality.MEDIUM
    @Volatile var tour = false
    @Volatile var targetFps = 60

    // ---- Timeline / camera ----
    private var time = 0f
    private var morph = 0f
    private var dark = 0f
    private var cloudClock = 0f // never wraps, so cloud drift has no pop at loop
    private var tourYaw = 0f
    private var animalClock = 0f // never wraps, animals keep moving across loops

    private data class Key(val t: Float, val px: Float, val py: Float, val pz: Float,
                           val lx: Float, val ly: Float, val lz: Float)
    private val keys = arrayOf(
        Key(0f, 12f, 5f, 30f, 0f, 2f, -6f),
        Key(2f, 6f, 4.5f, 20f, 0f, 5f, -16f),
        Key(3.5f, -6f, 6f, 16f, 0f, 4f, -18f),
        Key(6f, -10f, 9f, 12f, 0f, 5f, -24f),
        Key(8f, 10f, 4f, -4f, 0f, 5f, -26f),
        Key(10f, 14f, 5f, 10f, 0f, 2f, -2f),
        Key(12f, -8f, 8f, 20f, 0f, 4f, -20f)
    )

    // Orbit camera (takes over when the user drags).
    private var orbitYaw = 0f
    private var orbitPitch = 0.35f
    private var orbitRadius = 26f
    private val orbitTarget = floatArrayOf(0f, 3f, -10f)
    private val camPos = FloatArray(3)
    private val camLook = FloatArray(3)

    // ---- Reused math scratch (never reallocated) ----
    private val mProj = FloatArray(16)
    private val mView = FloatArray(16)
    private val mVP = FloatArray(16)
    private val mModel = FloatArray(16)
    private val mMVP = FloatArray(16)
    private val frustum = FloatArray(24) // 6 planes x (a,b,c,d)
    private val sunDirN = FloatArray(3)
    private val sunColor = FloatArray(3)
    private val ambient = FloatArray(3)
    private val fogColor = FloatArray(3)
    private val zenith = FloatArray(3)
    private val midSky = FloatArray(3)
    private val horizon = FloatArray(3)
    private val warmSky = FloatArray(3)
    private val tmpColor = FloatArray(3)

    // ---- GL objects ----
    private var lit: Shaders.Program? = null
    private var terrainProg: Shaders.Program? = null
    private var skyProg: Shaders.Program? = null
    private var waterProg: Shaders.Program? = null
    private var blitProg: Shaders.Program? = null
    private var terrainMesh: GlMesh? = null
    private var skyMesh: GlMesh? = null
    private var mountainsMesh: GlMesh? = null
    private var waterMesh: GlMesh? = null
    private var pathMesh: GlMesh? = null
    private var skullMesh: GlMesh? = null
    private var figureMesh: GlMesh? = null
    private var greySphereMesh: GlMesh? = null
    private var greyPillarMesh: GlMesh? = null
    private var greyBlockMesh: GlMesh? = null
    private var horsemanMesh: GlMesh? = null
    private var cloudMesh: GlMesh? = null
    private var flowerMesh: GlMesh? = null
    private var birdMesh: GlMesh? = null
    private var butterflyMesh: GlMesh? = null
    private var deerStagMesh: GlMesh? = null
    private var deerDoeMesh: GlMesh? = null
    private val houseMeshes = arrayOfNulls<GlMesh>(3)
    private val npcBodyMeshes = arrayOfNulls<GlMesh>(3)
    private var npcLegMesh: GlMesh? = null

    private class Chunk(val mesh: GlMesh, val cx: Float, val cy: Float, val cz: Float,
                        val r: Float, val count: Int)
    private val treeChunks = ArrayList<Chunk>()
    private val grassChunks = ArrayList<Chunk>()
    private var treeTotal = 1
    private var grassTotal = 1

    // Per-frame instance updates (horsemen bob, cloud drift) — reused arrays.
    private val horseBase = FloatArray(3 * 7)
    private val horseNow = FloatArray(3 * 7)
    private val cloudBase = FloatArray(20 * 7)
    private val cloudNow = FloatArray(20 * 7)

    // Animal flight paths — computed once, never reallocated per frame.
    private val birds = Scene.birds()
    private val butterflies = Scene.butterflySpots()
    private val deer = Scene.deer()
    private val npcs = Scene.npcs()
    private val houses = Scene.houses()
    private val pathPose = FloatArray(3)

    // ---- Video recording (MediaRecorder surface via EGL14) ----
    @Volatile var recordSurface: Surface? = null // set by requestStartRecording
    @Volatile var recordStopRequested = false
    @Volatile var recordAbort = false // Activity is tearing down; clean up silently
    var recordFailure = ""
        private set
    private var recording = false
    private var encDisplay: android.opengl.EGLDisplay? = null
    private var encSurface: android.opengl.EGLSurface? = null
    private var blitVao = 0
    private var blitVbo = 0
    private var recStartNanos = 0L
    private var recElapsed = 0f
    private var lastSubmitNanos = 0L
    private var visibleFade = 1f

    // ---- FBO for resolution scaling ----
    private var fbo = 0
    private var fboTex = 0
    private var fboDepth = 0
    private var fboW = 0
    private var fboH = 0
    private var surfW = 0
    private var surfH = 0

    // ---- FPS accounting ----
    private var lastNanos = 0L
    private var fpsFrames = 0
    private var fpsAccum = 0f
    private var lastFadeSent = -1f

    // ================= GLSurfaceView.Renderer =================

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glCullFace(GLES30.GL_BACK)
        GLES30.glFrontFace(GLES30.GL_CCW)
        GLES30.glClearColor(0.6f, 0.7f, 0.84f, 1f)
        fbo = 0 // GL objects are gone after a context loss; rebuild lazily.
        fboW = 0; fboH = 0
        // Any in-flight recording is dead with the old context.
        recording = false
        recordSurface = null
        recordStopRequested = false
        encSurface = null
        encDisplay = null
        blitVao = 0; blitVbo = 0

        lit = Shaders.lit()
        terrainProg = Shaders.terrain()
        skyProg = Shaders.sky()
        waterProg = Shaders.water()
        blitProg = Shaders.blit()

        terrainMesh = GlMesh.upload(Scene.buildTerrain())
        skyMesh = GlMesh.upload(Scene.buildSkyDome())
        mountainsMesh = GlMesh.upload(Scene.buildMountains())
        waterMesh = GlMesh.upload(Scene.buildWater())
        pathMesh = GlMesh.upload(Scene.buildPaths())
        skullMesh = GlMesh.upload(Scene.buildSkull())
        figureMesh = GlMesh.upload(Scene.buildFigure())
        greySphereMesh = GlMesh.upload(Scene.buildGreySphere())
        greyPillarMesh = GlMesh.upload(Scene.buildGreyPillar())
        greyBlockMesh = GlMesh.upload(Scene.buildGreyBlock())
        horsemanMesh = GlMesh.upload(Scene.buildHorseman(), Scene.packInstances(Scene.horsemen()))
        cloudMesh = GlMesh.upload(Scene.buildCloud(), Scene.packInstances(Scene.cloudPlacements(20)))
        flowerMesh = GlMesh.upload(Scene.buildFlower(), Scene.packInstances(Scene.flowerPlacements(2000)))
        birdMesh = GlMesh.upload(Scene.buildBird())
        butterflyMesh = GlMesh.upload(Scene.buildButterfly())
        deerStagMesh = GlMesh.upload(Scene.buildDeer(true))
        deerDoeMesh = GlMesh.upload(Scene.buildDeer(false))
        for (v in 0 until 3) {
            houseMeshes[v] = GlMesh.upload(Scene.buildHouse(v))
            npcBodyMeshes[v] = GlMesh.upload(Scene.buildNpcBody(v))
        }
        npcLegMesh = GlMesh.upload(Scene.buildNpcLeg())

        // Trees + grass: 6x6 grid of chunks over the 1 km map, so frustum
        // culling and distance LOD stay fine-grained.
        treeChunks.clear()
        val trees = Scene.treePlacements(900)
        treeTotal = trees.size.coerceAtLeast(1)
        treeChunks += makeChunks(Scene.buildTree(), trees)
        grassChunks.clear()
        val grass = Scene.grassPlacements(24000)
        grassTotal = grass.size.coerceAtLeast(1)
        grassChunks += makeChunks(Scene.buildGrass(), grass)

        Scene.packInstances(Scene.horsemen()).copyInto(horseBase)
        Scene.packInstances(Scene.cloudPlacements(20)).copyInto(cloudBase)
    }

    private fun dist2(x: Float, z: Float) = x * x + z * z

    /** Split [list] into a 6x6 grid of chunks over the 1 km map. */
    private fun makeChunks(data: MeshData, list: List<Scene.Placement>): List<Chunk> {
        val cells = 6
        val size = Scene.TERRAIN_SIZE / cells
        val buckets = Array(cells * cells) { ArrayList<Scene.Placement>() }
        for (p in list) {
            val ix = ((p.x + Scene.TERRAIN_SIZE / 2f) / size).toInt().coerceIn(0, cells - 1)
            val iz = ((p.z + Scene.TERRAIN_SIZE / 2f) / size).toInt().coerceIn(0, cells - 1)
            buckets[ix + iz * cells] += p
        }
        val out = ArrayList<Chunk>()
        for (iz in 0 until cells) {
            for (ix in 0 until cells) {
                val cell = buckets[ix + iz * cells]
                if (cell.isEmpty()) continue
                val cx = -Scene.TERRAIN_SIZE / 2f + (ix + 0.5f) * size
                val cz = -Scene.TERRAIN_SIZE / 2f + (iz + 0.5f) * size
                var cy = 0f
                for (p in cell) cy += p.y
                cy /= cell.size
                val r = size * 0.75f + 12f
                out += Chunk(GlMesh.upload(data, Scene.packInstances(cell)), cx, cy, cz, r, cell.size)
            }
        }
        return out
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfW = width
        surfH = height
        fboW = 0 // force FBO rebuild at the new size
    }

    override fun onDrawFrame(gl: GL10?) {
        val now = System.nanoTime()
        val dt = if (lastNanos == 0L) 0.016f else ((now - lastNanos) / 1e9f).coerceIn(0.001f, 0.05f)
        lastNanos = now
        updateTimeline(dt)
        updateCamera(dt)
        updateLighting()

        val rw = (surfW * quality.renderScale).toInt().coerceAtLeast(2)
        val rh = (surfH * quality.renderScale).toInt().coerceAtLeast(2)
        ensureFbo(rw, rh)

        // ---- Render the scene into the FBO ----
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glViewport(0, 0, fboW, fboH)
        GLES30.glClearColor(fogColor[0], fogColor[1], fogColor[2], 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        Matrix.perspectiveM(mProj, 0, 55f, fboW.toFloat() / fboH, 0.5f, 1500f)
        Matrix.setLookAtM(mView, 0,
            camPos[0], camPos[1], camPos[2],
            camLook[0], camLook[1], camLook[2], 0f, 1f, 0f)
        Matrix.multiplyMM(mVP, 0, mProj, 0, mView, 0)
        extractFrustum()

        drawSky()
        drawMountains()
        drawTerrain()
        drawGreyShapes()
        drawSkull()
        drawTrees()
        drawGrass()
        drawFlowers()
        drawHorsemen()
        drawFigure()
        drawHouses()
        drawPaths()
        drawNpcs()
        drawWater()
        drawClouds()
        drawAnimals()

        // ---- Upscale the FBO to the screen ----
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, fbo)
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, surfW, surfH)
        GLES30.glBlitFramebuffer(0, 0, fboW, fboH, 0, 0, surfW, surfH,
            GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_LINEAR)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        // ---- Video recording: same FBO texture, second surface ----
        handleRecordFrame(dt, now)

        // ---- FPS + loop fade (throttled callbacks) ----
        fpsFrames++
        fpsAccum += dt
        if (fpsAccum >= 0.5f) {
            onFps((fpsFrames / fpsAccum).toInt())
            fpsFrames = 0
            fpsAccum = 0f
        }
        visibleFade = minOf(
            Scene.smoothstep(0f, 0.7f, time),
            1f - Scene.smoothstep(11.3f, 12f, time)
        )
        val fade = 1f - visibleFade
        if (kotlin.math.abs(fade - lastFadeSent) > 0.02f) {
            lastFadeSent = fade
            onFade(fade)
        }
    }

    // ================= Timeline / camera / lighting =================

    private fun updateTimeline(dt: Float) {
        if (playing) {
            time += dt * speed
            if (time >= LOOP) time -= LOOP
            cloudClock += dt * speed
            animalClock += dt * speed
        }
        morph = Scene.smoothstep(3.5f, 6f, time)
        dark = Scene.smoothstep(9.5f, 12f, time)
    }

    private fun updateCamera(dt: Float) {
        if (tour) {
            // Slow cinematic orbit: ~45 s per revolution, gentle height swell.
            // Radius breathes 30..80 m and the look point drifts between the
            // clearing and the village, so the tour shows the whole 1 km map.
            tourYaw += dt * (2f * PI.toFloat() / 45f)
            val r = 55f + 25f * sin(animalClock * 0.05f)
            val h = 10f + 6f * sin(animalClock * 0.07f)
            camPos[0] = sin(tourYaw) * r
            camPos[1] = h
            camPos[2] = -10f + cos(tourYaw) * r
            val w = sin(animalClock * 0.05f) * 0.5f + 0.5f
            camLook[0] = -60f * w
            camLook[1] = 4.5f + 1.5f * w
            camLook[2] = -12f + 72f * w
            return
        }
        if (playing) {
            // Find the keyframe segment and smoothstep between the two keys.
            var i = 0
            while (i < keys.size - 2 && time >= keys[i + 1].t) i++
            val a = keys[i]
            val b = keys[i + 1]
            val u = Scene.smoothstep(a.t, b.t, time)
            camPos[0] = a.px + (b.px - a.px) * u
            camPos[1] = a.py + (b.py - a.py) * u
            camPos[2] = a.pz + (b.pz - a.pz) * u
            camLook[0] = a.lx + (b.lx - a.lx) * u
            camLook[1] = a.ly + (b.ly - a.ly) * u
            camLook[2] = a.lz + (b.lz - a.lz) * u
        } else {
            // Orbit around the jungle centre.
            val cp = cos(orbitPitch)
            camPos[0] = orbitTarget[0] + sin(orbitYaw) * cp * orbitRadius
            camPos[1] = orbitTarget[1] + sin(orbitPitch) * orbitRadius
            camPos[2] = orbitTarget[2] + cos(orbitYaw) * cp * orbitRadius
            camLook[0] = orbitTarget[0]
            camLook[1] = orbitTarget[1]
            camLook[2] = orbitTarget[2]
        }
    }

    private fun updateLighting() {
        // The sun drifts across the sky over the loop: warm gold in the
        // morning, neutral at noon, warm dusk before the dark finale.
        val az = -0.2f + (time / LOOP) * 0.45f
        val el = 0.85f
        val ce = cos(el)
        sunDirN[0] = sin(az) * ce
        sunDirN[1] = sin(el)
        sunDirN[2] = cos(az) * ce
        lerp3(tmpColor, floatArrayOf(1.10f, 0.82f, 0.55f), floatArrayOf(1.05f, 0.98f, 0.88f),
            Scene.smoothstep(2f, 5f, time))
        lerp3(sunColor, tmpColor, floatArrayOf(1.00f, 0.68f, 0.42f), Scene.smoothstep(7f, 9.5f, time))
        lerp3(sunColor, sunColor, floatArrayOf(0.42f, 0.48f, 0.68f), dark)
        lerp3(ambient, floatArrayOf(0.34f, 0.37f, 0.42f), floatArrayOf(0.13f, 0.14f, 0.19f), dark)
        lerp3(fogColor, floatArrayOf(0.60f, 0.70f, 0.84f), floatArrayOf(0.07f, 0.08f, 0.11f), dark)
        lerp3(zenith, floatArrayOf(0.22f, 0.48f, 0.86f), floatArrayOf(0.04f, 0.05f, 0.09f), dark)
        lerp3(midSky, floatArrayOf(0.48f, 0.66f, 0.88f), floatArrayOf(0.08f, 0.09f, 0.14f), dark)
        lerp3(horizon, floatArrayOf(0.74f, 0.82f, 0.92f), floatArrayOf(0.15f, 0.13f, 0.17f), dark)
        lerp3(warmSky, floatArrayOf(0.55f, 0.35f, 0.12f), floatArrayOf(0.02f, 0.02f, 0.03f), dark)
    }

    private fun lerp3(out: FloatArray, a: FloatArray, b: FloatArray, t: Float) {
        out[0] = a[0] + (b[0] - a[0]) * t
        out[1] = a[1] + (b[1] - a[1]) * t
        out[2] = a[2] + (b[2] - a[2]) * t
    }

    // ================= Interaction API (called from the Activity) =================

    /** First drag switches from cinematic to orbit; later drags orbit. */
    fun onUserDrag(dx: Float, dy: Float) {
        if (tour) {
            // Leave tour mode and seed the orbit from the current camera.
            tour = false
            val ox = camPos[0] - orbitTarget[0]
            val oy = camPos[1] - orbitTarget[1]
            val oz = camPos[2] - orbitTarget[2]
            orbitRadius = sqrt(ox * ox + oy * oy + oz * oz).coerceIn(8f, 400f)
            orbitYaw = atan2(ox, oz)
            orbitPitch = asin((oy / orbitRadius).coerceIn(-1f, 1f))
            playing = false
        }
        if (playing) {
            // Seed the orbit from the current cinematic camera.
            val ox = camPos[0] - orbitTarget[0]
            val oy = camPos[1] - orbitTarget[1]
            val oz = camPos[2] - orbitTarget[2]
            orbitRadius = sqrt(ox * ox + oy * oy + oz * oz).coerceIn(8f, 400f)
            orbitYaw = atan2(ox, oz)
            orbitPitch = asin((oy / orbitRadius).coerceIn(-1f, 1f))
            playing = false
        }
        orbitYaw -= dx * 0.005f
        orbitPitch = (orbitPitch + dy * 0.005f).coerceIn(0.08f, 1.35f)
    }

    fun onUserPinch(factor: Float) {
        if (playing || tour) onUserDrag(0f, 0f) // same switch as a drag
        orbitRadius = (orbitRadius / factor).coerceIn(8f, 400f)
    }

    /** Start recording the 12 s loop to [surface] (from MediaRecorder). */
    fun requestStartRecording(surface: Surface) {
        if (recording) return
        time = 0f
        playing = true
        recordSurface = surface
        recordStopRequested = false
        recordAbort = false
    }

    /** Stop recording after the current frame (or immediately if aborting). */
    fun requestStopRecording() {
        recordStopRequested = true
    }

    /** The Activity is going away: drop the recording silently, no callback. */
    fun abortRecording() {
        recordAbort = true
        recordStopRequested = true
    }

    // ================= Frustum culling =================

    /** Extract the 6 frustum planes from the view-projection matrix. */
    private fun extractFrustum() {
        val m = mVP
        // Each plane: (a, b, c, d), normalised.
        fun setPlane(i: Int, a: Float, b: Float, c: Float, d: Float) {
            val l = sqrt(a * a + b * b + c * c)
            frustum[i * 4] = a / l
            frustum[i * 4 + 1] = b / l
            frustum[i * 4 + 2] = c / l
            frustum[i * 4 + 3] = d / l
        }
        setPlane(0, m[3] + m[0], m[7] + m[4], m[11] + m[8], m[15] + m[12]) // left
        setPlane(1, m[3] - m[0], m[7] - m[4], m[11] - m[8], m[15] - m[12]) // right
        setPlane(2, m[3] + m[1], m[7] + m[5], m[11] + m[9], m[15] + m[13]) // bottom
        setPlane(3, m[3] - m[1], m[7] - m[5], m[11] - m[9], m[15] - m[13]) // top
        setPlane(4, m[3] + m[2], m[7] + m[6], m[11] + m[10], m[15] + m[14]) // near
        setPlane(5, m[3] - m[2], m[7] - m[6], m[11] - m[10], m[15] - m[14]) // far
    }

    private fun sphereVisible(x: Float, y: Float, z: Float, r: Float): Boolean {
        for (i in 0 until 6) {
            val d = frustum[i * 4] * x + frustum[i * 4 + 1] * y +
                frustum[i * 4 + 2] * z + frustum[i * 4 + 3]
            if (d < -r) return false
        }
        return true
    }

    // ================= FBO =================

    private fun ensureFbo(w: Int, h: Int) {
        if (fbo != 0 && w == fboW && h == fboH) return
        deleteFbo()
        val fb = IntArray(1)
        val tx = IntArray(1)
        val rb = IntArray(1)
        GLES30.glGenFramebuffers(1, fb, 0)
        GLES30.glGenTextures(1, tx, 0)
        GLES30.glGenRenderbuffers(1, rb, 0)
        fbo = fb[0]; fboTex = tx[0]; fboDepth = rb[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, fboTex, 0)
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, fboDepth)
        GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT24, w, h)
        GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT,
            GLES30.GL_RENDERBUFFER, fboDepth)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, 0)
        fboW = w; fboH = h
    }

    private fun deleteFbo() {
        if (fbo != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            GLES30.glDeleteTextures(1, intArrayOf(fboTex), 0)
            GLES30.glDeleteRenderbuffers(1, intArrayOf(fboDepth), 0)
            fbo = 0
        }
    }

    // ================= Draw helpers =================

    private fun makeChunk(data: MeshData, list: List<Scene.Placement>): Chunk {
        var cx = 0f; var cy = 0f; var cz = 0f
        for (p in list) { cx += p.x; cy += p.y; cz += p.z }
        val n = list.size.coerceAtLeast(1)
        cx /= n; cy /= n; cz /= n
        var r = 0f
        for (p in list) {
            val dx = p.x - cx; val dy = p.y - cy; val dz = p.z - cz
            val d = sqrt(dx * dx + dy * dy + dz * dz) + p.scale * 2f
            if (d > r) r = d
        }
        return Chunk(GlMesh.upload(data, Scene.packInstances(list)), cx, cy, cz, r, list.size)
    }

    private fun identity(out: FloatArray) {
        for (i in 0 until 16) out[i] = 0f
        out[0] = 1f; out[5] = 1f; out[10] = 1f; out[15] = 1f
    }

    private fun useLit(model: FloatArray, sway: Float) {
        val p = lit ?: return
        GLES30.glUseProgram(p.id)
        Matrix.multiplyMM(mMVP, 0, mVP, 0, model, 0)
        GLES30.glUniformMatrix4fv(p.u("uMVP"), 1, false, mMVP, 0)
        GLES30.glUniformMatrix4fv(p.u("uModel"), 1, false, model, 0)
        GLES30.glUniform3f(p.u("uSunDir"), sunDirN[0], sunDirN[1], sunDirN[2])
        GLES30.glUniform3f(p.u("uSunColor"), sunColor[0], sunColor[1], sunColor[2])
        GLES30.glUniform3f(p.u("uAmbient"), ambient[0], ambient[1], ambient[2])
        GLES30.glUniform3f(p.u("uCamPos"), camPos[0], camPos[1], camPos[2])
        GLES30.glUniform1f(p.u("uTime"), time)
        GLES30.glUniform1f(p.u("uSway"), sway)
        GLES30.glUniform3f(p.u("uFogColor"), fogColor[0], fogColor[1], fogColor[2])
        GLES30.glUniform1f(p.u("uFogDensity"), 0.0030f + dark * 0.0205f)
    }

    private fun drawSky() {
        val p = skyProg ?: return
        GLES30.glUseProgram(p.id)
        identity(mModel)
        Matrix.translateM(mModel, 0, camPos[0], camPos[1], camPos[2])
        Matrix.scaleM(mModel, 0, 1200f, 1200f, 1200f)
        Matrix.multiplyMM(mMVP, 0, mVP, 0, mModel, 0)
        GLES30.glUniformMatrix4fv(p.u("uMVP"), 1, false, mMVP, 0)
        GLES30.glUniform3f(p.u("uZenith"), zenith[0], zenith[1], zenith[2])
        GLES30.glUniform3f(p.u("uMid"), midSky[0], midSky[1], midSky[2])
        GLES30.glUniform3f(p.u("uHorizon"), horizon[0], horizon[1], horizon[2])
        GLES30.glUniform3f(p.u("uSunDir"), sunDirN[0], sunDirN[1], sunDirN[2])
        GLES30.glUniform3f(p.u("uSunColor"), sunColor[0], sunColor[1], sunColor[2])
        GLES30.glUniform3f(p.u("uWarm"), warmSky[0], warmSky[1], warmSky[2])
        GLES30.glDepthMask(false)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        // The dome is pinned to the far plane (depth exactly 1.0), so the
        // depth test must accept "equal" or the sky is discarded.
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        skyMesh?.draw()
        GLES30.glDepthFunc(GLES30.GL_LESS)
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glDepthMask(true)
    }

    private fun drawMountains() {
        identity(mModel)
        useLit(mModel, 0f)
        mountainsMesh?.draw()
    }

    private fun drawTerrain() {
        val p = terrainProg ?: return
        GLES30.glUseProgram(p.id)
        identity(mModel)
        Matrix.multiplyMM(mMVP, 0, mVP, 0, mModel, 0)
        GLES30.glUniformMatrix4fv(p.u("uMVP"), 1, false, mMVP, 0)
        GLES30.glUniformMatrix4fv(p.u("uModel"), 1, false, mModel, 0)
        GLES30.glUniform3f(p.u("uSunDir"), sunDirN[0], sunDirN[1], sunDirN[2])
        GLES30.glUniform3f(p.u("uSunColor"), sunColor[0], sunColor[1], sunColor[2])
        GLES30.glUniform3f(p.u("uAmbient"), ambient[0], ambient[1], ambient[2])
        GLES30.glUniform3f(p.u("uCamPos"), camPos[0], camPos[1], camPos[2])
        GLES30.glUniform1f(p.u("uMorph"), morph)
        GLES30.glUniform3f(p.u("uFogColor"), fogColor[0], fogColor[1], fogColor[2])
        GLES30.glUniform1f(p.u("uFogDensity"), 0.0030f + dark * 0.0205f)
        terrainMesh?.draw()
    }

    private fun drawGreyShapes() {
        // Scale in at t 1.5..2.2, shrink away as the jungle morphs in.
        val sIn = Scene.smoothstep(1.5f, 2.2f, time)
        val sOut = 1f - Scene.smoothstep(4.5f, 6f, time)
        val s = sIn * sOut
        if (s <= 0.01f) return
        // Giant sphere.
        identity(mModel)
        Matrix.translateM(mModel, 0, 0f, Scene.heightAt(0f, -18f) + 6f, -18f)
        Matrix.scaleM(mModel, 0, 6f * s, 6f * s, 6f * s)
        useLit(mModel, 0f)
        greySphereMesh?.draw()
        // Two pillars.
        for (sx in floatArrayOf(-14f, 14f)) {
            identity(mModel)
            Matrix.translateM(mModel, 0, sx, Scene.heightAt(sx, -20f) + 7f, -20f)
            Matrix.scaleM(mModel, 0, 2f * s, 14f * s, 2f * s)
            useLit(mModel, 0f)
            greyPillarMesh?.draw()
        }
        // Tilted block.
        identity(mModel)
        Matrix.translateM(mModel, 0, 8f, Scene.heightAt(8f, -14f) + 1.5f, -14f)
        Matrix.rotateM(mModel, 0, 30f, 0f, 1f, 0f)
        Matrix.scaleM(mModel, 0, 4f * s, 3f * s, 4f * s)
        useLit(mModel, 0f)
        greyBlockMesh?.draw()
    }

    private fun drawSkull() {
        val grow = Scene.smoothstep(5f, 6.5f, time)
        if (grow <= 0.01f) return
        identity(mModel)
        Matrix.translateM(mModel, 0, 0f, Scene.heightAt(0f, -24f) - 0.2f, -24f)
        Matrix.scaleM(mModel, 0, grow, grow, grow)
        useLit(mModel, 0f)
        skullMesh?.draw()
    }

    private fun drawTrees() {
        identity(mModel)
        useLit(mModel, 0.25f) // canopies shiver gently in the wind
        for (c in treeChunks) {
            if (!sphereVisible(c.cx, c.cy, c.cz, c.r)) continue
            c.mesh.drawInstanced(lodCount(c, quality.trees, treeTotal))
        }
    }

    private fun drawGrass() {
        identity(mModel)
        useLit(mModel, 1f) // sway on
        val grow = morph
        for (c in grassChunks) {
            if (!sphereVisible(c.cx, c.cy, c.cz, c.r)) continue
            val n = (lodCount(c, quality.grass, grassTotal).toFloat() * grow).toInt()
            c.mesh.drawInstanced(n)
        }
    }

    /**
     * Distance LOD for a chunk: the quality cap is spread over chunks in
     * proportion to their instance counts, then thinned with distance
     * (instances are in random order, so the first N are a fair subsample).
     */
    private fun lodCount(c: Chunk, cap: Int, total: Int): Int {
        val dx = c.cx - camPos[0]
        val dy = c.cy - camPos[1]
        val dz = c.cz - camPos[2]
        val d = sqrt(dx * dx + dy * dy + dz * dz)
        val factor = if (d < 200f) 1f else if (d < 450f) 0.55f else 0.3f
        return (cap.toFloat() * c.count / total * factor).toInt()
    }

    private fun drawFlowers() {
        identity(mModel)
        useLit(mModel, 0f)
        flowerMesh?.drawInstanced((quality.flowers.toFloat() * morph).toInt())
    }

    private fun drawHorsemen() {
        // Bob in place; the instance buffer is rewritten every frame
        // from the reused horseNow array (no allocation).
        val appear = Scene.smoothstep(7.5f, 8.5f, time)
        if (appear <= 0.01f) return
        for (i in 0 until 3) {
            val o = i * 7
            horseNow[o] = horseBase[o]
            horseNow[o + 1] = horseBase[o + 1] + sin(time * 2.2f + i * 2.1f) * 0.06f
            horseNow[o + 2] = horseBase[o + 2]
            horseNow[o + 3] = horseBase[o + 3] * appear
            horseNow[o + 4] = horseBase[o + 4]
            horseNow[o + 5] = horseBase[o + 5]
            horseNow[o + 6] = horseBase[o + 6]
        }
        horsemanMesh?.updateInstances(horseNow)
        identity(mModel)
        useLit(mModel, 0f)
        horsemanMesh?.drawInstanced(3)
    }

    private fun drawFigure() {
        val s = 1f - Scene.smoothstep(1.5f, 3f, time)
        if (s <= 0.01f) return
        identity(mModel)
        Matrix.translateM(mModel, 0, 0f, Scene.heightAt(0f, 4f), 4f)
        Matrix.scaleM(mModel, 0, s, s, s)
        useLit(mModel, 0f)
        figureMesh?.draw()
    }

    /** The village: 6 houses around the clearing, each facing the centre. */
    private fun drawHouses() {
        val s = Scene.smoothstep(0.3f, 0.8f, morph)
        if (s <= 0.01f) return
        for (h in houses) {
            identity(mModel)
            Matrix.translateM(mModel, 0, h.x, Scene.heightAt(h.x, h.z), h.z)
            Matrix.rotateM(mModel, 0, Math.toDegrees(h.yaw.toDouble()).toFloat(), 0f, 1f, 0f)
            Matrix.scaleM(mModel, 0, s, s, s)
            useLit(mModel, 0f)
            houseMeshes[h.variant]?.draw()
        }
    }

    /** Dirt paths: one flat strip mesh following the terrain. */
    private fun drawPaths() {
        identity(mModel)
        useLit(mModel, 0f)
        pathMesh?.draw()
    }

    /** NPCs walking the paths (one idle in the village), following the terrain. */
    private fun drawNpcs() {
        val s = Scene.smoothstep(0.3f, 0.8f, morph)
        if (s <= 0.01f) return
        val t = animalClock
        for (npc in npcs) {
            val x: Float
            val z: Float
            val yaw: Float
            val stepPhase: Float
            if (npc.idle) {
                x = Scene.VILLAGE_X + 2f
                z = Scene.VILLAGE_Z + 6f
                yaw = t * 0.25f
                stepPhase = 0f
            } else {
                val len = Scene.pathLength(npc.path)
                val travelled = npc.offset + t * npc.speed
                val forward: Boolean
                val d: Float
                if (Scene.PATHS[npc.path].closed) {
                    d = travelled
                    forward = true
                } else {
                    // Out-and-back: ping-pong along the path.
                    val period = 2f * len
                    val dd = ((travelled % period) + period) % period
                    if (dd <= len) {
                        d = dd
                        forward = true
                    } else {
                        d = 2f * len - dd
                        forward = false
                    }
                }
                Scene.pathPose(npc.path, d, pathPose)
                x = pathPose[0]
                z = pathPose[1]
                yaw = pathPose[2] + if (forward) 0f else PI.toFloat()
                stepPhase = t * npc.speed * 3.5f
            }
            val y = Scene.heightAt(x, z)
            val bob = abs(sin(stepPhase)) * 0.05f
            val swing = sin(stepPhase) * 0.5f
            val hipY = y + 0.82f + bob
            // Body (torso + head + hat), pivoting at the hip.
            identity(mModel)
            Matrix.translateM(mModel, 0, x, hipY, z)
            Matrix.rotateM(mModel, 0, Math.toDegrees(yaw.toDouble()).toFloat(), 0f, 1f, 0f)
            Matrix.scaleM(mModel, 0, s, s, s)
            useLit(mModel, 0f)
            npcBodyMeshes[npc.variant]?.draw()
            // Legs: swing opposite each other around their hip pivots.
            for (side in floatArrayOf(-0.09f, 0.09f)) {
                val sw = if (side < 0f) swing else -swing
                identity(mModel)
                Matrix.translateM(mModel, 0, x, hipY, z)
                Matrix.rotateM(mModel, 0, Math.toDegrees(yaw.toDouble()).toFloat(), 0f, 1f, 0f)
                Matrix.translateM(mModel, 0, side, 0f, 0f)
                Matrix.rotateM(mModel, 0, Math.toDegrees(sw.toDouble()).toFloat(), 1f, 0f, 0f)
                Matrix.scaleM(mModel, 0, s, s, s)
                useLit(mModel, 0f)
                npcLegMesh?.draw()
            }
        }
    }

    /** River + lake: one transparent draw, flow stripes + sparkle, no reflections. */
    private fun drawWater() {
        val p = waterProg ?: return
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(p.id)
        identity(mModel)
        Matrix.multiplyMM(mMVP, 0, mVP, 0, mModel, 0)
        GLES30.glUniformMatrix4fv(p.u("uMVP"), 1, false, mMVP, 0)
        GLES30.glUniformMatrix4fv(p.u("uModel"), 1, false, mModel, 0)
        GLES30.glUniform3f(p.u("uCamPos"), camPos[0], camPos[1], camPos[2])
        GLES30.glUniform1f(p.u("uTime"), animalClock)
        GLES30.glUniform3f(p.u("uFogColor"), fogColor[0], fogColor[1], fogColor[2])
        GLES30.glUniform1f(p.u("uFogDensity"), 0.0030f + dark * 0.0205f)
        waterMesh?.draw()
        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun drawClouds() {
        // Drift +x, wrap around; low layer drifts slower than the high one.
        // Instance buffer rewritten every frame.
        for (i in 0 until quality.clouds) {
            val o = i * 7
            val drift = if (cloudBase[o + 1] < 24f) 0.3f else 0.5f
            var x = cloudBase[o] + cloudClock * drift
            x = ((x + 480f) % 960f + 960f) % 960f - 480f
            cloudNow[o] = x
            cloudNow[o + 1] = cloudBase[o + 1]
            cloudNow[o + 2] = cloudBase[o + 2]
            cloudNow[o + 3] = cloudBase[o + 3]
            cloudNow[o + 4] = cloudBase[o + 4]
            cloudNow[o + 5] = cloudBase[o + 5]
            cloudNow[o + 6] = cloudBase[o + 6]
        }
        cloudMesh?.updateInstances(cloudNow)
        identity(mModel)
        useLit(mModel, 0f)
        cloudMesh?.drawInstanced(quality.clouds)
    }

    /** Birds, butterflies and deer — only once the jungle has morphed in. */
    private fun drawAnimals() {
        val s = Scene.smoothstep(0.3f, 0.8f, morph)
        if (s <= 0.01f) return
        val t = animalClock
        // Birds: circling high above, banked into the turn.
        for (b in birds) {
            val a = b.phase + t * b.speed
            val x = cos(a) * b.radius
            val z = -10f + sin(a) * b.radius
            val y = b.height + sin(t * 0.7f + b.phase) * 0.8f
            val yaw = Math.toDegrees(atan2(-sin(a).toDouble(), cos(a).toDouble())).toFloat()
            identity(mModel)
            Matrix.translateM(mModel, 0, x, y, z)
            Matrix.rotateM(mModel, 0, yaw, 0f, 1f, 0f)
            Matrix.rotateM(mModel, 0, 14f, 0f, 0f, 1f) // bank
            Matrix.scaleM(mModel, 0, b.scale * s, b.scale * s, b.scale * s)
            useLit(mModel, 0f)
            birdMesh?.draw()
        }
        // Butterflies: fluttering over the flower field.
        for ((i, p) in butterflies.withIndex()) {
            val seed = i * 1.7f
            val x = p.x + sin(t * 0.9f + seed) * 1.2f
            val y = p.y + sin(t * 1.7f + seed * 2f) * 0.4f
            val z = p.z + cos(t * 0.7f + seed) * 1.2f
            val yaw = sin(t * 1.3f + seed) * 50f
            identity(mModel)
            Matrix.translateM(mModel, 0, x, y, z)
            Matrix.rotateM(mModel, 0, yaw, 0f, 1f, 0f)
            Matrix.scaleM(mModel, 0, s, s, s)
            useLit(mModel, 0f)
            butterflyMesh?.draw()
        }
        // Deer: walking a slow loop around the clearing, gentle bob.
        for (d in deer) {
            val a = d.phase + t * d.speed
            val x = cos(a) * d.radius
            val z = -6f + sin(a) * d.radius
            val y = Scene.heightAt(x, z) + kotlin.math.abs(sin(t * 2.2f + d.phase)) * 0.06f
            val yaw = Math.toDegrees(atan2(-sin(a).toDouble(), cos(a).toDouble())).toFloat()
            identity(mModel)
            Matrix.translateM(mModel, 0, x, y, z)
            Matrix.rotateM(mModel, 0, yaw, 0f, 1f, 0f)
            Matrix.scaleM(mModel, 0, d.scale * s, d.scale * s, d.scale * s)
            useLit(mModel, 0f)
            (if (d.antlers) deerStagMesh else deerDoeMesh)?.draw()
        }
    }

    // ================= Video recording =================

    /**
     * Runs on the GL thread, after the frame is on screen. The encoder
     * surface shares this thread's EGL context: EGL14 sees the same
     * native context GLSurfaceView made current via EGL10, so the FBO
     * texture can be blitted to the encoder with no copy and no readback.
     */
    private fun handleRecordFrame(dt: Float, nowNanos: Long) {
        if (recordAbort) {
            // Activity tore down: drop everything silently. The EGL
            // surface is left for context-loss cleanup; never touch it.
            recording = false
            recordSurface = null
            recordStopRequested = false
            recordAbort = false
            return
        }
        val pending = recordSurface
        if (!recording && pending != null) {
            recordSurface = null
            if (startEncoder(pending)) {
                recording = true
                recStartNanos = nowNanos
                recElapsed = 0f
                lastSubmitNanos = 0L
                onRecordEvent(RecordEvent.STARTED)
            } else {
                onRecordEvent(RecordEvent.FAILED)
            }
            return
        }
        if (!recording) return
        recElapsed += dt
        if (recElapsed >= LOOP || recordStopRequested) {
            finishRecording()
            onRecordEvent(RecordEvent.STOPPED)
            return
        }
        // Throttle to REC_FPS; the presentation timestamp keeps speed true.
        if (nowNanos - lastSubmitNanos < 1_000_000_000L / REC_FPS) return
        submitRecordFrame(nowNanos)
    }

    private fun startEncoder(surface: Surface): Boolean {
        val display = EGL14.eglGetCurrentDisplay()
        if (display === EGL14.EGL_NO_DISPLAY) {
            recordFailure = "tidak ada display EGL"
            return false
        }
        val config = chooseEncoderConfig(display) ?: run {
            recordFailure = "tidak ada config EGL untuk encoder"
            return false
        }
        val enc = EGL14.eglCreateWindowSurface(display, config, surface, null, 0)
        if (enc === EGL14.EGL_NO_SURFACE) {
            recordFailure = "gagal membuat surface encoder"
            return false
        }
        if (!ensureBlit()) {
            EGL14.eglDestroySurface(display, enc)
            recordFailure = "gagal menyiapkan program blit"
            return false
        }
        encDisplay = display
        encSurface = enc
        return true
    }

    private fun chooseEncoderConfig(display: android.opengl.EGLDisplay): android.opengl.EGLConfig? {
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 24,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0)) return null
        return if (count[0] > 0) configs[0] else null
    }

    /** Fullscreen-quad VAO for the blit program; created once, GL thread. */
    private fun ensureBlit(): Boolean {
        if (blitProg == null) return false
        if (blitVao != 0) return true
        val verts = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f
        )
        val vaoArr = IntArray(1)
        val vboArr = IntArray(1)
        GLES30.glGenVertexArrays(1, vaoArr, 0)
        GLES30.glGenBuffers(1, vboArr, 0)
        blitVao = vaoArr[0]; blitVbo = vboArr[0]
        GLES30.glBindVertexArray(blitVao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, blitVbo)
        val vb = java.nio.ByteBuffer.allocateDirect(verts.size * 4)
            .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
        vb.put(verts).position(0)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, verts.size * 4, vb, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        return true
    }

    private fun submitRecordFrame(nowNanos: Long) {
        val display = encDisplay ?: return
        val enc = encSurface ?: return
        val p = blitProg ?: return
        val ctx = EGL14.eglGetCurrentContext()
        val prevDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val prevRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        if (!EGL14.eglMakeCurrent(display, enc, enc, ctx)) return
        GLES30.glViewport(0, 0, REC_WIDTH, REC_HEIGHT)
        GLES30.glUseProgram(p.id)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex)
        GLES30.glUniform1i(p.u("uTexture"), 0)
        GLES30.glUniform1f(p.u("uFade"), visibleFade)
        GLES30.glBindVertexArray(blitVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
        EGLExt.eglPresentationTimeANDROID(display, enc, nowNanos - recStartNanos)
        EGL14.eglSwapBuffers(display, enc)
        EGL14.eglMakeCurrent(display, prevDraw, prevRead, ctx)
        lastSubmitNanos = nowNanos
    }

    private fun finishRecording() {
        val display = encDisplay
        val enc = encSurface
        if (display != null && enc != null) {
            EGL14.eglDestroySurface(display, enc)
        }
        encDisplay = null
        encSurface = null
        recording = false
        recordStopRequested = false
    }
}
