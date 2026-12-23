package com.elscamera.engine;

import java.util.Locale;

/** ELS experimental motion blend: the shaders. A finished (stabilized) frame gets the blur a
 *  slower shutter would have given it, from the movement of every part of the picture between it
 *  and the next frame (optical flow), so movement looks smooth instead of stepping.
 *
 *  The flow is measured on small grey copies, coarse to fine: LEVELS sizes, each half the last,
 *  FLOW_WIDTH wide at the finest. Every pass is one fragment shader (GLSL ES 1.00). Flow is
 *  kept as a share of the picture's size (so it needs no scaling between levels), 16 bits a
 *  direction in an RGBA8 texture. Where the frame moved along the flow doesn't look like the next
 *  frame (hidden behind something, or measured wrongly), the flow is faded out: no blur rather
 *  than a wrong one.
 *
 *  Texture formats: a "grey" texture holds brightness and its slope across and down (r, g, b).
 */
public class ElsMotionBlend {
    public static final String PREF = "preference_els_finish_blend";
    /** Preference: 60 frames a second, with a new frame made between every two. */
    public static final String PREF_60 = "preference_els_finish_60";
    public static final int LEVELS = 4;
    public static final int FLOW_WIDTH = 384;
    /** The most movement between two frames that can be stored, as a share of the size. */
    static final float RANGE = 0.125f;
    /** How long the virtual shutter is open, in frames (0.5 is film's 180 degrees). */
    static final float SHUTTER = 0.5f;
    static final int SAMPLES = 9;

    private static final String PRECISION =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n";

    public static final String VERTEX =
            "attribute vec4 aPosition;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "    gl_Position = aPosition;\n" +
            "    vTex = aPosition.xy * 0.5 + 0.5;\n" +
            "}\n";

    private static String f(double v) {
        return String.format(Locale.US, "%.6f", v);
    }

    private static final String CODEC =
            "vec2 unpackFlow(vec4 p) {\n" +
            "    vec2 u = (floor(p.rb * 255.0 + 0.5) * 256.0 + floor(p.ga * 255.0 + 0.5)) - 32768.0;\n" +
            "    return u * " + f(RANGE / 32767.0 * 1000.0) + " * 0.001;\n" +
            "}\n" +
            "vec4 packFlow(vec2 d) {\n" +
            "    vec2 u = floor(clamp(d / " + f(RANGE) + ", -1.0, 1.0) * 32767.0 + 32768.5);\n" +
            "    vec2 hi = floor(u / 256.0);\n" +
            "    vec2 lo = u - hi * 256.0;\n" +
            "    return vec4(hi.x, lo.x, hi.y, lo.y) / 255.0;\n" +
            "}\n" +
            "vec2 smoothFlow(sampler2D s, vec2 p, vec2 size) {\n" +
            "    vec2 t = p * size - 0.5;\n" +
            "    vec2 b = floor(t);\n" +
            "    vec2 w = t - b;\n" +
            "    vec2 o = (b + 0.5) / size;\n" +
            "    vec2 e = 1.0 / size;\n" +
            "    return mix(mix(unpackFlow(texture2D(s, o)), unpackFlow(texture2D(s, o + vec2(e.x, 0.0))), w.x),\n" +
            "               mix(unpackFlow(texture2D(s, o + vec2(0.0, e.y))), unpackFlow(texture2D(s, o + e)), w.x), w.y);\n" +
            "}\n";

    /** The finest grey copy, from the full frame. uTexel: one pixel of the copy. */
    public static final String GREY_FIRST = grey(
            "    vec2 q = uTexel * 0.25;\n" +
            "    vec3 c = texture2D(sTex, p - q).rgb + texture2D(sTex, p + q).rgb\n" +
            "           + texture2D(sTex, p + vec2(q.x, -q.y)).rgb + texture2D(sTex, p + vec2(-q.x, q.y)).rgb;\n" +
            "    return dot(c, vec3(0.299, 0.587, 0.114)) * 0.25;\n");
    /** Each next one, from the one before (one smooth lookup averages 2x2 pixels). */
    public static final String GREY_NEXT = grey("    return texture2D(sTex, p).r;\n");

