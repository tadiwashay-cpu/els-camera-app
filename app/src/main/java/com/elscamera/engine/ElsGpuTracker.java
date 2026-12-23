package com.elscamera.engine;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** ELS step 3: pyramidal Lucas-Kanade point tracking on the GPU (OpenGL ES 3), the same
 *  maths as ElsMotionEstimator.trackPoint() on the CPU, which took about half of the
 *  analysis time.
 *
 *  Each frame: newFrame() makes a grey image pyramid (full, half, quarter) from the camera or
 *  video texture, the same grey copy the CPU analysis uses. ElsMotionEstimator then calls
 *  track() with the points, which runs one shader pass with one fragment per point and reads
 *  back a few bytes per point. endFrame() keeps the pyramid as the previous frame's.
 *
 *  ElsMotionEstimator only trusts this after it agrees with its own CPU tracking on a few
 *  hundred points, so a GPU that runs the shader differently can't spoil a video.
 *  Must be used on one thread with a current OpenGL ES 3 context.
 */
public class ElsGpuTracker implements ElsMotionEstimator.PointTracker {
    private static final String TAG = "ElsGpuTracker";
    private static final int LEVELS = 3;
    public static final int MAX_POINTS = 144; // ElsMotionEstimator's GRID_X * GRID_Y

    private final int width, height; // analysis size, level 0
    private final int[] levelW = new int[LEVELS], levelH = new int[LEVELS];
    private final int[][] tex = new int[2][LEVELS]; // [cur/prev][level]
    private final int[][] fbo = new int[2][LEVELS];
    private int curSet = 0;
    private boolean havePrev = false;
    private boolean haveCur = false;
    private int greyProgram, downProgram, trackProgram;
    private int outTexPos, outTexErr, outFbo;
    private final FloatBuffer quadPos, quadTex;
    private final ByteBuffer readPos, readErr;
    private final float[] pts = new float[MAX_POINTS * 4];
    private long trackNs, frames;

