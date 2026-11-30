package com.hozinking.skulljungle

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The whole world, built procedurally at startup — no downloaded assets,
 * no bitmap textures. Colours are per-vertex; the terrain checker/grass
 * mix is computed in the fragment shader from world position.
 *
 * Layout (metres, Y up, -Z is "into" the jungle):
 *   skull statue at (0, -24), horsemen field around (0, -2),
 *   greybox shapes around z = -14..-22, tiny figure at (0, 4).
 */
object Scene {
    // ---- Colours (linear-ish 0..1 RGB) ----
    val BONE = floatArrayOf(0.82f, 0.78f, 0.68f)
    val BONE_DARK = floatArrayOf(0.55f, 0.51f, 0.43f)
    val MOSS = floatArrayOf(0.23f, 0.38f, 0.16f)
    val MOSS_DARK = floatArrayOf(0.14f, 0.26f, 0.11f)
    val GOLD = floatArrayOf(0.78f, 0.60f, 0.18f)
    val GOLD_DARK = floatArrayOf(0.55f, 0.42f, 0.12f)
    val SOCKET = floatArrayOf(0.05f, 0.04f, 0.04f)
    val TRUNK = floatArrayOf(0.23f, 0.15f, 0.09f)
    val LEAF_DARK = floatArrayOf(0.09f, 0.25f, 0.08f)
    val LEAF = floatArrayOf(0.14f, 0.38f, 0.11f)
    val LEAF_LIGHT = floatArrayOf(0.22f, 0.48f, 0.15f)
    val GREY = floatArrayOf(0.55f, 0.55f, 0.55f)
    val GREY_DARK = floatArrayOf(0.38f, 0.38f, 0.38f)
    val HORSE_BROWN = floatArrayOf(0.32f, 0.20f, 0.12f)
    val HORSE_BLACK = floatArrayOf(0.10f, 0.09f, 0.09f)
    val HORSE_WHITE = floatArrayOf(0.75f, 0.72f, 0.68f)
    val RIDER_CLOTH = floatArrayOf(0.45f, 0.12f, 0.10f)
    val FIGURE = floatArrayOf(0.12f, 0.12f, 0.13f)
    val CLOUD = floatArrayOf(0.96f, 0.96f, 0.97f)

    // ---- Deterministic value noise (fixed seed -> same world every run) ----
    private fun hash2(ix: Int, iz: Int): Float {
        var h = ix * 374761393 + iz * 668265263
        h = (h xor (h shr 13)) * 1274126177
        h = h xor (h shr 16)
        return (h and 0x7fffffff).toFloat() / 0x7fffffff.toFloat()
    }

