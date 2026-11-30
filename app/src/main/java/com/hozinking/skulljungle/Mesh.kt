package com.hozinking.skulljungle

import android.opengl.GLES30
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Minimal mesh toolkit for the procedural scene.
 *
 * Every mesh is interleaved position(3) + normal(3) + color(3) and indexed.
 * Winding is counter-clockwise seen from outside (verified analytically for
 * box faces, and copied from the three.js Sphere/CylinderGeometry layout for
 * spheres and cylinders), so GL_CULL_FACE stays on for the whole scene.
 *
 * Two draw paths share one shader program:
 *  - static meshes: instance attributes are disabled and fed as constants
 *    (offset 0, scale 1, tint white);
 *  - instanced meshes: per-instance offset(3) + scale(1) + tint(3), divisor 1.
 */
class MeshBuilder {
    // Interleaved vertex data: px,py,pz, nx,ny,nz, r,g,b
    val v = ArrayList<Float>()
    val idx = ArrayList<Int>()

    /** Append one vertex, return its index. */
    fun vertex(
        x: Float, y: Float, z: Float,
        nx: Float, ny: Float, nz: Float,
        r: Float, g: Float, b: Float
    ): Int {
        v.add(x); v.add(y); v.add(z)
        v.add(nx); v.add(ny); v.add(nz)
        v.add(r); v.add(g); v.add(b)
        return v.size / 9 - 1
    }

    fun tri(a: Int, b: Int, c: Int) {
        idx.add(a); idx.add(b); idx.add(c)
    }

    /** One flat-shaded quad from 4 corners, with an explicit face normal. */
    fun face(c0: FloatArray, c1: FloatArray, c2: FloatArray, c3: FloatArray,
             n: FloatArray, col: FloatArray) {
        val a = vertex(c0[0], c0[1], c0[2], n[0], n[1], n[2], col[0], col[1], col[2])
        val b = vertex(c1[0], c1[1], c1[2], n[0], n[1], n[2], col[0], col[1], col[2])
        val c = vertex(c2[0], c2[1], c2[2], n[0], n[1], n[2], col[0], col[1], col[2])
        val d = vertex(c3[0], c3[1], c3[2], n[0], n[1], n[2], col[0], col[1], col[2])
        tri(a, b, c); tri(a, c, d)
    }

    /**
     * Axis-aligned box centred at (cx,cy,cz), optionally rotated around Y
     * then Z. Rotation is applied to corners and face normals alike.
     */
    fun box(cx: Float, cy: Float, cz: Float,
            sx: Float, sy: Float, sz: Float,
            col: FloatArray, rotY: Float = 0f, rotZ: Float = 0f) {
        val hx = sx / 2f; val hy = sy / 2f; val hz = sz / 2f
        // 8 corners, then rotated.
        val raw = arrayOf(
            floatArrayOf(-hx, -hy, -hz), floatArrayOf(hx, -hy, -hz),
            floatArrayOf(hx, hy, -hz), floatArrayOf(-hx, hy, -hz),
            floatArrayOf(-hx, -hy, hz), floatArrayOf(hx, -hy, hz),
            floatArrayOf(hx, hy, hz), floatArrayOf(-hx, hy, hz)
        )
        val cy1 = cos(rotY); val sy1 = sin(rotY)
        val cz1 = cos(rotZ); val sz1 = sin(rotZ)
        val corners = Array(8) { i ->
            val p = raw[i]
            // rotate around Y
            val x1 = p[0] * cy1 + p[2] * sy1
            val z1 = -p[0] * sy1 + p[2] * cy1
            val y1 = p[1]
            // rotate around Z
            val x2 = x1 * cz1 - y1 * sz1
            val y2 = x1 * sz1 + y1 * cz1
            floatArrayOf(x2 + cx, y2 + cy, z1 + cz)
        }
        // Face normals, rotated the same way (rotation only, no scale).
        fun rotN(nx: Float, ny: Float, nz: Float): FloatArray {
            val x1 = nx * cy1 + nz * sy1
            val z1 = -nx * sy1 + nz * cy1
            val x2 = x1 * cz1 - ny * sz1
            val y2 = x1 * sz1 + ny * cz1
            return floatArrayOf(x2, y2, z1)
        }
        face(corners[4], corners[5], corners[6], corners[7], rotN(0f, 0f, 1f), col) // front
        face(corners[1], corners[0], corners[3], corners[2], rotN(0f, 0f, -1f), col) // back
        face(corners[5], corners[1], corners[2], corners[6], rotN(1f, 0f, 0f), col) // right
        face(corners[0], corners[4], corners[7], corners[3], rotN(-1f, 0f, 0f), col) // left
        face(corners[7], corners[6], corners[2], corners[3], rotN(0f, 1f, 0f), col) // top
        face(corners[0], corners[1], corners[5], corners[4], rotN(0f, -1f, 0f), col) // bottom
    }