    private static String grey(String body) {
        return PRECISION +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sTex;\n" +
            "uniform vec2 uTexel;\n" +
            "float grey(vec2 p) {\n" + body + "}\n" +
            "void main() {\n" +
            "    float gx = grey(vTex + vec2(uTexel.x, 0.0)) - grey(vTex - vec2(uTexel.x, 0.0));\n" +
            "    float gy = grey(vTex + vec2(0.0, uTexel.y)) - grey(vTex - vec2(0.0, uTexel.y));\n" +
            "    gl_FragColor = vec4(grey(vTex), gx * 0.5 + 0.5, gy * 0.5 + 0.5, 1.0);\n" +
            "}\n";
    }

    /** One level: starts from the coarser level's flow (uHasInit) and refines it, 5x5
     *  Lucas-Kanade. Where there is no texture to go by, the start is kept. */
    public static final String FLOW =
            PRECISION +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sCur;\n" +
            "uniform sampler2D sNext;\n" +
            "uniform sampler2D sInit;\n" +
            "uniform vec2 uSize;\n" +
            "uniform vec2 uInitSize;\n" +
            "uniform float uHasInit;\n" +
            CODEC +
            "void main() {\n" +
            "    vec2 e = 1.0 / uSize;\n" +
            "    vec2 d = uHasInit > 0.5 ? smoothFlow(sInit, vTex, uInitSize) : vec2(0.0);\n" +
            "    vec2 start = d;\n" +
            "    for (int it = 0; it < 4; it++) {\n" +
            "        float a = 0.0004, b = 0.0, c = 0.0004;\n" +
            "        vec2 r = vec2(0.0);\n" +
            "        for (int y = -2; y <= 2; y++) {\n" +
            "            for (int x = -2; x <= 2; x++) {\n" +
            "                vec2 p = vTex + vec2(float(x), float(y)) * e;\n" +
            "                vec3 t = texture2D(sCur, p).rgb;\n" +
            "                vec2 g = t.gb - 0.50196;\n" +
            "                float w = 1.0 - 0.1 * float(x * x + y * y);\n" +
            "                float diff = texture2D(sNext, p + d).r - t.r;\n" +
            "                // a pixel that differs a lot belongs to something else: count it less\n" +
            "                w *= 1.0 / (1.0 + 60.0 * diff * diff);\n" +
            "                a += w * g.x * g.x;\n" +
            "                b += w * g.x * g.y;\n" +
            "                c += w * g.y * g.y;\n" +
            "                r += w * diff * g;\n" +
            "            }\n" +
            "        }\n" +
            "        float det = a * c - b * b;\n" +
            "        vec2 move = -vec2(c * r.x - b * r.y, a * r.y - b * r.x) / max(det, 0.00000001);\n" +
            "        d += clamp(move, -1.5, 1.5) * e;\n" +
            "    }\n" +
            "    // no further from the start than this level can see\n" +
            "    d = start + clamp(d - start, -3.0 * e, 3.0 * e);\n" +
            "    gl_FragColor = packFlow(d);\n" +
            "}\n";

    /** Smooths a level's flow, but not across edges in the picture; a neighbour whose movement
     *  fits the pictures better counts more. */
    public static final String SMOOTH =
            PRECISION +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sCur;\n" +
            "uniform sampler2D sNext;\n" +
            "uniform sampler2D sFlow;\n" +
            "uniform vec2 uSize;\n" +
            CODEC +
            "void main() {\n" +
            "    vec2 e = 1.0 / uSize;\n" +
            "    float here = texture2D(sCur, vTex).r;\n" +
            "    vec2 sum = vec2(0.0);\n" +
            "    float total = 0.0;\n" +
            "    for (int y = -2; y <= 2; y++) {\n" +
            "        for (int x = -2; x <= 2; x++) {\n" +
            "            vec2 p = vTex + vec2(float(x), float(y)) * e;\n" +
            "            vec2 d = unpackFlow(texture2D(sFlow, p));\n" +
            "            float dl = texture2D(sCur, p).r - here;\n" +
            "            float fit = texture2D(sNext, vTex + d).r - here;\n" +
            "            float w = 1.0 / ((1.0 + 200.0 * dl * dl) * (1.0 + 800.0 * fit * fit));\n" +
            "            sum += w * d;\n" +
            "            total += w;\n" +
            "        }\n" +
            "    }\n" +
            "    gl_FragColor = packFlow(sum / total);\n" +
            "}\n";

