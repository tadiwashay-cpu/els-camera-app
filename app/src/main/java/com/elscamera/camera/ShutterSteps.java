package com.elscamera.camera;

import android.hardware.camera2.CameraMetadata;

/** What has to happen between pressing the shutter and taking the photo: focus if the picture
 *  isn't sharp yet, let the flash measure the light if it will fire, then shoot. Each wait has a
 *  limit, so a camera that never answers still takes the photo.
 *  Only uses Android's constants, so it can be tested on a computer. */
public class ShutterSteps {
    public enum Step { WAIT, FOCUS, METER, SHOOT }

    static final long FOCUS_MS = 1500, METER_MS = 3000, METER_START_MS = 500;

    private final boolean focus, flashOn, flashAuto;
    private Step now = Step.WAIT;
    private long since;
    private boolean measuring;

    /** @param focus Whether this camera can focus, and the user hasn't chosen the focus. */
    public ShutterSteps(boolean focus, boolean flashOn, boolean flashAuto) {
        this.focus = focus;
        this.flashOn = flashOn;
        this.flashAuto = flashAuto;
    }

    /** The first step. States are CaptureResult.CONTROL_AF_STATE and CONTROL_AE_STATE. */
    public Step start(Integer af, Integer ae, long ms) {
        boolean sharp = af != null && (af == CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED || af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED);
        if( focus && !sharp )
            return go(Step.FOCUS, ms);
        return meterOrShoot(ae, ms);
    }

    /** For every result after the last step's request: WAIT, or the next step. */
    public Step next(Integer af, Integer ae, long ms) {
        if( now == Step.FOCUS ) {
            boolean done = af == null || af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED || af == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED;
            return done || ms - since > FOCUS_MS ? meterOrShoot(ae, ms) : Step.WAIT;
        }
        if( now == Step.METER ) {
            if( ae != null && ae == CameraMetadata.CONTROL_AE_STATE_PRECAPTURE ) {
                measuring = true;
                return ms - since > METER_MS ? go(Step.SHOOT, ms) : Step.WAIT;
            }
            boolean settled = ae == null || ae == CameraMetadata.CONTROL_AE_STATE_CONVERGED
                    || ae == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CameraMetadata.CONTROL_AE_STATE_LOCKED;
            // it may take a few frames before measuring starts, or be over between two results
            if( settled && (measuring || ms - since > METER_START_MS) || ms - since > METER_MS )
                return go(Step.SHOOT, ms);
        }
        return Step.WAIT;
    }

    private Step meterOrShoot(Integer ae, long ms) {
        boolean fires = flashOn || (flashAuto && ae != null && ae == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED);
        return go(fires ? Step.METER : Step.SHOOT, ms);
    }

    private Step go(Step step, long ms) {
        now = step;
        since = ms;
        return step;
    }
}