    private fun noise2(x: Float, z: Float): Float {
        val ix = floor(x).toInt()
        val iz = floor(z).toInt()
        val fx = x - ix
        val fz = z - iz
        val sx = fx * fx * (3f - 2f * fx)
        val sz = fz * fz * (3f - 2f * fz)
        val a = hash2(ix, iz)
        val b = hash2(ix + 1, iz)
        val c = hash2(ix, iz + 1)
        val d = hash2(ix + 1, iz + 1)
        return lerp(lerp(a, b, sx), lerp(c, d, sx), sz)
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    fun smoothstep(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Rolling hills, flatter near the centre, rising towards the edges. */
    fun heightAt(x: Float, z: Float): Float {
        val n1 = noise2(x * 0.045f + 7.3f, z * 0.045f + 2.9f)
        val n2 = noise2(x * 0.13f + 1.7f, z * 0.13f + 8.4f)
        val d = sqrt(x * x + z * z)
        val edge = 1f + smoothstep(50f, 95f, d) * 1.2f
        return ((n1 - 0.5f) * 3.2f + (n2 - 0.5f) * 1.1f) * edge
    }

    // ---- Terrain ----
    const val TERRAIN_SIZE = 200f
    const val TERRAIN_SEGS = 128

    fun buildTerrain(): MeshData {
        val b = MeshBuilder()
        val half = TERRAIN_SIZE / 2f
        val step = TERRAIN_SIZE / TERRAIN_SEGS
        val white = floatArrayOf(1f, 1f, 1f)
        // Vertices, row-major (iz rows, ix cols). Normals from finite differences.
        for (iz in 0..TERRAIN_SEGS) {
            for (ix in 0..TERRAIN_SEGS) {
                val x = -half + ix * step
                val z = -half + iz * step
                val y = heightAt(x, z)
                val e = 1.0f
                val dx = heightAt(x + e, z) - heightAt(x - e, z)
                val dz = heightAt(x, z + e) - heightAt(x, z - e)
                val inv = 1f / sqrt(1f + (dx / (2f * e)) * (dx / (2f * e)) + (dz / (2f * e)) * (dz / (2f * e)))
                val nx = -(dx / (2f * e)) * inv
                val nz = -(dz / (2f * e)) * inv
                b.vertex(x, y, z, nx, inv, nz, white[0], white[1], white[2])
            }
        }
        val cols = TERRAIN_SEGS + 1
        for (iz in 0 until TERRAIN_SEGS) {
            for (ix in 0 until TERRAIN_SEGS) {
                val a = ix + cols * iz
                val bb = ix + cols * (iz + 1)
                val c = (ix + 1) + cols * (iz + 1)
                val d = (ix + 1) + cols * iz
                b.tri(a, bb, d)
                b.tri(bb, c, d)
            }
        }
        return b.build()
    }

    // ---- Trees: trunk + 4 foliage blobs, one merged mesh, instanced. ----
    fun buildTree(): MeshData {
        val b = MeshBuilder()
        b.cylinder(0f, 1.1f, 0f, 0.16f, 0.26f, 2.2f, TRUNK, sides = 5)
        b.sphere(0f, 2.9f, 0f, 1.25f, 1.0f, 1.25f, LEAF, 7, 9)
        b.sphere(-0.7f, 2.3f, 0.3f, 0.85f, 0.7f, 0.85f, LEAF_DARK, 6, 8)
        b.sphere(0.7f, 2.4f, -0.3f, 0.9f, 0.75f, 0.9f, LEAF_LIGHT, 6, 8)
        b.sphere(0f, 3.7f, 0f, 0.7f, 0.6f, 0.7f, LEAF_LIGHT, 6, 8)
        return b.build()
    }

    // ---- Grass: one 4-sided cone tuft, instanced, sways in the shader. ----
    fun buildGrass(): MeshData {
        val b = MeshBuilder()
        b.cone(0f, 0.28f, 0f, 0.16f, 0.56f, LEAF, sides = 4)
        return b.build()
    }

    // ---- Flower: thin stem + purple head, instanced. ----
    fun buildFlower(): MeshData {
        val b = MeshBuilder()
        b.cylinder(0f, 0.16f, 0f, 0.02f, 0.02f, 0.32f, LEAF_DARK, sides = 4)
        b.sphere(0f, 0.38f, 0f, 0.09f, 0.07f, 0.09f, floatArrayOf(0.55f, 0.30f, 0.75f), 5, 6)
        return b.build()
    }

    /**
     * The giant mossy skull statue (~7 m tall), assembled from primitives:
     * cranium sphere, jaw box, eye sockets, teeth, cheek bones, shoulder
     * armour (flattened spheres + gold trim rings) and back plates.
     * Moss = per-vertex green tint on the upper hemisphere, driven by the
     * same value noise as the terrain so patches look organic.
     */
    fun buildSkull(): MeshData {
        val b = MeshBuilder()
        val mossyBone: (Float, Float, Float) -> FloatArray = { x, y, z ->
            val n = noise2(x * 1.3f + 3.1f, (y + z) * 1.1f + 5.7f)
            if (y > 4.2f && n > 0.55f) MOSS else BONE
        }
        val mossyDark: (Float, Float, Float) -> FloatArray = { x, y, z ->
            val n = noise2(x * 1.3f + 3.1f, (y + z) * 1.1f + 5.7f)
            if (y > 3.4f && n > 0.55f) MOSS_DARK else BONE_DARK
        }
        // Cranium: big ellipsoid, mossy on top.
        b.sphere(0f, 4.6f, 0f, 2.3f, 1.9f, 2.5f, BONE, 12, 16, mossyBone)
        // Face front is +Z. Snout / upper jaw block.
        b.box(0f, 3.7f, 2.1f, 1.7f, 0.9f, 1.0f, BONE_DARK)
        // Lower jaw.
        b.box(0f, 2.9f, 1.9f, 1.5f, 0.45f, 1.1f, BONE)
        // Nasal cavity.
        b.box(0f, 3.9f, 2.55f, 0.35f, 0.5f, 0.25f, SOCKET)
        // Eye sockets: dark flattened spheres sunk into the cranium front.
        b.sphere(-0.85f, 4.7f, 2.15f, 0.55f, 0.62f, 0.3f, SOCKET, 7, 9)
        b.sphere(0.85f, 4.7f, 2.15f, 0.55f, 0.62f, 0.3f, SOCKET, 7, 9)
        // Cheek bones.
        b.sphere(-1.35f, 3.9f, 1.9f, 0.45f, 0.35f, 0.4f, BONE_DARK, 6, 8)
        b.sphere(1.35f, 3.9f, 1.9f, 0.45f, 0.35f, 0.4f, BONE_DARK, 6, 8)
        // Teeth: small white boxes along the jaw.
        for (i in -2..2) {
            b.box(i * 0.28f, 3.18f, 2.35f, 0.2f, 0.28f, 0.18f, BONE)
        }
        // Shoulder armour: two big flattened domes + gold trim rings.
        b.sphere(-2.9f, 2.6f, 0.3f, 1.5f, 1.2f, 1.6f, BONE_DARK, 9, 12, mossyDark)
        b.sphere(2.9f, 2.6f, 0.3f, 1.5f, 1.2f, 1.6f, BONE_DARK, 9, 12, mossyDark)
        b.cylinder(-2.9f, 3.3f, 0.3f, 1.35f, 1.35f, 0.22f, GOLD, sides = 14)
        b.cylinder(2.9f, 3.3f, 0.3f, 1.35f, 1.35f, 0.22f, GOLD, sides = 14)
        // Gold collar ring around the neck base.
        b.cylinder(0f, 1.35f, 0f, 1.9f, 2.1f, 0.3f, GOLD_DARK, sides = 14)
        // Back plates: stacked, slightly tilted boxes behind the cranium.
        for (i in 0..2) {
            val y = 5.6f - i * 0.9f
            b.box(0f, y, -2.2f - i * 0.15f, 2.6f - i * 0.4f, 0.7f, 0.5f, BONE_DARK, rotZ = 0.12f * i)
        }
        return b.build()
    }

    // ---- Horseman: horse + rider, one merged mesh, instanced x3. ----
    fun buildHorseman(): MeshData {
        val b = MeshBuilder()
        // Horse body, neck, head, legs, tail.
        b.box(0f, 1.05f, 0f, 0.55f, 0.6f, 1.5f, HORSE_BROWN)
        b.box(0f, 1.55f, 0.85f, 0.32f, 0.75f, 0.4f, HORSE_BROWN, rotZ = -0.5f)
        b.box(0f, 1.95f, 1.1f, 0.28f, 0.3f, 0.55f, HORSE_BROWN)
        for (sx in floatArrayOf(-0.2f, 0.2f)) {
            for (sz in floatArrayOf(-0.55f, 0.55f)) {
                b.box(sx, 0.45f, sz, 0.13f, 0.9f, 0.13f, HORSE_BLACK)
            }
        }
        b.box(0f, 1.25f, -0.85f, 0.16f, 0.6f, 0.16f, HORSE_BLACK, rotZ = 0.5f)
        // Rider: torso, head, helmet cone, spear.
        b.box(0f, 1.75f, -0.1f, 0.45f, 0.6f, 0.3f, RIDER_CLOTH)
        b.sphere(0f, 2.2f, -0.1f, 0.16f, 0.16f, 0.16f, BONE, 6, 8)
        b.cone(0f, 2.38f, -0.1f, 0.17f, 0.3f, GOLD_DARK, sides = 6)
        b.cylinder(0.32f, 1.9f, -0.1f, 0.03f, 0.03f, 1.9f, TRUNK, sides = 4)
        return b.build()
    }

    // ---- Tiny figure (greybox phase only). ----
    fun buildFigure(): MeshData {
        val b = MeshBuilder()
        b.cylinder(0f, 0.55f, 0f, 0.09f, 0.11f, 1.1f, FIGURE, sides = 5)
        b.sphere(0f, 1.25f, 0f, 0.16f, 0.16f, 0.16f, FIGURE, 6, 8)
        return b.build()
    }

    // ---- Greybox shapes: giant sphere, two pillars, tilted block. ----
    fun buildGreySphere(): MeshData {
        val b = MeshBuilder()
        b.sphere(0f, 0f, 0f, 1f, 1f, 1f, GREY, 14, 18)
        return b.build()
    }

    fun buildGreyPillar(): MeshData {
        val b = MeshBuilder()
        b.box(0f, 0f, 0f, 1f, 1f, 1f, GREY_DARK)
        return b.build()
    }

    fun buildGreyBlock(): MeshData {
        val b = MeshBuilder()
        b.box(0f, 0f, 0f, 1f, 1f, 1f, GREY, rotZ = 0.45f)
        return b.build()
    }

    // ---- Sky dome (unit sphere, drawn from inside, depth off). ----
    fun buildSkyDome(): MeshData {
        val b = MeshBuilder()
        b.sphere(0f, 0f, 0f, 1f, 1f, 1f, floatArrayOf(1f, 1f, 1f), 8, 12)
        return b.build()
    }

    // ---- Cloud puff: 3 overlapping flattened spheres, instanced. ----
    fun buildCloud(): MeshData {
        val b = MeshBuilder()
        b.sphere(0f, 0f, 0f, 1f, 0.45f, 1f, CLOUD, 7, 10)
        b.sphere(-0.8f, -0.05f, 0.1f, 0.7f, 0.32f, 0.7f, CLOUD, 6, 8)
        b.sphere(0.8f, -0.05f, -0.1f, 0.75f, 0.34f, 0.75f, CLOUD, 6, 8)
        return b.build()
    }

    // ---- Distant mountain ridge: one ring of big hazy triangles. ----
    fun buildMountains(): MeshData {
        val b = MeshBuilder()
        val ridge = floatArrayOf(0.42f, 0.52f, 0.58f)
        val ridgeDark = floatArrayOf(0.34f, 0.44f, 0.50f)
        val n = 22
        for (i in 0 until n) {
            val a0 = i.toFloat() / n * 2f * PI.toFloat()
            val a1 = (i + 1).toFloat() / n * 2f * PI.toFloat()
            val r0 = 150f + noise2(i * 0.7f, 3.1f) * 40f
            val r1 = 150f + noise2((i + 1) * 0.7f, 3.1f) * 40f
            val h = 26f + noise2(i * 1.3f, 7.7f) * 30f
            val am = (a0 + a1) / 2f
            val rm = (r0 + r1) / 2f
            val x0 = cos(a0) * r0; val z0 = -10f + sin(a0) * r0
            val x1 = cos(a1) * r1; val z1 = -10f + sin(a1) * r1
            val xm = cos(am) * rm; val zm = -10f + sin(am) * rm
            // Normal points back towards the scene centre, slightly up.
            val nl = sqrt(1f + 0.25f * 0.25f)
            val nx = -cos(am) / nl; val ny = 0.25f / nl; val nz = -sin(am) / nl
            val v0 = b.vertex(x0, -2f, z0, nx, ny, nz, ridgeDark[0], ridgeDark[1], ridgeDark[2])
            val v1 = b.vertex(x1, -2f, z1, nx, ny, nz, ridgeDark[0], ridgeDark[1], ridgeDark[2])
            val v2 = b.vertex(xm, h, zm, nx, ny, nz, ridge[0], ridge[1], ridge[2])
            b.tri(v0, v1, v2)
        }
        return b.build()
    }

    // ---- Bird: dark silhouette, wings in a shallow glide V. ----
    fun buildBird(): MeshData {
        val b = MeshBuilder()
        val dark = floatArrayOf(0.10f, 0.09f, 0.10f)
        b.box(0f, 0f, 0f, 0.14f, 0.10f, 0.5f, dark) // body, forward +Z
        b.sphere(0f, 0.03f, 0.3f, 0.07f, 0.07f, 0.07f, dark, 5, 6) // head
        b.box(0f, -0.02f, -0.32f, 0.16f, 0.03f, 0.22f, dark) // tail
        b.box(-0.42f, 0.10f, 0f, 0.72f, 0.03f, 0.24f, dark, rotZ = 0.30f) // left wing
        b.box(0.42f, 0.10f, 0f, 0.72f, 0.03f, 0.24f, dark, rotZ = -0.30f) // right wing
        return b.build()
    }

    // ---- Butterfly: two flat wings + tiny body. ----
    fun buildButterfly(): MeshData {
        val b = MeshBuilder()
        val wing = floatArrayOf(0.95f, 0.55f, 0.15f)
        val wing2 = floatArrayOf(0.85f, 0.35f, 0.65f)
        val up = floatArrayOf(0f, 1f, 0f)
        // Left wing (orange) and right wing (purple), horizontal quads.
        b.face(floatArrayOf(-0.16f, 0f, -0.07f), floatArrayOf(-0.01f, 0f, -0.07f),
            floatArrayOf(-0.01f, 0f, 0.07f), floatArrayOf(-0.16f, 0f, 0.07f), up, wing)
        b.face(floatArrayOf(0.01f, 0f, -0.07f), floatArrayOf(0.16f, 0f, -0.07f),
            floatArrayOf(0.16f, 0f, 0.07f), floatArrayOf(0.01f, 0f, 0.07f), up, wing2)
        b.box(0f, 0f, 0f, 0.03f, 0.03f, 0.16f, floatArrayOf(0.12f, 0.10f, 0.08f))
        return b.build()
    }

    // ---- Deer: low-poly, [antlers] on the stag only. ----
    fun buildDeer(antlers: Boolean): MeshData {
        val b = MeshBuilder()
        val coat = floatArrayOf(0.45f, 0.30f, 0.18f)
        val coatDark = floatArrayOf(0.32f, 0.21f, 0.12f)
        b.box(0f, 1.05f, 0f, 0.5f, 0.55f, 1.15f, coat) // body
        b.box(0f, 1.5f, 0.55f, 0.22f, 0.6f, 0.24f, coat, rotZ = -0.45f) // neck
        b.box(0f, 1.85f, 0.8f, 0.2f, 0.2f, 0.42f, coatDark) // head
        for (sx in floatArrayOf(-0.18f, 0.18f)) {
            for (sz in floatArrayOf(-0.42f, 0.42f)) {
                b.box(sx, 0.4f, sz, 0.09f, 0.8f, 0.09f, coatDark) // legs
            }
        }
        if (antlers) {
            b.cone(-0.09f, 2.15f, 0.8f, 0.05f, 0.45f, floatArrayOf(0.55f, 0.45f, 0.30f), sides = 4)
            b.cone(0.09f, 2.15f, 0.8f, 0.05f, 0.45f, floatArrayOf(0.55f, 0.45f, 0.30f), sides = 4)
        }
        return b.build()
    }

    // ---- Instance placement (seeded Random -> identical every run). ----
    data class Placement(val x: Float, val y: Float, val z: Float, val scale: Float, val tint: FloatArray)

    /** [count] instances of (x, y, z, scale, tintRGB) as a flat FloatArray. */
    fun packInstances(list: List<Placement>): FloatArray {
        val out = FloatArray(list.size * 7)
        for (i in list.indices) {
            val p = list[i]
            out[i * 7] = p.x
            out[i * 7 + 1] = p.y
            out[i * 7 + 2] = p.z
            out[i * 7 + 3] = p.scale
            out[i * 7 + 4] = p.tint[0]
            out[i * 7 + 5] = p.tint[1]
            out[i * 7 + 6] = p.tint[2]
        }
        return out
    }

    fun treePlacements(max: Int): List<Placement> {
        val rnd = java.util.Random(1337L)
        val list = ArrayList<Placement>()
        var guard = 0
        while (list.size < max && guard++ < max * 40) {
            val a = rnd.nextFloat() * 2f * PI.toFloat()
            val r = 14f + rnd.nextFloat() * 74f
            val x = cos(a) * r
            val z = -10f + sin(a) * r
            if (kotlin.math.abs(x) < 5f && z > -30f && z < 2f) continue // keep the clearing + horsemen field open
            if (kotlin.math.abs(x) < 8f && z < -18f && z > -30f) continue // skull approach
            var ok = true
            for (p in list) {
                val dx = p.x - x; val dz = p.z - z
                if (dx * dx + dz * dz < 2.2f * 2.2f) { ok = false; break }
            }
            if (!ok) continue
            val s = 0.7f + rnd.nextFloat() * 0.9f
            val t = 0.8f + rnd.nextFloat() * 0.4f
            list.add(Placement(x, heightAt(x, z) - 0.1f, z, s, floatArrayOf(t, t, t)))
        }
        return list
    }

    fun grassPlacements(max: Int): List<Placement> {
        val rnd = java.util.Random(4242L)
        val list = ArrayList<Placement>()
        while (list.size < max) {
            val a = rnd.nextFloat() * 2f * PI.toFloat()
            val r = 3f + rnd.nextFloat() * 92f
            val x = cos(a) * r
            val z = -8f + sin(a) * r
            val s = 0.7f + rnd.nextFloat() * 0.9f
            val g = 0.75f + rnd.nextFloat() * 0.5f
            list.add(Placement(x, heightAt(x, z), z, s, floatArrayOf(0.85f * g, g, 0.8f * g)))
        }
        return list
    }

    fun flowerPlacements(max: Int): List<Placement> {
        val rnd = java.util.Random(777L)
        val list = ArrayList<Placement>()
        val tints = arrayOf(
            floatArrayOf(0.55f, 0.30f, 0.75f),
            floatArrayOf(0.75f, 0.35f, 0.55f),
            floatArrayOf(0.85f, 0.80f, 0.90f),
            floatArrayOf(0.45f, 0.25f, 0.70f)
        )
        while (list.size < max) {
            val a = rnd.nextFloat() * 2f * PI.toFloat()
            val r = 3f + rnd.nextFloat() * 85f
            val x = cos(a) * r
            val z = -8f + sin(a) * r
            val s = 0.8f + rnd.nextFloat() * 0.7f
            list.add(Placement(x, heightAt(x, z), z, s, tints[rnd.nextInt(tints.size)]))
        }
        return list
    }

    fun cloudPlacements(max: Int): List<Placement> {
        val rnd = java.util.Random(99L)
        val list = ArrayList<Placement>()
        for (i in 0 until max) {
            // First half: high layer (fast drift), rest: low layer (slow, bigger, greyer).
            val high = i < max / 2
            val x = -90f + rnd.nextFloat() * 180f
            val y = if (high) 26f + rnd.nextFloat() * 14f else 17f + rnd.nextFloat() * 6f
            val z = -90f + rnd.nextFloat() * 120f
            val s = if (high) 4f + rnd.nextFloat() * 4f else 6f + rnd.nextFloat() * 4f
            val t = if (high) 1f else 0.9f
            list.add(Placement(x, y, z, s, floatArrayOf(t, t, t)))
        }
        return list
    }

    // ---- Animals: flight/walk parameters (motion is computed per frame). ----
    data class Bird(val radius: Float, val height: Float, val speed: Float, val phase: Float, val scale: Float)
    data class Deer(val radius: Float, val speed: Float, val phase: Float, val scale: Float, val antlers: Boolean)

    /** 5 birds circling high above the jungle. */
    fun birds(): List<Bird> = listOf(
        Bird(26f, 20f, 0.16f, 0f, 1.2f),
        Bird(30f, 24f, 0.13f, 1.4f, 1.0f),
        Bird(22f, 18f, 0.20f, 2.6f, 0.9f),
        Bird(34f, 26f, 0.11f, 3.9f, 1.3f),
        Bird(28f, 22f, 0.15f, 5.1f, 1.1f)
    )

    /** 6 butterflies fluttering over the flower field near the clearing. */
    fun butterflySpots(): List<Placement> {
        val rnd = java.util.Random(2024L)
        val list = ArrayList<Placement>()
        for (i in 0 until 6) {
            val a = rnd.nextFloat() * 2f * PI.toFloat()
            val r = 4f + rnd.nextFloat() * 10f
            val x = cos(a) * r
            val z = -6f + sin(a) * r
            list.add(Placement(x, heightAt(x, z) + 0.9f, z, 1f, floatArrayOf(1f, 1f, 1f)))
        }
        return list
    }

    /** 2 deer walking a slow loop around the clearing (one stag, one doe). */
    fun deer(): List<Deer> = listOf(
        Deer(12f, 0.05f, 0f, 1.15f, true),
        Deer(15f, 0.04f, 2.4f, 1.0f, false)
    )

    /** The three horsemen, standing in the field. */
    fun horsemen(): List<Placement> = listOf(
        Placement(-5.5f, heightAt(-5.5f, -4f), -4f, 1.15f, floatArrayOf(1f, 1f, 1f)),
        Placement(0.5f, heightAt(0.5f, -1f), -1f, 1.0f, floatArrayOf(1f, 1f, 1f)),
        Placement(5.0f, heightAt(5f, -5f), -5f, 1.25f, floatArrayOf(1f, 1f, 1f))
    )
}