    /**
     * UV sphere, three.js SphereGeometry layout (verified winding).
     * [colorFn] may recolor per vertex — used for the skull's moss patches.
     */
    fun sphere(cx: Float, cy: Float, cz: Float,
               rx: Float, ry: Float, rz: Float,
               col: FloatArray, latSegs: Int = 10, lonSegs: Int = 14,
               colorFn: ((x: Float, y: Float, z: Float) -> FloatArray)? = null) {
        val cols = lonSegs + 1
        val base = v.size / 9
        for (iy in 0..latSegs) {
            val vv = iy.toFloat() / latSegs
            val theta = vv * PI.toFloat()
            val sinT = sin(theta); val cosT = cos(theta)
            for (ix in 0..lonSegs) {
                val uu = ix.toFloat() / lonSegs
                val phi = uu * 2f * PI.toFloat()
                val sinP = sin(phi); val cosP = cos(phi)
                val nx = -cosP * sinT
                val ny = cosT
                val nz = sinP * sinT
                val x = cx + rx * nx
                val y = cy + ry * ny
                val z = cz + rz * nz
                val c = colorFn?.invoke(x, y, z) ?: col
                // Normal of an ellipsoid: normalize(n / r) — close enough
                // for low-poly shading to use the unit-sphere normal.
                vertex(x, y, z, nx, ny, nz, c[0], c[1], c[2])
            }
        }
        for (iy in 0 until latSegs) {
            for (ix in 0 until lonSegs) {
                val a = base + ix + cols * iy
                val b = base + ix + cols * (iy + 1)
                val c = base + (ix + 1) + cols * (iy + 1)
                val d = base + (ix + 1) + cols * iy
                tri(a, b, d); tri(b, c, d)
            }
        }
    }

    /** Open-ended cylinder (side only) + optional caps. */
    fun cylinder(cx: Float, cy: Float, cz: Float,
                 rTop: Float, rBottom: Float, h: Float,
                 col: FloatArray, sides: Int = 8, caps: Boolean = true) {
        val y0 = cy - h / 2f; val y1 = cy + h / 2f
        val base = v.size / 9
        for (iy in 0..1) {
            val y = if (iy == 0) y1 else y0 // rows run top -> bottom (three.js)
            val r = if (iy == 0) rTop else rBottom
            for (ix in 0..sides) {
                val theta = ix.toFloat() / sides * 2f * PI.toFloat()
                val nx = sin(theta); val nz = cos(theta)
                vertex(cx + r * nx, y, cz + r * nz, nx, 0f, nz, col[0], col[1], col[2])
            }
        }
        for (ix in 0 until sides) {
            val a = base + ix
            val b = base + ix + (sides + 1)
            val c = base + (ix + 1) + (sides + 1)
            val d = base + (ix + 1)
            tri(a, b, d); tri(b, c, d)
        }
        if (caps) {
            // Top cap (fan, normal +Y) and bottom cap (fan, normal -Y).
            val topC = vertex(cx, y1, cz, 0f, 1f, 0f, col[0], col[1], col[2])
            val botC = vertex(cx, y0, cz, 0f, -1f, 0f, col[0], col[1], col[2])
            for (ix in 0 until sides) {
                val t0 = ix.toFloat() / sides * 2f * PI.toFloat()
                val t1 = (ix + 1).toFloat() / sides * 2f * PI.toFloat()
                val x0 = cx + rTop * sin(t0); val z0 = cz + rTop * cos(t0)
                val x1 = cx + rTop * sin(t1); val z1 = cz + rTop * cos(t1)
                val a = vertex(x0, y1, z0, 0f, 1f, 0f, col[0], col[1], col[2])
                val b = vertex(x1, y1, z1, 0f, 1f, 0f, col[0], col[1], col[2])
                tri(topC, b, a)
                val x2 = cx + rBottom * sin(t0); val z2 = cz + rBottom * cos(t0)
                val x3 = cx + rBottom * sin(t1); val z3 = cz + rBottom * cos(t1)
                val c2 = vertex(x2, y0, z2, 0f, -1f, 0f, col[0], col[1], col[2])
                val d2 = vertex(x3, y0, z3, 0f, -1f, 0f, col[0], col[1], col[2])
                tri(botC, c2, d2)
            }
        }
    }

