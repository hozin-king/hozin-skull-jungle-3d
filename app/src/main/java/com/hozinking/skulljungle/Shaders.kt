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
    // Wind gusts: a slow travelling gust wave modulates a faster ripple.
    // Sway grows with height, so grass tips wave and tree canopies shiver.
    float gust = sin(uTime * 0.9 + aOffset.x * 0.15 + aOffset.z * 0.12) * 0.5 + 0.5;
    float w = sin(uTime * 1.6 + aOffset.x * 0.6 + aOffset.z * 0.4) * 0.6
            + sin(uTime * 0.7 + aOffset.z * 0.23) * 0.4;
    pos.x += w * (0.04 + 0.06 * gust) * uSway * max(aPos.y, 0.0);
    pos.z += cos(uTime * 1.1 + aOffset.x * 0.5 + aOffset.z * 0.3)
             * 0.02 * uSway * max(aPos.y, 0.0);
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
float riverDist(vec2 p) {
    float rx = 300.0 + 80.0 * sin(p.y * 0.004 + 0.5);
    float dRiver = abs(p.x - rx);
    float dLake = length(p - vec2(280.0, -260.0)) - 55.0;
    return min(dRiver, dLake);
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
    // Sandy banks near the river and lake (jungle phase only).
    float rd = riverDist(vWorld.xz);
    float sand = smoothstep(18.0, 8.0, rd) * uMorph;
    vec3 sandCol = mix(vec3(0.55, 0.45, 0.30), vec3(0.42, 0.34, 0.22), smoothstep(6.0, 2.0, rd));
    base = mix(base, sandCol, sand);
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
uniform vec3 uMid;
uniform vec3 uHorizon;
uniform vec3 uSunDir;
uniform vec3 uSunColor;
uniform vec3 uWarm;
in vec3 vDir;
out vec4 fragColor;
void main() {
    vec3 d = normalize(vDir);
    float t = clamp(d.y, 0.0, 1.0);
    // Three-stop gradient: zenith -> mid -> horizon, plus a pale haze band
    // right at the horizon so the mountains melt into the sky.
    vec3 col = mix(uHorizon, uMid, smoothstep(0.0, 0.25, t));
    col = mix(col, uZenith, smoothstep(0.2, 0.75, t));
    col += uHorizon * pow(1.0 - abs(d.y), 6.0) * 0.25;
    // Warm golden tint on the sun side of the sky.
    vec3 flatD = normalize(vec3(d.x, 0.0, d.z));
    vec3 flatS = normalize(vec3(uSunDir.x, 0.0, uSunDir.z));
    col += uWarm * pow(max(dot(flatD, flatS), 0.0), 3.0) * (1.0 - t) * 0.6;
    float s = max(dot(d, normalize(uSunDir)), 0.0);
    col += uSunColor * (pow(s, 90.0) * 0.9 + pow(s, 8.0) * 0.18);
    fragColor = vec4(col, 1.0);
}
"""

    // ---- Water: animated flow stripes + sparkle + fresnel, semi-transparent.
    // No real reflections — a cheap scrolling pattern + sun glint instead.
    private const val WATER_VERT = """#version 300 es
uniform mat4 uMVP;
uniform mat4 uModel;
uniform vec3 uCamPos;
layout(location=0) in vec3 aPos;
layout(location=1) in vec3 aNormal;
layout(location=2) in vec3 aColor;
out vec3 vWorld;
out vec3 vColor;
out float vDist;
void main() {
    vec4 wp = uModel * vec4(aPos, 1.0);
    vWorld = wp.xyz;
    vColor = aColor;
    vDist = distance(wp.xyz, uCamPos);
    gl_Position = uMVP * wp;
}
"""

    private const val WATER_FRAG = """#version 300 es
precision mediump float;
uniform float uTime;
uniform vec3 uCamPos;
uniform vec3 uFogColor;
uniform float uFogDensity;
in vec3 vWorld;
in vec3 vColor;
in float vDist;
out vec4 fragColor;
float hash(vec2 p) {
    return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453);
}
void main() {
    // Flow stripes travelling along -Z, wobbling sideways.
    float flow = sin(vWorld.z * 0.35 - uTime * 1.2 + sin(vWorld.x * 0.2) * 1.5);
    vec3 col = vColor * (0.92 + 0.16 * flow);
    // Moving sparkle: a cell glints briefly, then the pattern moves on.
    vec2 cell = floor(vWorld.xz * 2.0);
    float g = hash(cell + floor(uTime * 2.0));
    col += vec3(0.9) * step(0.985, g) * 0.5;
    // Fresnel-ish: brighter where the view grazes the surface.
    vec3 vd = normalize(uCamPos - vWorld);
    col += vec3(0.25) * pow(1.0 - vd.y, 3.0);
    float f = 1.0 - exp(-uFogDensity * uFogDensity * vDist * vDist);
    col = mix(col, uFogColor, clamp(f, 0.0, 1.0));
    fragColor = vec4(col, 0.85);
}
"""

    // ---- Blit program: copy the FBO texture to a surface (screen or
    // video encoder) with a fade factor. Fullscreen triangle strip. ----
    private const val BLIT_VERT = """#version 300 es
layout(location=0) in vec2 aPos;
layout(location=1) in vec2 aUV;
out vec2 vUV;
void main() {
    vUV = aUV;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

    private const val BLIT_FRAG = """#version 300 es
precision mediump float;
uniform sampler2D uTexture;
uniform float uFade;
in vec2 vUV;
out vec4 fragColor;
void main() {
    fragColor = vec4(texture(uTexture, vUV).rgb * uFade, 1.0);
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
        arrayOf("uMVP", "uZenith", "uMid", "uHorizon", "uSunDir", "uSunColor", "uWarm")
    )

    fun water(): Program? = build(
        WATER_VERT, WATER_FRAG,
        arrayOf("uMVP", "uModel", "uCamPos", "uTime", "uFogColor", "uFogDensity")
    )

    fun blit(): Program? = build(
        BLIT_VERT, BLIT_FRAG,
        arrayOf("uTexture", "uFade")
    )
}
