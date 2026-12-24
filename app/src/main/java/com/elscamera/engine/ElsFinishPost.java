package com.elscamera.engine;

import android.opengl.GLES20;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** ELS finish-after: what happens to a frame after it has been stabilized and before it is
 *  encoded: the experimental motion blend (ElsMotionBlend) and the light and colour engine.
 *
 *  Draw stabilized frame i into getTarget(i), call sceneDone(i), then draw(i, ...) into the
 *  encoder. With halfway frames, drawHalfway(i) after draw(i, true) makes the frame between i
 *  and i + 1 from the same flow. The motion blend and the halfway frames need the next frame
 *  too: with either on, draw frame i after sceneDone(i + 1). Everything on the thread with the OpenGL context.
 */
public class ElsFinishPost {
    /** ElsRenderer.AFTER_UNIFORMS for the light alone, colours as filmed. */
    public static final float[] NO_LOOK = {1.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f};
    /** Low contrast and colour. */
    public static final float[] FLAT_LOOK = {ElsRenderer.FLAT_SAT, 0.0f, ElsRenderer.FLAT_CONTRAST, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f};
    private static final int LEVELS = ElsMotionBlend.LEVELS;

    private final int width, height;
    private final boolean blend;
    private final boolean moves; // the blend or the halfway frames: both need the flow
    private final ElsToneTrack tone; // null without colour
    private final float[] look;
    private final float gridScale;
    private final FloatBuffer quad;
    private final int slots;
    private final int[] scene, sceneFbo;
    private int greyFirst, greyNext, search, flow, smooth, check, spread, blendTrust, speed, soften;
    private int halfFlow, halfFlowAgain, halfSmooth, trust;
    private final int last, halfway;
    private final int flowWidth, flowHeight;
    private final int[][] grey = new int[2][LEVELS];
    private final int[] flowA = new int[LEVELS], flowB = new int[LEVELS];
    private int checked, spreadTexture, searched, speedTexture, rawTrust, blendTrustTexture, workFbo;
    private int halfA, halfB, halfTrust; // for the halfway frames
    private int gridTexture;
    private byte[] uploadedGrid;

