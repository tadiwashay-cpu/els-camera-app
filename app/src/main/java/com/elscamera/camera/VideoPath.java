package com.elscamera.camera;

import android.view.Surface;

/** The way of the frames from the camera to the video encoder. Plain video has nothing in
 *  between. Live ELS (build 2) puts ElsRenderer here: open() makes it with the encoder's
 *  surface, input() is its getInputSurface(), end() its flush() and release() its release(). */
public interface VideoPath {
    /** Makes the path for one recording. */
    interface Maker {
        /** @param encoder Where the frames have to end up. On the recorder's thread; a
         *                 RuntimeException means this can't be done here. */
        VideoPath open(Surface encoder, Dim size, int fps);
    }

    /** Where the camera sends its frames. */
    Surface input();

    /** Filming stops: pass on what is still held back. */
    void end();

    /** The camera and the encoder don't use this any more. */
    void release();

    /** Straight from the camera to the encoder. */
    Maker PLAIN = new Maker() {
        @Override
        public VideoPath open(final Surface encoder, Dim size, int fps) {
            return new VideoPath() {
                @Override
                public Surface input() {
                    return encoder;
                }

                @Override
                public void end() {
                }

                @Override
                public void release() {
                }
            };
        }
    };
}