    /** Fades out flow that doesn't lead to the same picture in the next frame. */
    public static final String CHECK =
            PRECISION +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sCur;\n" +
            "uniform sampler2D sNext;\n" +
            "uniform sampler2D sFlow;\n" +
            "uniform vec2 uSize;\n" +
            CODEC +
            "void main() {\n" +
            "    vec2 e = 1.0 / uSize;\n" +
            "    vec2 d = unpackFlow(texture2D(sFlow, vTex));\n" +
            "    float err = 0.0;\n" +
            "    for (int y = -1; y <= 1; y++) {\n" +
            "        for (int x = -1; x <= 1; x++) {\n" +
            "            vec2 p = vTex + vec2(float(x), float(y)) * e;\n" +
            "            err += abs(texture2D(sCur, p).r - texture2D(sNext, p + d).r);\n" +
            "        }\n" +
            "    }\n" +
            "    vec2 to = vTex + d;\n" +
            "    float inside = step(0.0, to.x) * step(to.x, 1.0) * step(0.0, to.y) * step(to.y, 1.0);\n" +
            "    gl_FragColor = packFlow(d * (1.0 - smoothstep(0.05, 0.12, err / 9.0)) * inside);\n" +
            "}\n";

    /** The fastest movement nearby, so blur reaches past a moving thing's edge. */
    public static final String SPREAD =
            PRECISION +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sFlow;\n" +
            "uniform vec2 uSize;\n" +
            CODEC +
            "void main() {\n" +
            "    vec2 e = 2.0 / uSize;\n" +
            "    vec2 best = unpackFlow(texture2D(sFlow, vTex));\n" +
            "    float most = dot(best * uSize, best * uSize);\n" +
            "    for (int y = -2; y <= 2; y++) {\n" +
            "        for (int x = -2; x <= 2; x++) {\n" +
            "            vec2 o = vec2(float(x), float(y)) * e;\n" +
            "            vec2 d = unpackFlow(texture2D(sFlow, vTex + o));\n" +
            "            float m = dot(d * uSize, d * uSize);\n" +
            "            // only if its blur gets here\n" +
            "            float reach = length(o * uSize) - 1.5;\n" +
            "            if (m > most * 1.2 && " + f(0.25 * SHUTTER * SHUTTER) + " * m > reach * max(reach, 0.0)) {\n" +
            "                most = m;\n" +
            "                best = d;\n" +
            "            }\n" +
            "        }\n" +
            "    }\n" +
            "    gl_FragColor = packFlow(best);\n" +
            "}\n";

