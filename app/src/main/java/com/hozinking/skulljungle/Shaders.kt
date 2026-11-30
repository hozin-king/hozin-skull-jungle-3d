package com.hozinking.skulljungle

import android.opengl.GLES30
import android.util.Log

/**
 * Three tiny GLSL ES 3.00 programs. All vertex colours are baked per-vertex;
 * lighting is one Lambert sun + ambient, fog is exp2 in the fragment shader.
 *
 * Attribute locations (shared by every program):
 *   0 = position, 1 = normal, 2 = colour,
 *   3 = instance offset, 4 = instance scale, 5 = instance tint.
 */
object Shaders {
    private const val TAG = "SkullJungle"

    // ---- Lit program: every opaque mesh except terrain and sky. ----
    private const val LIT_VERT = """#version 300 es
uniform mat4 uMVP;
uniform mat4 uModel;
uniform vec3 uSunDir;
uniform vec3 uSunColor;
uniform vec3 uAmbient;
uniform vec3 uCamPos;
uniform float uTime;
uniform float uSway;
layout(location=0) in vec3 aPos;
layout(location=1) in vec3 aNormal;
layout(location=2) in vec3 aColor;
layout(location=3) in vec3 aOffset;
layout(location=4) in float aScale;
layout(location=5) in vec3 aTint;
out vec3 vColor;
out float vDist;
void main() {
    vec3 pos = aPos * aScale + aOffset;
    // Gentle wind sway, only where uSway > 0 (grass). Sway grows with height.
    pos.x += sin(uTime * 1.4 + aOffset.x * 0.6 + aOffset.z * 0.4)
             * 0.05 * uSway * max(aPos.y, 0.0);
    vec4 wp = uModel * vec4(pos, 1.0);
    vec3 n = normalize(mat3(uModel) * aNormal);
    float diff = max(dot(n, normalize(uSunDir)), 0.0);
    vColor = aColor * aTint * (uAmbient + uSunColor * diff);
    vDist = distance(wp.xyz, uCamPos);
    gl_Position = uMVP * wp;
}
"""

    private const val LIT_FRAG = """#version 300 es
precision mediump float;
uniform vec3 uFogColor;
uniform float uFogDensity;
in vec3 vColor;
in float vDist;
out vec4 fragColor;
void main() {
    float f = 1.0 - exp(-uFogDensity * uFogDensity * vDist * vDist);
    fragColor = vec4(mix(vColor, uFogColor, clamp(f, 0.0, 1.0)), 1.0);
}
"""

    // ---- Terrain program: checker (greybox) <-> grass, mixed by uMorph. ----
    private const val TERRAIN_VERT = """#version 300 es
uniform mat4 uMVP;
uniform mat4 uModel;
uniform vec3 uSunDir;
uniform vec3 uSunColor;
uniform vec3 uAmbient;
uniform vec3 uCamPos;
layout(location=0) in vec3 aPos;
layout(location=1) in vec3 aNormal;
layout(location=2) in vec3 aColor;
out vec3 vWorld;
out vec3 vLight;
out float vDist;
void main() {
    vec4 wp = uModel * vec4(aPos, 1.0);
    vec3 n = normalize(mat3(uModel) * aNormal);
    float diff = max(dot(n, normalize(uSunDir)), 0.0);
    vLight = uAmbient + uSunColor * diff;
    vWorld = wp.xyz;
    vDist = distance(wp.xyz, uCamPos);
    gl_Position = uMVP * wp;
}
"""

    private const val TERRAIN_FRAG = """#version 300 es
precision mediump float;
uniform float uMorph;
uniform vec3 uFogColor;
uniform float uFogDensity;
in vec3 vWorld;
in vec3 vLight;
in float vDist;
out vec4 fragColor;
float hash(vec2 p) {
    return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453);
}
void main() {
    // Greybox checker, 2 m cells.
    vec2 cell = floor(vWorld.xz / 2.0);
    float chk = mod(cell.x + cell.y, 2.0);
    vec3 grey = mix(vec3(0.60), vec3(0.42), chk);
    // Jungle grass: two greens varied per cell, darker in the dips.
    float h = hash(cell);
    vec3 grass = mix(vec3(0.13, 0.34, 0.10), vec3(0.23, 0.48, 0.14), h);
    grass *= 0.85 + 0.30 * clamp(vWorld.y * 0.25 + 0.5, 0.0, 1.0);
    vec3 base = mix(grey, grass, uMorph);
    vec3 col = base * vLight;
    float f = 1.0 - exp(-uFogDensity * uFogDensity * vDist * vDist);
    fragColor = vec4(mix(col, uFogColor, clamp(f, 0.0, 1.0)), 1.0);
}
"""

    // ---- Sky dome: vertical gradient + sun glow. ----
    private const val SKY_VERT = """#version 300 es
uniform mat4 uMVP;
layout(location=0) in vec3 aPos;
out vec3 vDir;
void main() {
    vDir = aPos;
    vec4 p = uMVP * vec4(aPos, 1.0);
    gl_Position = p.xyww; // pin to far plane
}
"""

    private const val SKY_FRAG = """#version 300 es
precision mediump float;
uniform vec3 uZenith;
uniform vec3 uHorizon;
uniform vec3 uSunDir;
uniform vec3 uSunColor;
in vec3 vDir;
out vec4 fragColor;
void main() {
    vec3 d = normalize(vDir);
    float t = clamp(d.y, 0.0, 1.0);
    vec3 col = mix(uHorizon, uZenith, pow(t, 0.75));
    float s = max(dot(d, normalize(uSunDir)), 0.0);
    col += uSunColor * (pow(s, 90.0) * 0.9 + pow(s, 8.0) * 0.18);
    fragColor = vec4(col, 1.0);
}
"""

    class Program(val id: Int, val uniforms: Map<String, Int>) {
        fun u(name: String): Int = uniforms[name] ?: -1
    }

    private fun compile(type: Int, src: String, name: String): Int {
        val sh = GLES30.glCreateShader(type)
        GLES30.glShaderSource(sh, src)
        GLES30.glCompileShader(sh)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(sh, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.e(TAG, "compile $name failed: ${GLES30.glGetShaderInfoLog(sh)}")
            GLES30.glDeleteShader(sh)
            return 0
        }
        return sh
    }

    fun build(vsSrc: String, fsSrc: String, uniformNames: Array<String>): Program? {
        val vs = compile(GLES30.GL_VERTEX_SHADER, vsSrc, "vertex")
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, fsSrc, "fragment")
        if (vs == 0 || fs == 0) return null
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.e(TAG, "link failed: ${GLES30.glGetProgramInfoLog(prog)}")
            return null
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        val map = HashMap<String, Int>()
        for (n in uniformNames) map[n] = GLES30.glGetUniformLocation(prog, n)
        return Program(prog, map)
    }

    fun lit(): Program? = build(
        LIT_VERT, LIT_FRAG,
        arrayOf("uMVP", "uModel", "uSunDir", "uSunColor", "uAmbient", "uCamPos",
            "uTime", "uSway", "uFogColor", "uFogDensity")
    )

    fun terrain(): Program? = build(
        TERRAIN_VERT, TERRAIN_FRAG,
        arrayOf("uMVP", "uModel", "uSunDir", "uSunColor", "uAmbient", "uCamPos",
            "uMorph", "uFogColor", "uFogDensity")
    )

    fun sky(): Program? = build(
        SKY_VERT, SKY_FRAG,
        arrayOf("uMVP", "uZenith", "uHorizon", "uSunDir", "uSunColor")
    )
}
