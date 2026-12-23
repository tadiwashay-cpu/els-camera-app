package com.elscamera.camera;

/** Which way up things are: photos, videos, the preview, touches and icons. All angles are in
 *  degrees. No Android classes.
 *
 *  sensor:  CameraCharacteristics.SENSOR_ORIENTATION, how far the camera's picture has to be
 *           turned clockwise to be upright with the phone in its natural position.
 *  device:  how far the phone is turned clockwise from its natural position (a tablet's natural
 *           position is often on its side).
 *  display: how far Android has turned the screen's contents clockwise to make up for that.
 */
public final class Turn {
    private Turn() {
    }

    public static int normal(int degrees) {
        return ((degrees % 360) + 360) % 360;
    }

    /** The phone's position to the nearest quarter turn, changing only once it is clearly past
     *  the diagonal, so it doesn't flip back and forth.
     *  @param raw From OrientationEventListener; negative when lying flat: nothing changes. */
    public static int snap(int raw, int before) {
        if( raw < 0 )
            return before;
        int away = Math.abs(normal(raw - before + 180) - 180);
        if( away < 55 )
            return before;
        return normal((raw + 45) / 90 * 90);
    }

    /** The phone's position when only the screen's is known. */
    public static int deviceFromDisplay(int display) {
        return normal(-display);
    }

    /** How far a photo or video has to be turned clockwise to be upright. */
    public static int picture(int sensor, int device, boolean front) {
        return normal(front ? sensor - device : sensor + device);
    }

    /** The same for the preview, on a screen turned by display. */
    public static int preview(int sensor, int display, boolean front) {
        return picture(sensor, deviceFromDisplay(display), front);
    }

    /** Whether the camera's picture lies on its side compared to the screen. */
    public static boolean sideways(int turn) {
        return normal(turn) % 180 != 0;
    }

    /** How far icons have to be turned to be upright for the user, between -180 and 180. */
    public static int icons(int device, int display) {
        int a = normal(-(device + display));
        return a > 180 ? a - 360 : a;
    }

    /** From a place on the preview to the same place in the camera's own picture; both 0 to 1
     *  from the top left. The front camera's preview is a mirror. */
    public static float[] toSensor(float x, float y, int turn, boolean front) {
        if( front )
            x = 1.0f - x;
        switch( normal(turn) ) {
            case 90: return new float[]{y, 1.0f - x};
            case 180: return new float[]{1.0f - x, 1.0f - y};
            case 270: return new float[]{1.0f - y, x};
            default: return new float[]{x, y};
        }
    }

    /** ExifInterface's value for a turn (used for RAW photos, which are never mirrored). */
    public static int exif(int turn) {
        switch( normal(turn) ) {
            case 90: return 6;
            case 180: return 3;
            case 270: return 8;
            default: return 1;
        }
    }
}