    /** For the last pass: vec3 scene(vec2 p) with the blur. uFull: the frame's size in pixels. */
    public static final String SCENE_BLENDED =
            "uniform sampler2D sScene;\n" +
            "uniform sampler2D sFlow;\n" +
            "uniform sampler2D sSpread;\n" +
            "uniform vec2 uFlowSize;\n" +
            "uniform vec2 uFull;\n" +
            "uniform float uBlend;\n" +
            CODEC +
            "vec3 scene(vec2 p) {\n" +
            "    vec3 c = texture2D(sScene, p).rgb;\n" +
            "    if (uBlend < 0.5) return c;\n" +
            "    vec2 way = smoothFlow(sSpread, p, uFlowSize) * " + f(0.5 * SHUTTER) + ";\n" +
            "    float reach = length(way * uFull);\n" +
            "    if (reach < 0.4) return c;\n" +
            "    float own = length(smoothFlow(sFlow, p, uFlowSize) * uFull) * " + f(0.5 * SHUTTER) + ";\n" +
            "    float shift = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)))) - 0.5;\n" +
            "    vec3 sum = c;\n" +
            "    float total = 1.0;\n" +
            "    for (int i = 0; i < " + SAMPLES + "; i++) {\n" +
            "        float t = (float(i) + 0.5 + shift) * " + f(2.0 / SAMPLES) + " - 1.0;\n" +
            "        vec2 q = p + way * t;\n" +
            "        float far = abs(t) * reach;\n" +
            "        float there = length(unpackFlow(texture2D(sFlow, q)) * uFull) * " + f(0.5 * SHUTTER) + ";\n" +
            "        // counts if what is there moves enough to pass over here, or this pixel moves\n" +
            "        // enough to pass over there\n" +
            "        float w = clamp(max(there, own) - far + 1.0, 0.0, 1.0);\n" +
            "        sum += w * texture2D(sScene, q).rgb;\n" +
            "        total += w;\n" +
            "    }\n" +
            "    return sum / total;\n" +
            "}\n";
    public static final String SCENE_PLAIN =
            "uniform sampler2D sScene;\n" +
            "vec3 scene(vec2 p) {\n" +
            "    return texture2D(sScene, p).rgb;\n" +
            "}\n";

    /** For the last pass: vec3 scene(vec2 p) halfway between this frame and the next. Both are
     *  moved to the halfway point along the flow and mixed. Where they don't agree there
     *  (something hidden or uncovered) this frame alone counts, so there is no double picture.
     *  With uBlend the halfway frame gets the same blur as the others. */
    public static final String SCENE_HALFWAY =
            "uniform sampler2D sScene;\n" +
            "uniform sampler2D sAfter;\n" +
            "uniform sampler2D sFlow;\n" +
            "uniform vec2 uFlowSize;\n" +
            "uniform float uBlend;\n" +
            CODEC +
            "vec3 moment(vec2 p, vec2 d, float t) {\n" +
            "    vec3 a = texture2D(sScene, p - d * t).rgb;\n" +
            "    vec3 b = texture2D(sAfter, p + d * (1.0 - t)).rgb;\n" +
            "    vec3 e = abs(a - b);\n" +
            "    float differ = smoothstep(0.08, 0.25, max(e.r, max(e.g, e.b)));\n" +
            "    return mix(a, b, 0.5 * (1.0 - differ));\n" +
            "}\n" +
            "vec3 scene(vec2 p) {\n" +
            "    // the flow is known at this frame's places: find the place that has moved here\n" +
            "    vec2 d = smoothFlow(sFlow, p, uFlowSize);\n" +
            "    d = smoothFlow(sFlow, p - d * 0.5, uFlowSize);\n" +
            "    d = smoothFlow(sFlow, p - d * 0.5, uFlowSize);\n" +
            "    if (uBlend < 0.5) return moment(p, d, 0.5);\n" +
            "    vec3 sum = vec3(0.0);\n" +
            "    for (int i = 0; i < 5; i++)\n" +
            "        sum += moment(p, d, 0.5 + " + f(SHUTTER) + " * ((float(i) + 0.5) * 0.2 - 0.5));\n" +
            "    return sum * 0.2;\n" +
            "}\n";

    /** The last pass for the frame halfway to the next. */
    public static String halfwayShader(boolean colour) {
        return PRECISION +
            "varying vec2 vTex;\n" +
            SCENE_HALFWAY + ending(colour);
    }

    /** The last pass, with or without the light and colour engine. */
    public static String finalShader(boolean blend, boolean colour) {
        return PRECISION +
            "varying vec2 vTex;\n" +
            (blend ? SCENE_BLENDED : SCENE_PLAIN) + ending(colour);
    }

    private static String ending(boolean colour) {
        return (colour ? ElsRenderer.afterLookUniforms() : "") +
            "void main() {\n" +
            "    vec3 c = scene(vTex);\n" +
            (colour ? ElsRenderer.afterLookBody() : "    gl_FragColor = vec4(c, 1.0);\n}\n");
    }
}
