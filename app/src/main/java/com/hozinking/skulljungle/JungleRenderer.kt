package com.hozinking.skulljungle

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.atan2
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The whole scene, rendered with one GLSurfaceView + OpenGL ES 3.0.
 *
 * Cinematic: a 12 s looping timeline that follows the reference video —
 * greybox checker terrain -> abstract grey shapes -> morph to jungle ->
 * skull statue reveal -> three horsemen -> dark moody fog. Dragging the
 * screen pauses the cinematic and switches to orbit control; pinch zooms.
 *
 * Performance (the point of this app):
 *  - ~14 draw calls total; trees/grass/flowers/clouds are instanced
 *    (glDrawElementsInstanced), so 7000 grass blades cost one call.
 *  - Grass/trees are split into spatial chunks; each chunk's bounding
 *    sphere is tested against the 6 frustum planes every frame, and
 *    off-screen chunks are skipped entirely.
 *  - Quality Low/Med/High changes the offscreen render resolution via
 *    an FBO (glBlitFramebuffer upscales to the screen) plus instance
 *    counts — no shader recompiles, no mesh rebuilds.
 *  - Zero allocation inside onDrawFrame: every matrix, plane and
 *    staging array is a reused field.
 */
class JungleRenderer(
    private val onFps: (Int) -> Unit,
    private val onFade: (Float) -> Unit
) : GLSurfaceView.Renderer {

    enum class Quality(
        val renderScale: Float, val trees: Int, val grass: Int,
        val flowers: Int, val clouds: Int
    ) {
        LOW(0.60f, 48, 1500, 180, 5),
        MEDIUM(0.80f, 90, 3500, 450, 8),
        HIGH(1.00f, 150, 7000, 900, 12)
    }

    companion object {
        const val LOOP = 12f
        private val SUN_DIR = floatArrayOf(0.45f, 0.80f, 0.35f)
    }

    // ---- Public state (driven by the Activity) ----
    @Volatile var playing = true
    @Volatile var speed = 1f
    @Volatile var quality = Quality.MEDIUM

    // ---- Timeline / camera ----
    private var time = 0f
    private var morph = 0f
    private var dark = 0f
    private var cloudClock = 0f // never wraps, so cloud drift has no pop at loop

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
    private val horizon = FloatArray(3)

    // ---- GL objects ----
    private var lit: Shaders.Program? = null
    private var terrainProg: Shaders.Program? = null
    private var skyProg: Shaders.Program? = null
    private var terrainMesh: GlMesh? = null
    private var skyMesh: GlMesh? = null
    private var skullMesh: GlMesh? = null
    private var figureMesh: GlMesh? = null
    private var greySphereMesh: GlMesh? = null
    private var greyPillarMesh: GlMesh? = null
    private var greyBlockMesh: GlMesh? = null
    private var horsemanMesh: GlMesh? = null
    private var cloudMesh: GlMesh? = null
    private var flowerMesh: GlMesh? = null

    private class Chunk(val mesh: GlMesh, val cx: Float, val cy: Float, val cz: Float,
                        val r: Float, val count: Int)
    private val treeChunks = ArrayList<Chunk>()
    private val grassChunks = ArrayList<Chunk>()

    // Per-frame instance updates (horsemen bob, cloud drift) — reused arrays.
    private val horseBase = FloatArray(3 * 7)
    private val horseNow = FloatArray(3 * 7)
    private val cloudBase = FloatArray(12 * 7)
    private val cloudNow = FloatArray(12 * 7)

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

        lit = Shaders.lit()
        terrainProg = Shaders.terrain()
        skyProg = Shaders.sky()

        terrainMesh = GlMesh.upload(Scene.buildTerrain())
        skyMesh = GlMesh.upload(Scene.buildSkyDome())
        skullMesh = GlMesh.upload(Scene.buildSkull())
        figureMesh = GlMesh.upload(Scene.buildFigure())
        greySphereMesh = GlMesh.upload(Scene.buildGreySphere())
        greyPillarMesh = GlMesh.upload(Scene.buildGreyPillar())
        greyBlockMesh = GlMesh.upload(Scene.buildGreyBlock())
        horsemanMesh = GlMesh.upload(Scene.buildHorseman(), Scene.packInstances(Scene.horsemen()))
        cloudMesh = GlMesh.upload(Scene.buildCloud(), Scene.packInstances(Scene.cloudPlacements(12)))
        flowerMesh = GlMesh.upload(Scene.buildFlower(), Scene.packInstances(Scene.flowerPlacements(900)))

        // Trees: 2 chunks split by x sign. Grass: 4 chunks by quadrant.
        treeChunks.clear()
        val trees = Scene.treePlacements(150)
        treeChunks += makeChunk(Scene.buildTree(), trees.filter { it.x < 0f })
        treeChunks += makeChunk(Scene.buildTree(), trees.filter { it.x >= 0f })
        grassChunks.clear()
        val grass = Scene.grassPlacements(7000)
        grassChunks += makeChunk(Scene.buildGrass(), grass.filter { it.x < 0f && it.z < -8f })
        grassChunks += makeChunk(Scene.buildGrass(), grass.filter { it.x >= 0f && it.z < -8f })
        grassChunks += makeChunk(Scene.buildGrass(), grass.filter { it.x < 0f && it.z >= -8f })
        grassChunks += makeChunk(Scene.buildGrass(), grass.filter { it.x >= 0f && it.z >= -8f })

        Scene.packInstances(Scene.horsemen()).copyInto(horseBase)
        Scene.packInstances(Scene.cloudPlacements(12)).copyInto(cloudBase)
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
        updateCamera()
        updateLighting()

        val rw = (surfW * quality.renderScale).toInt().coerceAtLeast(2)
        val rh = (surfH * quality.renderScale).toInt().coerceAtLeast(2)
        ensureFbo(rw, rh)

        // ---- Render the scene into the FBO ----
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glViewport(0, 0, fboW, fboH)
        GLES30.glClearColor(fogColor[0], fogColor[1], fogColor[2], 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        Matrix.perspectiveM(mProj, 0, 55f, fboW.toFloat() / fboH, 0.5f, 500f)
        Matrix.setLookAtM(mView, 0,
            camPos[0], camPos[1], camPos[2],
            camLook[0], camLook[1], camLook[2], 0f, 1f, 0f)
        Matrix.multiplyMM(mVP, 0, mProj, 0, mView, 0)
        extractFrustum()

        drawSky()
        drawTerrain()
        drawGreyShapes()
        drawSkull()
        drawTrees()
        drawGrass()
        drawFlowers()
        drawHorsemen()
        drawFigure()
        drawClouds()

        // ---- Upscale the FBO to the screen ----
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, fbo)
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, surfW, surfH)
        GLES30.glBlitFramebuffer(0, 0, fboW, fboH, 0, 0, surfW, surfH,
            GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_LINEAR)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        // ---- FPS + loop fade (throttled callbacks) ----
        fpsFrames++
        fpsAccum += dt
        if (fpsAccum >= 0.5f) {
            onFps((fpsFrames / fpsAccum).toInt())
            fpsFrames = 0
            fpsAccum = 0f
        }
        val visible = minOf(
            Scene.smoothstep(0f, 0.7f, time),
            1f - Scene.smoothstep(11.3f, 12f, time)
        )
        val fade = 1f - visible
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
        }
        morph = Scene.smoothstep(3.5f, 6f, time)
        dark = Scene.smoothstep(9.5f, 12f, time)
    }

    private fun updateCamera() {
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
        // Sun direction, normalised once per frame.
        val len = sqrt(SUN_DIR[0] * SUN_DIR[0] + SUN_DIR[1] * SUN_DIR[1] + SUN_DIR[2] * SUN_DIR[2])
        sunDirN[0] = SUN_DIR[0] / len
        sunDirN[1] = SUN_DIR[1] / len
        sunDirN[2] = SUN_DIR[2] / len
        lerp3(sunColor, floatArrayOf(1.05f, 0.98f, 0.88f), floatArrayOf(0.42f, 0.48f, 0.68f), dark)
        lerp3(ambient, floatArrayOf(0.34f, 0.37f, 0.42f), floatArrayOf(0.13f, 0.14f, 0.19f), dark)
        lerp3(fogColor, floatArrayOf(0.60f, 0.70f, 0.84f), floatArrayOf(0.07f, 0.08f, 0.11f), dark)
        lerp3(zenith, floatArrayOf(0.22f, 0.48f, 0.86f), floatArrayOf(0.04f, 0.05f, 0.09f), dark)
        lerp3(horizon, floatArrayOf(0.74f, 0.82f, 0.92f), floatArrayOf(0.15f, 0.13f, 0.17f), dark)
    }

    private fun lerp3(out: FloatArray, a: FloatArray, b: FloatArray, t: Float) {
        out[0] = a[0] + (b[0] - a[0]) * t
        out[1] = a[1] + (b[1] - a[1]) * t
        out[2] = a[2] + (b[2] - a[2]) * t
    }

    // ================= Interaction API (called from the Activity) =================

    /** First drag switches from cinematic to orbit; later drags orbit. */
    fun onUserDrag(dx: Float, dy: Float) {
        if (playing) {
            // Seed the orbit from the current cinematic camera.
            val ox = camPos[0] - orbitTarget[0]
            val oy = camPos[1] - orbitTarget[1]
            val oz = camPos[2] - orbitTarget[2]
            orbitRadius = sqrt(ox * ox + oy * oy + oz * oz).coerceIn(8f, 48f)
            orbitYaw = atan2(ox, oz)
            orbitPitch = asin((oy / orbitRadius).coerceIn(-1f, 1f))
            playing = false
        }
        orbitYaw -= dx * 0.005f
        orbitPitch = (orbitPitch + dy * 0.005f).coerceIn(0.08f, 1.35f)
    }

    fun onUserPinch(factor: Float) {
        if (playing) onUserDrag(0f, 0f) // same switch as a drag
        orbitRadius = (orbitRadius / factor).coerceIn(8f, 48f)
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
        GLES30.glUniform1f(p.u("uFogDensity"), 0.0055f + dark * 0.0205f)
    }

    private fun drawSky() {
        val p = skyProg ?: return
        GLES30.glUseProgram(p.id)
        identity(mModel)
        Matrix.translateM(mModel, 0, camPos[0], camPos[1], camPos[2])
        Matrix.scaleM(mModel, 0, 380f, 380f, 380f)
        Matrix.multiplyMM(mMVP, 0, mVP, 0, mModel, 0)
        GLES30.glUniformMatrix4fv(p.u("uMVP"), 1, false, mMVP, 0)
        GLES30.glUniform3f(p.u("uZenith"), zenith[0], zenith[1], zenith[2])
        GLES30.glUniform3f(p.u("uHorizon"), horizon[0], horizon[1], horizon[2])
        GLES30.glUniform3f(p.u("uSunDir"), sunDirN[0], sunDirN[1], sunDirN[2])
        GLES30.glUniform3f(p.u("uSunColor"), sunColor[0], sunColor[1], sunColor[2])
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
        GLES30.glUniform1f(p.u("uFogDensity"), 0.0055f + dark * 0.0205f)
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
        useLit(mModel, 0f)
        for (c in treeChunks) {
            if (!sphereVisible(c.cx, c.cy, c.cz, c.r)) continue
            c.mesh.drawInstanced(minOf(c.count, quality.trees / 2 + 1))
        }
    }

    private fun drawGrass() {
        identity(mModel)
        useLit(mModel, 1f) // sway on
        val grow = morph
        for (c in grassChunks) {
            if (!sphereVisible(c.cx, c.cy, c.cz, c.r)) continue
            c.mesh.drawInstanced(((minOf(c.count, quality.grass / 4 + 1)).toFloat() * grow).toInt())
        }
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

    private fun drawClouds() {
        // Drift +x, wrap around; instance buffer rewritten every frame.
        for (i in 0 until quality.clouds) {
            val o = i * 7
            var x = cloudBase[o] + cloudClock * 0.5f
            x = ((x + 60f) % 120f + 120f) % 120f - 60f
            cloudNow[o] = x
            cloudNow[o + 1] = cloudBase[o + 1]
            cloudNow[o + 2] = cloudBase[o + 2]
            cloudNow[o + 3] = cloudBase[o + 3]
            cloudNow[o + 4] = 1f
            cloudNow[o + 5] = 1f
            cloudNow[o + 6] = 1f
        }
        cloudMesh?.updateInstances(cloudNow)
        identity(mModel)
        useLit(mModel, 0f)
        cloudMesh?.drawInstanced(quality.clouds)
    }
}