    /** Cone pointing +Y, apex at (cx, cy + h/2). */
    fun cone(cx: Float, cy: Float, cz: Float, r: Float, h: Float,
             col: FloatArray, sides: Int = 6) {
        val y0 = cy - h / 2f; val y1 = cy + h / 2f
        // Side triangles: apex shared, base ring with slanted normals.
        val apex = vertex(cx, y1, cz, 0f, 1f, 0f, col[0], col[1], col[2])
        val slope = r / h
        for (ix in 0 until sides) {
            val t0 = ix.toFloat() / sides * 2f * PI.toFloat()
            val t1 = (ix + 1).toFloat() / sides * 2f * PI.toFloat()
            // Outward normal of the cone side at the midpoint angle.
            val tm = (t0 + t1) / 2f
            val nx = sin(tm); val nz = cos(tm)
            val nl = sqrt(nx * nx + slope * slope + nz * nz)
            val a = vertex(cx + r * sin(t0), y0, cz + r * cos(t0),
                nx / nl, slope / nl, nz / nl, col[0], col[1], col[2])
            val b = vertex(cx + r * sin(t1), y0, cz + r * cos(t1),
                nx / nl, slope / nl, nz / nl, col[0], col[1], col[2])
            tri(apex, b, a)
        }
        // Base cap.
        val botC = vertex(cx, y0, cz, 0f, -1f, 0f, col[0], col[1], col[2])
        for (ix in 0 until sides) {
            val t0 = ix.toFloat() / sides * 2f * PI.toFloat()
            val t1 = (ix + 1).toFloat() / sides * 2f * PI.toFloat()
            val a = vertex(cx + r * sin(t0), y0, cz + r * cos(t0), 0f, -1f, 0f, col[0], col[1], col[2])
            val b = vertex(cx + r * sin(t1), y0, cz + r * cos(t1), 0f, -1f, 0f, col[0], col[1], col[2])
            tri(botC, a, b)
        }
    }

    fun build(): MeshData {
        val verts = FloatArray(v.size) { v[it] }
        val indices = ShortArray(idx.size) { idx[it].toShort() }
        return MeshData(verts, indices)
    }
}

data class MeshData(val verts: FloatArray, val indices: ShortArray)

/**
 * GPU-side mesh: one VAO + VBO + IBO, plus an optional instance buffer.
 * [upload] configures attribute locations 0..2 (pos/normal/color) and, when
 * [instances] is given, locations 3..5 (offset/scale/tint) with divisor 1.
 * The instance FloatBuffer is allocated once here and reused by
 * [updateInstances], so the render loop never allocates.
 */
