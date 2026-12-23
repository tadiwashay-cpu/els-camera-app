package com.elscamera.engine;

import java.util.Locale;

/** ELS Phase 9: temporal noise reduction for video.
 *
 *  Noise changes from frame to frame; the scene mostly doesn't. So each recorded frame is
 *  blended with the next stored frame (always there, thanks to the stabilization lookahead),
 *  lined up using the camera's rotation between the two that the stabilization already knows.
 *  Where the two differ by more than noise would (something moved, or the alignment is off),
 *  the blend fades out, so moving things don't leave ghosts.
 *
 *  Blending half and half with one other frame cuts random noise by about a third
 *  (1 / sqrt 2), at the cost of one or two extra texture reads a pixel. It works on the frame
 *  before any brightening, where noise is still small. The same maths runs in the shader (see
 *  SHADER) and here, where it can be tested.
 */
public class ElsTemporalNr {
    /** The most of the next frame mixed in (0.5 = an equal average). */
    public static final float MAX_BLEND = 0.5f;
    /** Differences (largest of R, G, B, 0-1) up to LOW count as noise; from HIGH as movement. */
    public static final float LOW = 0.03f, HIGH = 0.09f;
    /** When finishing: as LOW and HIGH, but for the average of a small patch, where noise mostly
     *  cancels out and movement doesn't. In a dark place a moving thing differs less from what is
     *  behind it, and brightening makes what is left of it visible: so less is taken for noise
     *  there (DARK_SHARE of it at black, all from FULL_FROM up). */
    public static final float PATCH_LOW = 0.012f, PATCH_HIGH = 0.045f, DARK_SHARE = 0.35f, FULL_FROM = 0.25f;

    /** The share a neighbouring frame gets when finishing, as the shader in ElsFinisher.
     *  @param d The patches' difference in brightness. @param y The patch's brightness. */
    public static float patchWeight(float d, float y) {
        float k = DARK_SHARE + (1.0f - DARK_SHARE) * Math.min(1.0f, Math.max(0.0f, y / FULL_FROM));
        return MAX_BLEND * (1.0f - smoothstep(PATCH_LOW * k, PATCH_HIGH * k, d));
    }

    private static float smoothstep(float a, float b, float x) {
        float t = Math.max(0.0f, Math.min(1.0f, (x - a) / (b - a)));
        return t * t * (3.0f - 2.0f * t);
    }

    /** How much of the next frame's colour (nr, ng, nb) to mix into this frame's (r, g, b). */
    public static float weight(float r, float g, float b, float nr, float ng, float nb) {
        float d = Math.max(Math.abs(r - nr), Math.max(Math.abs(g - ng), Math.abs(b - nb)));
        return MAX_BLEND * (1.0f - smoothstep(LOW, HIGH, d));
    }

    private static String f(float v) {
        return String.format(Locale.US, "%.4f", v);
    }

    /** Shader code: blends c with nextColour() (declared by the shader) where uTnr is on. */
    public static final String SHADER =
            "    // Phase 9 temporal noise reduction: blend with the next frame, lined up (see ElsTemporalNr)\n" +
            "    if (uTnr > 0.0 && vTex2.x >= 0.0 && vTex2.x <= 1.0 && vTex2.y >= 0.0 && vTex2.y <= 1.0) {\n" +
            "        vec3 nc = nextColour();\n" +
            "        vec3 e = abs(c - nc);\n" +
            "        float d = max(e.r, max(e.g, e.b));\n" +
            "        c = mix(c, nc, uTnr * " + f(MAX_BLEND) + " * (1.0 - smoothstep(" + f(LOW) + ", " + f(HIGH) + ", d)));\n" +
            "    }\n";
}
