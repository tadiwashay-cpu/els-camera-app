package com.elscamera.camera;

import android.view.Surface;

/** The way of the frames from the camera to the video encoder. Plain video has nothing in
 *  between; live ELS has ElsPath. */
public interface VideoPath {
    /** Makes the path for one recording. */
    interface Maker {
        /** @param encoder Where the frames have to end up. On the recorder's thread; a
         *                 RuntimeException means this can't be done here. */
        VideoPath open(Surface encoder, Dim size, int fps);
    }

    /** Where the camera sends its frames. */
    Surface input();

    /** @param readoutNs How long the sensor takes from its first to its last row, 0 if not known.
     *  @param heat      PowerManager's thermal status, or -1.
     *  @param cameraFps What the camera reports, 0 if not known. */
    default void eachSecond(long readoutNs, int heat, float cameraFps) {
    }

    /** The user chose a point in the camera's picture, 0 to 1 from its top left. */
    default void touch(float u, float v) {
    }

    /** Filming stops: pass on what is still held back. May take a while, and the encoder has to
     *  go on taking frames meanwhile, so not on the encoder's thread. */
    default void end() {
    }

    /** The camera and the encoder don't use this any more. */
    default void release() {
    }

    /** Straight from the camera to the encoder. */
    Maker PLAIN = (encoder, size, fps) -> () -> encoder;
}