    /**
     * @param tone The light engine's values for the video, or null for no light or colour.
     * @param look  Values for ElsRenderer.AFTER_UNIFORMS, only used with tone.
     * @param crop How much the stabilized view is cropped.
     * @throws RuntimeException if this phone can't do it (e.g. not enough memory).
     */
    public ElsFinishPost(int width, int height, boolean blend, boolean halfwayFrames, ElsToneTrack tone, float[] look, double crop) {
        this.width = width;
        this.height = height;
        this.blend = blend;
        this.moves = blend || halfwayFrames;
        this.tone = tone;
        this.look = look;
        this.gridScale = (float)(1.0 / crop);
        slots = moves ? 2 : 1;
        scene = new int[slots];
        sceneFbo = new int[slots];
        // the smallest level must halve evenly
        int even = 1 << (LEVELS - 1);
        flowWidth = ElsMotionBlend.FLOW_WIDTH;
        flowHeight = Math.max(even * 4, Math.round(flowWidth * height / (float)width / even) * even);
        quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
        while( GLES20.glGetError() != GLES20.GL_NO_ERROR ) {
            // not this class's
        }
        last = program(ElsMotionBlend.finalShader(blend, tone != null));
        halfway = halfwayFrames ? program(ElsMotionBlend.halfwayShader(tone != null)) : 0;
        for(int i = 0; i < slots; i++) {
            scene[i] = texture(width, height, GLES20.GL_LINEAR);
            int[] id = new int[1];
            GLES20.glGenFramebuffers(1, id, 0);
            sceneFbo[i] = id[0];
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, id[0]);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, scene[i], 0);
            if( GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE )
                throw new RuntimeException("frame texture incomplete");
        }
        if( moves ) {
            greyFirst = program(ElsMotionBlend.GREY_FIRST);
            greyNext = program(ElsMotionBlend.GREY_NEXT);
            flow = program(ElsMotionBlend.FLOW);
            smooth = program(ElsMotionBlend.SMOOTH);
            search = program(ElsMotionBlend.SEARCH);
            soften = program(ElsMotionBlend.SOFTEN);
            if( blend ) {
                check = program(ElsMotionBlend.CHECK);
                spread = program(ElsMotionBlend.SPREAD);
                blendTrust = program(ElsMotionBlend.BLEND_TRUST);
                speed = program(ElsMotionBlend.SPEED);
            }
            if( halfwayFrames ) {
                halfFlow = program(ElsMotionBlend.HALF_FLOW);
                halfFlowAgain = program(ElsMotionBlend.HALF_FLOW_AGAIN);
                halfSmooth = program(ElsMotionBlend.HALF_SMOOTH);
                trust = program(ElsMotionBlend.TRUST);
            }
            for(int l = 0; l < LEVELS; l++) {
                int w = flowWidth >> l, h = flowHeight >> l;
                grey[0][l] = texture(w, h, GLES20.GL_LINEAR);
                grey[1][l] = texture(w, h, GLES20.GL_LINEAR);
                flowA[l] = texture(w, h, GLES20.GL_NEAREST);
                flowB[l] = texture(w, h, GLES20.GL_NEAREST);
            }
            searched = texture(flowWidth >> (LEVELS - 1), flowHeight >> (LEVELS - 1), GLES20.GL_NEAREST);
            rawTrust = texture(flowWidth, flowHeight, GLES20.GL_LINEAR);
            if( blend ) {
                checked = texture(flowWidth, flowHeight, GLES20.GL_NEAREST);
                spreadTexture = texture(flowWidth, flowHeight, GLES20.GL_NEAREST);
                speedTexture = texture(flowWidth, flowHeight, GLES20.GL_LINEAR);
                blendTrustTexture = texture(flowWidth, flowHeight, GLES20.GL_LINEAR);
            }
            if( halfwayFrames ) {
                halfA = texture(flowWidth, flowHeight, GLES20.GL_NEAREST);
                halfB = texture(flowWidth, flowHeight, GLES20.GL_NEAREST);
                halfTrust = texture(flowWidth, flowHeight, GLES20.GL_LINEAR);
            }
            int[] id = new int[1];
            GLES20.glGenFramebuffers(1, id, 0);
            workFbo = id[0];
        }
        if( tone != null )
            gridTexture = texture(0, 0, GLES20.GL_LINEAR);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        int error = GLES20.glGetError();
        if( error != GLES20.GL_NO_ERROR )
            throw new RuntimeException("OpenGL error " + error);
    }

    private int viewX, viewY, viewWidth, viewHeight;

    /** Where the whole picture goes on the output, if that only shows a part. */
    public void setView(int x, int y, int w, int h) {
        viewWidth = w;
        viewHeight = h;
        viewX = x;
        viewY = y;
    }

    /** The framebuffer to draw stabilized frame index into (full size). */
    public int getTarget(int index) {
        return sceneFbo[index % slots];
    }

    public void sceneDone(int index) {
        if( !moves )
            return;
        int[] g = grey[index % 2];
        for(int l = 0; l < LEVELS; l++) {
            int w = flowWidth >> l, h = flowHeight >> l;
            int p = l == 0 ? greyFirst : greyNext;
            begin(p, g[l], w, h);
            bind(p, 0, "sTex", l == 0 ? scene[index % slots] : g[l - 1]);
            GLES20.glUniform2f(loc(p, "uTexel"), 1.0f / w, 1.0f / h);
            drawQuad(p);
        }
    }

    /** Draws frame index into the current surface.
     *  @param haveNext Whether sceneDone(index + 1) has been called (only for the flow). */
    public void draw(int index, boolean haveNext) {
        boolean moving = moves && haveNext;
        if( moving )
            measureFlow(grey[index % 2], grey[(index + 1) % 2]);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(viewX, viewY, viewWidth, viewHeight);
        GLES20.glUseProgram(last);
        bind(last, 0, "sScene", scene[index % slots]);
        if( blend ) {
            bind(last, 1, "sSpeed", speedTexture);
            bind(last, 2, "sSpread", spreadTexture);
            bind(last, 4, "sTrust", blendTrustTexture);
            GLES20.glUniform2f(loc(last, "uFlowSize"), flowWidth, flowHeight);
            GLES20.glUniform2f(loc(last, "uFull"), width, height);
            GLES20.glUniform1f(loc(last, "uBlend"), moving ? 1.0f : 0.0f);
        }
        finish(last, index);
    }

    /** Draws the frame halfway between frame index and the next, right after draw(index, true). */
    public void drawHalfway(int index) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(viewX, viewY, viewWidth, viewHeight);
        GLES20.glUseProgram(halfway);
        bind(halfway, 0, "sScene", scene[index % slots]);
        bind(halfway, 1, "sFlow", halfA);
        bind(halfway, 4, "sTrust", halfTrust);
        bind(halfway, 2, "sAfter", scene[(index + 1) % slots]);
        GLES20.glUniform2f(loc(halfway, "uFlowSize"), flowWidth, flowHeight);
        GLES20.glUniform1f(loc(halfway, "uBlend"), blend ? 1.0f : 0.0f);
        finish(halfway, index);
    }

    /** The light and colour, and the drawing. */
    private void finish(int last, int index) {
        if( tone != null ) {
            float[] t = tone.get(index);
            String[] names = ElsRenderer.AFTER_UNIFORMS;
            for(int i = 0; i < names.length; i++) {
                float v = look[i];
                if( names[i].equals("uBlack") )
                    v = t[0];
                else if( names[i].equals("uGamma") )
                    v = t[1];
                else if( names[i].equals("uLift") )
                    v = t[2];
                GLES20.glUniform1f(loc(last, names[i]), v);
            }
            byte[] grid = tone.getGrid(index);
            bind(last, 3, "sGrid", gridTexture);
            if( grid != null && grid != uploadedGrid ) {
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, ElsLocalTone.GRID_WIDTH, ElsLocalTone.GRID_HEIGHT, 0,
                        GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(grid));
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4);
                uploadedGrid = grid;
            }
            GLES20.glUniform1f(loc(last, "uLocal"), grid != null ? 1.0f : 0.0f);
            GLES20.glUniform1f(loc(last, "uGridScale"), gridScale);
        }
        drawQuad(last);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
    }

    private void measureFlow(int[] cur, int[] next) {
        int top = LEVELS - 1;
        begin(search, searched, flowWidth >> top, flowHeight >> top);
        bind(search, 0, "sCur", cur[top]);
        bind(search, 1, "sNext", next[top]);
        GLES20.glUniform2f(loc(search, "uSize"), flowWidth >> top, flowHeight >> top);
        drawQuad(search);
        for(int l = LEVELS - 1; l >= 0; l--) {
            int w = flowWidth >> l, h = flowHeight >> l;
            boolean init = l < LEVELS - 1;
            begin(flow, flowA[l], w, h);
            bind(flow, 0, "sCur", cur[l]);
            bind(flow, 1, "sNext", next[l]);
            bind(flow, 2, "sInit", init ? flowB[l + 1] : searched);
            GLES20.glUniform2f(loc(flow, "uSize"), w, h);
            GLES20.glUniform2f(loc(flow, "uInitSize"), init ? w / 2 : w, init ? h / 2 : h);
            GLES20.glUniform1f(loc(flow, "uHasInit"), 1.0f);
            drawQuad(flow);
            fromFlow(smooth, flowB[l], cur[l], next[l], flowA[l], w, h);
        }
        if( blend ) {
            fromFlow(check, checked, cur[0], next[0], flowB[0], flowWidth, flowHeight);
            fromFlow(spread, spreadTexture, cur[0], next[0], checked, flowWidth, flowHeight);
            fromFlow(speed, speedTexture, cur[0], next[0], checked, flowWidth, flowHeight);
            fromFlow(blendTrust, rawTrust, cur[0], next[0], flowB[0], flowWidth, flowHeight);
            soften(blendTrustTexture);
        }
        if( halfway != 0 ) {
            fromFlow(halfFlow, halfA, cur[0], next[0], flowB[0], flowWidth, flowHeight);
            fromFlow(halfFlowAgain, halfB, cur[0], next[0], halfA, flowWidth, flowHeight);
            fromFlow(halfSmooth, halfA, cur[0], next[0], halfB, flowWidth, flowHeight);
            fromFlow(trust, rawTrust, cur[0], next[0], halfA, flowWidth, flowHeight);
            soften(halfTrust);
        }
    }

    private void soften(int target) {
        begin(soften, target, flowWidth, flowHeight);
        bind(soften, 0, "sTex", rawTrust);
        GLES20.glUniform2f(loc(soften, "uSize"), flowWidth, flowHeight);
        drawQuad(soften);
    }

    private void fromFlow(int program, int target, int cur, int next, int flowTexture, int w, int h) {
        begin(program, target, w, h);
        bind(program, 0, "sCur", cur);
        bind(program, 1, "sNext", next);
        bind(program, 2, "sFlow", flowTexture);
        GLES20.glUniform2f(loc(program, "uSize"), w, h);
        drawQuad(program);
    }

    private void begin(int program, int target, int w, int h) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, workFbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, target, 0);
        GLES20.glViewport(0, 0, w, h);
        GLES20.glUseProgram(program);
    }

    private static int loc(int program, String name) {
        return GLES20.glGetUniformLocation(program, name);
    }

    private static void bind(int program, int unit, String sampler, int texture) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        GLES20.glUniform1i(loc(program, sampler), unit);
    }

    private void drawQuad(int program) {
        int pos = GLES20.glGetAttribLocation(program, "aPosition");
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glEnableVertexAttribArray(pos);
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(pos);
    }

    /** With no size, only the settings (filled later). */
    private static int texture(int w, int h, int filter) {
        int[] id = new int[1];
        GLES20.glGenTextures(1, id, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0]);
        if( w > 0 )
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        return id[0];
    }

    private static int program(String fragment) {
        int p = GLES20.glCreateProgram();
        int[] types = {GLES20.GL_VERTEX_SHADER, GLES20.GL_FRAGMENT_SHADER};
        String[] sources = {ElsMotionBlend.VERTEX, fragment};
        int[] ok = new int[1];
        for(int i = 0; i < 2; i++) {
            int s = GLES20.glCreateShader(types[i]);
            GLES20.glShaderSource(s, sources[i]);
            GLES20.glCompileShader(s);
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
            if( ok[0] == 0 )
                throw new RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s));
            GLES20.glAttachShader(p, s);
            GLES20.glDeleteShader(s); // once the program goes
        }
        GLES20.glLinkProgram(p);
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if( ok[0] == 0 )
            throw new RuntimeException("program: " + GLES20.glGetProgramInfoLog(p));
        return p;
    }
    // everything goes with the OpenGL context, which only lives for one video
}