class GlMesh private constructor(
    val vao: Int,
    private val vbo: Int,
    private val ibo: Int,
    private val instVbo: Int,
    val indexCount: Int,
    val instanceCount: Int,
    private val instFb: java.nio.FloatBuffer?
) {
    companion object {
        fun upload(data: MeshData, instances: FloatArray? = null): GlMesh {
            val vaoArr = IntArray(1)
            val bufArr = IntArray(3) // 0 = VBO, 1 = IBO, 2 = instance VBO
            GLES30.glGenVertexArrays(1, vaoArr, 0)
            GLES30.glGenBuffers(3, bufArr, 0)
            val vao = vaoArr[0]
            val vbo = bufArr[0]
            val ibo = bufArr[1]
            val instVbo = bufArr[2]
            GLES30.glBindVertexArray(vao)

            // Vertex buffer: interleaved pos(3) normal(3) color(3).
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
            val vb = java.nio.ByteBuffer.allocateDirect(data.verts.size * 4)
                .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
            vb.put(data.verts).position(0)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.verts.size * 4, vb, GLES30.GL_STATIC_DRAW)
            val stride = 9 * 4
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, stride, 0)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, stride, 3 * 4)
            GLES30.glEnableVertexAttribArray(2)
            GLES30.glVertexAttribPointer(2, 3, GLES30.GL_FLOAT, false, stride, 6 * 4)

            // Index buffer (bound to the VAO).
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ibo)
            val ib = java.nio.ByteBuffer.allocateDirect(data.indices.size * 2)
                .order(java.nio.ByteOrder.nativeOrder()).asShortBuffer()
            ib.put(data.indices).position(0)
            GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, data.indices.size * 2, ib, GLES30.GL_STATIC_DRAW)

            var instCount = 0
            var instFb: java.nio.FloatBuffer? = null
            if (instances != null) {
                instCount = instances.size / 7
                instFb = java.nio.ByteBuffer.allocateDirect(instances.size * 4)
                    .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
                instFb.put(instances).position(0)
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instVbo)
                GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, instances.size * 4, instFb, GLES30.GL_DYNAMIC_DRAW)
                val iStride = 7 * 4
                GLES30.glEnableVertexAttribArray(3)
                GLES30.glVertexAttribPointer(3, 3, GLES30.GL_FLOAT, false, iStride, 0)
                GLES30.glVertexAttribDivisor(3, 1)
                GLES30.glEnableVertexAttribArray(4)
                GLES30.glVertexAttribPointer(4, 1, GLES30.GL_FLOAT, false, iStride, 3 * 4)
                GLES30.glVertexAttribDivisor(4, 1)
                GLES30.glEnableVertexAttribArray(5)
                GLES30.glVertexAttribPointer(5, 3, GLES30.GL_FLOAT, false, iStride, 4 * 4)
                GLES30.glVertexAttribDivisor(5, 1)
            }
            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
            return GlMesh(vao, vbo, ibo, if (instances != null) instVbo else 0,
                data.indices.size, instCount, instFb)
        }
    }

    /** Draw a static mesh (instance attribs fed as constants). */
    fun draw() {
        GLES30.glBindVertexArray(vao)
        GLES30.glDisableVertexAttribArray(3)
        GLES30.glDisableVertexAttribArray(4)
        GLES30.glDisableVertexAttribArray(5)
        GLES30.glVertexAttrib3f(3, 0f, 0f, 0f)
        GLES30.glVertexAttrib1f(4, 1f)
        GLES30.glVertexAttrib3f(5, 1f, 1f, 1f)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_SHORT, 0)
        GLES30.glBindVertexArray(0)
    }

    /** Draw the first [count] instances. */
    fun drawInstanced(count: Int) {
        if (count <= 0) return
        GLES30.glBindVertexArray(vao)
        GLES30.glDrawElementsInstanced(
            GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_SHORT, 0,
            minOf(count, instanceCount)
        )
        GLES30.glBindVertexArray(0)
    }

    /**
     * Rewrite the instance buffer from a reused FloatArray.
     * Allocation-free: the staging FloatBuffer was created in [upload].
     */
    fun updateInstances(data: FloatArray) {
        val fb = instFb ?: return
        if (instVbo == 0) return
        fb.clear()
        fb.put(data)
        fb.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instVbo)
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, data.size * 4, fb)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    fun delete() {
        GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
        GLES30.glDeleteBuffers(3, intArrayOf(vbo, ibo, instVbo), 0)
    }
}