    private static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};

    private static final String VERTEX_SHADER =
            "uniform mat4 uTexMatrix;\n" +
            "attribute vec4 aPosition;\n" +
            "attribute vec4 aTexCoord;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "    gl_Position = aPosition;\n" +
            "    vTex = (uTexMatrix * aTexCoord).xy;\n" +
            "}\n";

    /** Level 0: the same grey as ElsRenderer's analysis shader (4 taps a pixel). Texel (x, r)
     *  holds CPU pixel (x, height - 1 - r): the CPU flips rows when reading back. */
    private static final String GREY_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "uniform mat4 uFrameMatrix;\n" +
            "uniform vec2 uSize;\n" +
            "uniform vec2 uTap;\n" +
            "void main() {\n" +
            "    vec2 p = gl_FragCoord.xy / uSize;\n" +
            "    vec3 c = texture2D(sTex, (uFrameMatrix * vec4(p + vec2(-uTap.x, -uTap.y), 0.0, 1.0)).xy).rgb\n" +
            "           + texture2D(sTex, (uFrameMatrix * vec4(p + vec2( uTap.x, -uTap.y), 0.0, 1.0)).xy).rgb\n" +
            "           + texture2D(sTex, (uFrameMatrix * vec4(p + vec2(-uTap.x,  uTap.y), 0.0, 1.0)).xy).rgb\n" +
            "           + texture2D(sTex, (uFrameMatrix * vec4(p + vec2( uTap.x,  uTap.y), 0.0, 1.0)).xy).rgb;\n" +
            "    float g = dot(c, vec3(0.299, 0.587, 0.114)) * 0.25;\n" +
            "    gl_FragColor = vec4(g, g, g, 1.0);\n" +
            "}\n";

    /** Half size: the average of 2x2 texels, paired as the CPU pairs them (rows counted from
     *  the top), so odd heights match too. */
    private static final String DOWN_SHADER =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "uniform sampler2D sSrc;\n" +
            "uniform vec2 uSrcSize;\n" +
            "uniform vec2 uDstSize;\n" +
            "void main() {\n" +
            "    float i = floor(gl_FragCoord.x);\n" +
            "    float y = uDstSize.y - 1.0 - floor(gl_FragCoord.y);\n" + // CPU row of this pixel
            "    vec2 t = vec2((2.0 * i + 1.0) / uSrcSize.x, (uSrcSize.y - 1.0 - 2.0 * y) / uSrcSize.y);\n" +
            "    float g = texture2D(sSrc, t).r;\n" +
            "    gl_FragColor = vec4(g, g, g, 1.0);\n" +
            "}\n";

    /** One fragment per point: pyramidal Lucas-Kanade as ElsMotionEstimator.trackPoint(). */
    private static final String TRACK_SHADER =
            "#version 300 es\n" +
            "precision highp float;\n" +
            "uniform sampler2D uP0, uP1, uP2, uC0, uC1, uC2;\n" +
            "uniform vec2 uS0, uS1, uS2;\n" +
            "uniform vec4 uPts[" + MAX_POINTS + "];\n" +
            "uniform int uCount;\n" +
            "layout(location = 0) out vec4 oPos;\n" +
            "layout(location = 1) out vec4 oErr;\n" +
            "float img(sampler2D t, vec2 s, vec2 p) {\n" +
            "    return texture(t, vec2((p.x + 0.5) / s.x, 1.0 - (p.y + 0.5) / s.y)).r * 255.0;\n" +
            "}\n" +
            // returns false if the point can't be followed at this level; g is the displacement
            // at this level's scale, updated
            "bool level(sampler2D P, sampler2D C, vec2 s, vec2 xy, inout vec2 g) {\n" +
            "    float a = 0.0, b = 0.0, c = 0.0;\n" +
            "    for (int j = -4; j <= 4; j++) {\n" +
            "        for (int i = -4; i <= 4; i++) {\n" +
            "            vec2 q = xy + vec2(float(i), float(j));\n" +
            "            float gx = 0.5 * (img(P, s, q + vec2(1.0, 0.0)) - img(P, s, q - vec2(1.0, 0.0)));\n" +
            "            float gy = 0.5 * (img(P, s, q + vec2(0.0, 1.0)) - img(P, s, q - vec2(0.0, 1.0)));\n" +
            "            a += gx * gx; b += gx * gy; c += gy * gy;\n" +
            "        }\n" +
            "    }\n" +
            "    float det = a * c - b * b;\n" +
            "    float minEig = 0.5 * (a + c) - sqrt(0.25 * (a - c) * (a - c) + b * b);\n" +
            "    if (det < 1.0e-6 || minEig < 0.081) return false;\n" +
            "    vec2 v = vec2(0.0);\n" +
            "    for (int it = 0; it < 10; it++) {\n" +
            "        vec2 n = xy + g + v;\n" +
            "        if (n.x < -4.0 || n.y < -4.0 || n.x > s.x + 4.0 || n.y > s.y + 4.0) return false;\n" +
            "        float bx = 0.0, by = 0.0;\n" +
            "        for (int j = -4; j <= 4; j++) {\n" +
            "            for (int i = -4; i <= 4; i++) {\n" +
            "                vec2 o = vec2(float(i), float(j));\n" +
            "                vec2 q = xy + o;\n" +
            "                float gx = 0.5 * (img(P, s, q + vec2(1.0, 0.0)) - img(P, s, q - vec2(1.0, 0.0)));\n" +
            "                float gy = 0.5 * (img(P, s, q + vec2(0.0, 1.0)) - img(P, s, q - vec2(0.0, 1.0)));\n" +
            "                float diff = img(P, s, q) - img(C, s, n + o);\n" +
            "                bx += diff * gx; by += diff * gy;\n" +
            "            }\n" +
            "        }\n" +
            "        vec2 d = vec2((c * bx - b * by) / det, (a * by - b * bx) / det);\n" +
            "        v += d;\n" +
            "        if (dot(d, d) < 1.0e-4) break;\n" +
            "    }\n" +
            "    g += v;\n" +
            "    return true;\n" +
            "}\n" +
            "vec2 pack16(float v) {\n" + // 0..65535 -> two bytes
            "    float hi = floor(v / 256.0);\n" +
            "    return vec2(hi, v - hi * 256.0) / 255.0;\n" +
            "}\n" +
            "void main() {\n" +
            "    int idx = int(gl_FragCoord.x);\n" +
            "    oPos = vec4(0.0);\n" +
            "    oErr = vec4(1.0);\n" + // failed, unless overwritten
            "    if (idx >= uCount) return;\n" +
            "    vec4 pt = uPts[idx];\n" +
            "    vec2 g = (pt.zw - pt.xy) * 0.25;\n" +
            "    if (!level(uP2, uC2, uS2, pt.xy * 0.25, g)) return;\n" +
            "    g *= 2.0;\n" +
            "    if (!level(uP1, uC1, uS1, pt.xy * 0.5, g)) return;\n" +
            "    g *= 2.0;\n" +
            "    if (!level(uP0, uC0, uS0, pt.xy, g)) return;\n" +
            "    float sum = 0.0;\n" +
            "    for (int j = -4; j <= 4; j++) {\n" +
            "        for (int i = -4; i <= 4; i++) {\n" +
            "            vec2 o = vec2(float(i), float(j));\n" +
            "            sum += abs(img(uP0, uS0, pt.xy + o) - img(uC0, uS0, pt.xy + g + o));\n" +
            "        }\n" +
            "    }\n" +
            "    if (abs(g.x) >= 127.9 || abs(g.y) >= 127.9) return;\n" +
            "    oPos = vec4(pack16(floor((g.x + 128.0) * 256.0 + 0.5)), pack16(floor((g.y + 128.0) * 256.0 + 0.5)));\n" +
            "    oErr = vec4(pack16(min(65000.0, floor(sum / 81.0 * 256.0 + 0.5))), 0.0, 1.0);\n" +
            "}\n";

    /**
     * @param width  Analysis width (as ElsMotionEstimator's).
     * @param height Analysis height.
     */
    public ElsGpuTracker(int width, int height) {
        this.width = width;
        this.height = height;
        int w = width, h = height;
        for(int l = 0; l < LEVELS; l++) {
            levelW[l] = w;
            levelH[l] = h;
            w /= 2;
            h /= 2;
        }
        quadPos = floats(new float[]{-1, -1, 1, -1, -1, 1, 1, 1});
        quadTex = floats(new float[]{0, 0, 1, 0, 0, 1, 1, 1});
        readPos = ByteBuffer.allocateDirect(MAX_POINTS * 4).order(ByteOrder.nativeOrder());
        readErr = ByteBuffer.allocateDirect(MAX_POINTS * 4).order(ByteOrder.nativeOrder());

        greyProgram = buildProgram(VERTEX_SHADER, GREY_SHADER);
        downProgram = buildProgram(VERTEX_SHADER, DOWN_SHADER);
        trackProgram = buildProgram("#version 300 es\nin vec4 aPosition;\nvoid main() {\n    gl_Position = aPosition;\n}\n", TRACK_SHADER);
        for(int set = 0; set < 2; set++) {
            GLES20.glGenTextures(LEVELS, tex[set], 0);
            GLES20.glGenFramebuffers(LEVELS, fbo[set], 0);
            for(int l = 0; l < LEVELS; l++)
                target(tex[set][l], fbo[set][l], levelW[l], levelH[l], GLES30.GL_R8, GLES30.GL_RED, GLES20.GL_LINEAR);
        }
        int[] ids = new int[2];
        GLES20.glGenTextures(2, ids, 0);
        outTexPos = ids[0];
        outTexErr = ids[1];
        GLES20.glGenFramebuffers(1, ids, 0);
        outFbo = ids[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, outTexPos);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, MAX_POINTS, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        nearest();
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, outTexErr);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, MAX_POINTS, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        nearest();
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outFbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, outTexPos, 0);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT1, GLES20.GL_TEXTURE_2D, outTexErr, 0);
        if( GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE )
            throw new RuntimeException("tracker output framebuffer incomplete");
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        int error = GLES20.glGetError();
        if( error != GLES20.GL_NO_ERROR )
            throw new RuntimeException("GL error " + error + " setting up the GPU tracker");
    }

    /** Builds the current frame's pyramid from an external (camera or video) texture.
     * @param texMatrix The texture's transform (SurfaceTexture.getTransformMatrix()). */
    public void newFrame(int oesTexture, float[] texMatrix) {
        int set = curSet;
        GLES20.glUseProgram(greyProgram);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[set][0]);
        GLES20.glViewport(0, 0, levelW[0], levelH[0]);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(greyProgram, "sTex"), 0);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(greyProgram, "uTexMatrix"), 1, false, IDENTITY, 0);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(greyProgram, "uFrameMatrix"), 1, false, texMatrix, 0);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(greyProgram, "uSize"), levelW[0], levelH[0]);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(greyProgram, "uTap"), 0.25f / levelW[0], 0.25f / levelH[0]);
        drawQuad(greyProgram);
        GLES20.glUseProgram(downProgram);
        for(int l = 1; l < LEVELS; l++) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[set][l]);
            GLES20.glViewport(0, 0, levelW[l], levelH[l]);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[set][l - 1]);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(downProgram, "sSrc"), 0);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(downProgram, "uTexMatrix"), 1, false, IDENTITY, 0);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(downProgram, "uSrcSize"), levelW[l - 1], levelH[l - 1]);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(downProgram, "uDstSize"), levelW[l], levelH[l]);
            drawQuad(downProgram);
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        haveCur = true;
    }

    /** The current frame becomes the previous one. */
    public void endFrame() {
        if( !haveCur )
            return;
        curSet = 1 - curSet;
        havePrev = true;
        haveCur = false;
        frames++;
    }

    /** Average ms per track() call so far, for the log. */
    public double getAverageTrackMs() {
        return frames == 0 ? 0.0 : trackNs / 1.0e6 / frames;
    }

    @Override
    public boolean track(int count, double[] px, double[] py, double[] gx, double[] gy, double[] qx, double[] qy, double[] err) {
        if( !havePrev || !haveCur || count <= 0 || count > MAX_POINTS )
            return false;
        long start = System.nanoTime();
        int cur = curSet, prev = 1 - curSet;
        for(int i = 0; i < count; i++) {
            pts[4 * i] = (float)px[i];
            pts[4 * i + 1] = (float)py[i];
            pts[4 * i + 2] = (float)gx[i];
            pts[4 * i + 3] = (float)gy[i];
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outFbo);
        GLES30.glDrawBuffers(2, new int[]{GLES20.GL_COLOR_ATTACHMENT0, GLES30.GL_COLOR_ATTACHMENT1}, 0);
        GLES20.glViewport(0, 0, count, 1);
        GLES20.glUseProgram(trackProgram);
        String[] names = {"uP0", "uP1", "uP2", "uC0", "uC1", "uC2"};
        for(int k = 0; k < 6; k++) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + k);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, k < 3 ? tex[prev][k] : tex[cur][k - 3]);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(trackProgram, names[k]), k);
        }
        GLES20.glUniform2f(GLES20.glGetUniformLocation(trackProgram, "uS0"), levelW[0], levelH[0]);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(trackProgram, "uS1"), levelW[1], levelH[1]);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(trackProgram, "uS2"), levelW[2], levelH[2]);
        GLES20.glUniform4fv(GLES20.glGetUniformLocation(trackProgram, "uPts"), count, pts, 0);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(trackProgram, "uCount"), count);
        int pos = GLES20.glGetAttribLocation(trackProgram, "aPosition");
        GLES20.glEnableVertexAttribArray(pos);
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quadPos);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(pos);

        readPos.position(0);
        GLES30.glReadBuffer(GLES20.GL_COLOR_ATTACHMENT0);
        GLES20.glReadPixels(0, 0, count, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readPos);
        readErr.position(0);
        GLES30.glReadBuffer(GLES30.GL_COLOR_ATTACHMENT1);
        GLES20.glReadPixels(0, 0, count, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readErr);
        GLES30.glReadBuffer(GLES20.GL_COLOR_ATTACHMENT0);
        GLES30.glDrawBuffers(1, new int[]{GLES20.GL_COLOR_ATTACHMENT0}, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        int error = GLES20.glGetError();
        if( error != GLES20.GL_NO_ERROR )
            throw new RuntimeException("GL error " + error + " in GPU tracking");

        for(int i = 0; i < count; i++) {
            int e0 = readErr.get(4 * i) & 0xff, e1 = readErr.get(4 * i + 1) & 0xff, failed = readErr.get(4 * i + 2) & 0xff;
            if( failed > 127 ) {
                err[i] = -1.0;
                qx[i] = px[i];
                qy[i] = py[i];
                continue;
            }
            int x16 = ((readPos.get(4 * i) & 0xff) << 8) | (readPos.get(4 * i + 1) & 0xff);
            int y16 = ((readPos.get(4 * i + 2) & 0xff) << 8) | (readPos.get(4 * i + 3) & 0xff);
            qx[i] = px[i] + x16 / 256.0 - 128.0;
            qy[i] = py[i] + y16 / 256.0 - 128.0;
            err[i] = ((e0 << 8) | e1) / 256.0;
        }
        trackNs += System.nanoTime() - start;
        return true;
    }

    public void release() {
        for(int set = 0; set < 2; set++) {
            GLES20.glDeleteTextures(LEVELS, tex[set], 0);
            GLES20.glDeleteFramebuffers(LEVELS, fbo[set], 0);
        }
        GLES20.glDeleteTextures(2, new int[]{outTexPos, outTexErr}, 0);
        GLES20.glDeleteFramebuffers(1, new int[]{outFbo}, 0);
        GLES20.glDeleteProgram(greyProgram);
        GLES20.glDeleteProgram(downProgram);
        GLES20.glDeleteProgram(trackProgram);
    }

    // ------------------------------------------------------------------ GL helpers

    private void drawQuad(int program) {
        int pos = GLES20.glGetAttribLocation(program, "aPosition");
        int tc = GLES20.glGetAttribLocation(program, "aTexCoord");
        GLES20.glEnableVertexAttribArray(pos);
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quadPos);
        if( tc >= 0 ) {
            GLES20.glEnableVertexAttribArray(tc);
            GLES20.glVertexAttribPointer(tc, 2, GLES20.GL_FLOAT, false, 0, quadTex);
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(pos);
        if( tc >= 0 )
            GLES20.glDisableVertexAttribArray(tc);
    }

    private static void nearest() {
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    private static void target(int texture, int framebuffer, int w, int h, int internalFormat, int format, int filter) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, internalFormat, w, h, 0, format, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texture, 0);
        if( GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE )
            throw new RuntimeException("tracker framebuffer incomplete " + w + " x " + h);
    }

    private static FloatBuffer floats(float[] values) {
        FloatBuffer b = ByteBuffer.allocateDirect(values.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(values).position(0);
        return b;
    }

    private static int buildProgram(String vertexSource, String fragmentSource) {
        int vs = compile(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        int[] status = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
        if( status[0] == 0 ) {
            String log = GLES20.glGetProgramInfoLog(program);
            GLES20.glDeleteProgram(program);
            Log.e(TAG, "link failed: " + log);
            throw new RuntimeException("GPU tracker shader link failed: " + log);
        }
        return program;
    }

    private static int compile(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if( status[0] == 0 ) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new RuntimeException("GPU tracker shader compile failed: " + log);
        }
        return shader;
    }
}
