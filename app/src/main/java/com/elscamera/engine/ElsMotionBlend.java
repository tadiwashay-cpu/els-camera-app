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

    /** Where the smallest copy's movement starts from: tries every place up to 6 pixels (an
     *  eighth of the picture) away. Without this, small fast things (a hand) stay with the
     *  background. */
    public static final String SEARCH =
            PRECISION +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sCur;\n" +
            "uniform sampler2D sNext;\n" +
            "uniform vec2 uSize;\n" +
            CODEC +
            "void main() {\n" +
            "    vec2 e = 1.0 / uSize;\n" +
            "    vec3 c = texture2D(sCur, vTex).rgb;\n" +
            "    vec3 l = texture2D(sCur, vTex - vec2(e.x, 0.0)).rgb, r = texture2D(sCur, vTex + vec2(e.x, 0.0)).rgb;\n" +
            "    vec3 u = texture2D(sCur, vTex - vec2(0.0, e.y)).rgb, w = texture2D(sCur, vTex + vec2(0.0, e.y)).rgb;\n" +
            "    vec2 best = vec2(0.0);\n" +
            "    float least = 1000.0;\n" +
            "    for (int y = -6; y <= 6; y++) {\n" +
            "        for (int x = -6; x <= 6; x++) {\n" +
            "            vec2 o = vec2(float(x), float(y));\n" +
            "            vec2 p = vTex + o * e;\n" +
            "            vec3 k = abs(texture2D(sNext, p).rgb - c) + abs(texture2D(sNext, p - vec2(e.x, 0.0)).rgb - l) + abs(texture2D(sNext, p + vec2(e.x, 0.0)).rgb - r)\n" +
            "                   + abs(texture2D(sNext, p - vec2(0.0, e.y)).rgb - u) + abs(texture2D(sNext, p + vec2(0.0, e.y)).rgb - w);\n" +
            "            // little movement is likelier than much\n" +
            "            float cost = k.r + 0.5 * (k.g + k.b) + 0.02 * length(o);\n" +
            "            if (cost < least) {\n" +
            "                least = cost;\n" +
            "                best = o * e;\n" +
            "            }\n" +
            "        }\n" +
            "    }\n" +
            "    gl_FragColor = packFlow(best);\n" +
            "}\n";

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

    /** Flow that leads out of the picture is dropped. (Whether it is right: see BLEND_TRUST.) */
    public static final String CHECK =
            PRECISION +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sFlow;\n" +
            CODEC +
            "void main() {\n" +
            "    vec2 d = unpackFlow(texture2D(sFlow, vTex));\n" +
            "    vec2 to = vTex + d;\n" +
            "    float inside = step(0.0, to.x) * step(to.x, 1.0) * step(0.0, to.y) * step(to.y, 1.0);\n" +
            "    gl_FragColor = packFlow(d * inside);\n" +
            "}\n";

    /** How far the flow can be trusted for the blur (r, 0 to 1); softened afterwards. */
    public static final String BLEND_TRUST =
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
            "    gl_FragColor = vec4(1.0 - smoothstep(0.03, 0.09, err / 9.0), 0.0, 0.0, 1.0);\n" +
            "}\n";

    /** How fast each place moves, across and down (r, g), as a texture that can be read smoothly:
     *  the packed flow can't, and its cells showed as steps along edges. */
    public static final String SPEED =
            PRECISION +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sFlow;\n" +
            CODEC +
            "void main() {\n" +
            "    gl_FragColor = vec4(abs(unpackFlow(texture2D(sFlow, vTex))) / " + f(RANGE) + ", 0.0, 1.0);\n" +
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
            "uniform sampler2D sSpeed;\n" +
            "uniform sampler2D sTrust;\n" +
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
            "    float own = length(texture2D(sSpeed, p).rg * uFull) * " + f(0.5 * SHUTTER * RANGE) + ";\n" +
            "    float shift = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)))) - 0.5;\n" +
            "    vec3 sum = c;\n" +
            "    float total = 1.0;\n" +
            "    for (int i = 0; i < " + SAMPLES + "; i++) {\n" +
            "        float t = (float(i) + 0.5 + shift) * " + f(2.0 / SAMPLES) + " - 1.0;\n" +
            "        vec2 q = p + way * t;\n" +
            "        float far = abs(t) * reach;\n" +
            "        float there = length(texture2D(sSpeed, q).rg * uFull) * " + f(0.5 * SHUTTER * RANGE) + ";\n" +
            "        // counts if what is there moves enough to pass over here, or this pixel moves\n" +
            "        // enough to pass over there\n" +
            "        float w = clamp(max(there, own) - far + 1.0, 0.0, 1.0);\n" +
            "        sum += w * texture2D(sScene, q).rgb;\n" +
            "        total += w;\n" +
            "    }\n" +
            "    return mix(c, sum / total, texture2D(sTrust, p).r);\n" +
            "}\n";
    public static final String SCENE_PLAIN =
            "uniform sampler2D sScene;\n" +
            "vec3 scene(vec2 p) {\n" +
            "    return texture2D(sScene, p).rgb;\n" +
            "}\n";

    /** How badly the movement d, seen from halfway, fits both frames: the difference between the
     *  patch it came from and the patch it goes to, in brightness and in its slopes. */
    private static final String FIT =
            "float fit(vec2 p, vec2 d, vec2 e) {\n" +
            "    float sum = 0.0;\n" +
            "    for (int y = -1; y <= 1; y++) {\n" +
            "        for (int x = -1; x <= 1; x++) {\n" +
            "            vec2 q = p + vec2(float(x), float(y)) * e * 1.5;\n" +
            "            vec3 k = abs(texture2D(sCur, q - d * 0.5).rgb - texture2D(sNext, q + d * 0.5).rgb);\n" +
            "            sum += k.r + 0.5 * (k.g + k.b);\n" +
            "        }\n" +
            "    }\n" +
            "    vec2 a = p - d * 0.5, b = p + d * 0.5;\n" +
            "    float outside = step(a.x, 0.0) + step(1.0, a.x) + step(a.y, 0.0) + step(1.0, a.y)\n" +
            "                  + step(b.x, 0.0) + step(1.0, b.x) + step(b.y, 0.0) + step(1.0, b.y);\n" +
            "    return sum / 9.0 + 0.02 * min(outside, 1.0);\n" +
            "}\n";

    private static String halfway(String rings) {
        return PRECISION +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sCur;\n" +
            "uniform sampler2D sNext;\n" +
            "uniform sampler2D sFlow;\n" +
            "uniform vec2 uSize;\n" +
            CODEC + FIT +
            "void main() {\n" +
            "    vec2 e = 1.0 / uSize;\n" +
            "    vec2 here = unpackFlow(texture2D(sFlow, vTex));\n" +
            "    vec2 best = here;\n" +
            "    float least = fit(vTex, here, e);\n" +
            "    for (int ring = 0; ring < 2; ring++) {\n" +
            "        float r = ring == 0 ? " + rings + ";\n" +
            "        for (int i = 0; i < 8; i++) {\n" +
            "            float a = 0.785398 * (float(i) + 0.5 * float(ring));\n" +
            "            vec2 d = unpackFlow(texture2D(sFlow, vTex + vec2(cos(a), sin(a)) * r * e));\n" +
            "            // something further off has to fit clearly better\n" +
            "            float k = fit(vTex, d, e) + 0.002 + 0.0002 * r;\n" +
            "            if (k < least) {\n" +
            "                least = k;\n" +
            "                best = d;\n" +
            "            }\n" +
            "        }\n" +
            "    }\n" +
            "    gl_FragColor = packFlow(best);\n" +
            "}\n";
    }

    /** The movement as seen from halfway between the two frames: of the movements found nearby,
     *  the one that makes both frames agree. Its own pass, as the flow belongs to the first frame's
     *  places, and a moving thing's edge is somewhere else by then. */
    public static final String HALF_FLOW = halfway("4.0 : 12.0");
    /** Once more from the result, closer by: spreads what fits. */
    public static final String HALF_FLOW_AGAIN = halfway("1.5 : 5.0");

    /** Evens out the halfway movement a little, without mixing things that move differently, and
     *  nothing where it fits already as it is. */
    public static final String HALF_SMOOTH =
            PRECISION +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sCur;\n" +
            "uniform sampler2D sNext;\n" +
            "uniform sampler2D sFlow;\n" +
            "uniform vec2 uSize;\n" +
            CODEC +
            "void main() {\n" +
            "    vec2 e = 1.0 / uSize;\n" +
            "    vec2 here = unpackFlow(texture2D(sFlow, vTex));\n" +
            "    vec2 sum = vec2(0.0);\n" +
            "    float total = 0.0;\n" +
            "    for (int y = -2; y <= 2; y++) {\n" +
            "        for (int x = -2; x <= 2; x++) {\n" +
            "            vec2 d = unpackFlow(texture2D(sFlow, vTex + vec2(float(x), float(y)) * e));\n" +
            "            vec2 k = (d - here) * uSize;\n" +
            "            float w = 1.0 / (1.0 + 2.0 * dot(k, k));\n" +
            "            sum += w * d;\n" +
            "            total += w;\n" +
            "        }\n" +
            "    }\n" +
            "    gl_FragColor = packFlow(sum / total);\n" +
            "}\n";

    /** How far the halfway movement can be trusted (r, 0 to 1): it has to fit, and not to be torn
     *  apart from what is around it. */
    public static final String TRUST =
            PRECISION +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sCur;\n" +
            "uniform sampler2D sNext;\n" +
            "uniform sampler2D sFlow;\n" +
            "uniform vec2 uSize;\n" +
            CODEC + FIT +
            "void main() {\n" +
            "    vec2 e = 1.0 / uSize;\n" +
            "    vec2 d = unpackFlow(texture2D(sFlow, vTex));\n" +
            "    float jump = 0.0;\n" +
            "    for (int i = 0; i < 4; i++) {\n" +
            "        vec2 o = i == 0 ? vec2(2.0, 0.0) : i == 1 ? vec2(-2.0, 0.0) : i == 2 ? vec2(0.0, 2.0) : vec2(0.0, -2.0);\n" +
            "        jump = max(jump, length((unpackFlow(texture2D(sFlow, vTex + o * e)) - d) * uSize));\n" +
            "    }\n" +
            "    float bad = smoothstep(0.03, 0.09, fit(vTex, d, e) + 0.004 * max(0.0, jump - 1.5));\n" +
            "    gl_FragColor = vec4(1.0 - bad, 0.0, 0.0, 1.0);\n" +
            "}\n";

    /** Spreads and softens the trust, so there is never an edge between what is moved and what
     *  isn't: such an edge looks like a tear. */
    public static final String SOFTEN =
            PRECISION +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sTex;\n" +
            "uniform vec2 uSize;\n" +
            "void main() {\n" +
            "    vec2 e = 2.0 / uSize;\n" +
            "    float sum = 0.0;\n" +
            "    float total = 0.0;\n" +
            "    for (int y = -3; y <= 3; y++) {\n" +
            "        for (int x = -3; x <= 3; x++) {\n" +
            "            float w = 1.0 / (1.0 + 0.3 * float(x * x + y * y));\n" +
            "            sum += w * texture2D(sTex, vTex + vec2(float(x), float(y)) * e).r;\n" +
            "            total += w;\n" +
            "        }\n" +
            "    }\n" +
            "    gl_FragColor = vec4(smoothstep(0.55, 0.95, sum / total), 0.0, 0.0, 1.0);\n" +
            "}\n";

    /** For the last pass: vec3 scene(vec2 p) halfway between this frame and the next: both moved
     *  to the halfway point and mixed. Where the movement can't be trusted (sTrust) the two are
     *  mixed as they are: soft, but never torn.
     *  With uBlend the halfway frame gets the same blur as the others. */
    public static final String SCENE_HALFWAY =
            "uniform sampler2D sScene;\n" +
            "uniform sampler2D sAfter;\n" +
            "uniform sampler2D sFlow;\n" +
            "uniform sampler2D sTrust;\n" +
            "uniform vec2 uFlowSize;\n" +
            "uniform float uBlend;\n" +
            CODEC +
            "vec3 moment(vec2 p, vec2 d, float t) {\n" +
            "    return mix(texture2D(sScene, p - d * t).rgb, texture2D(sAfter, p + d * (1.0 - t)).rgb, 0.5);\n" +
            "}\n" +
            "vec3 scene(vec2 p) {\n" +
            "    vec2 d = smoothFlow(sFlow, p, uFlowSize);\n" +
            "    float trust = texture2D(sTrust, p).r;\n" +
            "    vec3 plain = moment(p, vec2(0.0), 0.5);\n" +
            "    if (uBlend < 0.5) return mix(plain, moment(p, d, 0.5), trust);\n" +
            "    vec3 sum = vec3(0.0);\n" +
            "    for (int i = 0; i < 5; i++)\n" +
            "        sum += moment(p, d, 0.5 + " + f(SHUTTER) + " * ((float(i) + 0.5) * 0.2 - 0.5));\n" +
            "    return mix(plain, sum * 0.2, trust);\n" +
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
