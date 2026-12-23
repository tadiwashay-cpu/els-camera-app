package com.elscamera.camera;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Zoom, and where on the sensor to focus and measure light. Rectangles are {left, top, right,
 *  bottom} in the sensor's active area, which starts at 0, 0. No Android classes. */
public final class Zoom {
    /** Beyond this the picture is only blown up. */
    private static final float MOST = 10.0f;

    private Zoom() {
    }

    public static float limit(float zoom, float min, float max) {
        return Math.max(min, Math.min(zoom, Math.min(max, Math.max(MOST, min))));
    }

    /** The part of the sensor used at this zoom. */
    public static int[] crop(int sensorWidth, int sensorHeight, float zoom) {
        int w = Math.max(2, Math.round(sensorWidth / Math.max(1.0f, zoom)));
        int h = Math.max(2, Math.round(sensorHeight / Math.max(1.0f, zoom)));
        w = Math.min(w, sensorWidth);
        h = Math.min(h, sensorHeight);
        int left = (sensorWidth - w) / 2, top = (sensorHeight - h) / 2;
        return new int[]{left, top, left + w, top + h};
    }

    /** What pictures of another shape show of a crop: Android cuts them from its middle. */
    public static int[] shown(int[] crop, double pictureRatio) {
        double w = crop[2] - crop[0], h = crop[3] - crop[1];
        if( w <= 0 || h <= 0 || pictureRatio <= 0.0 )
            return crop.clone();
        double sw = w, sh = h;
        if( w / h > pictureRatio )
            sw = h * pictureRatio;
        else
            sh = w / pictureRatio;
        int left = (int)Math.round(crop[0] + (w - sw) / 2), top = (int)Math.round(crop[1] + (h - sh) / 2);
        return new int[]{left, top, left + (int)Math.round(sw), top + (int)Math.round(sh)};
    }

    /** The square around a touched point, kept inside the picture.
     *  @param u,v  The point in the camera's picture, 0 to 1 (Turn.toSensor()).
     *  @param size The square's side as a part of the picture's shorter side. */
    public static int[] area(int[] shown, float u, float v, float size) {
        int w = shown[2] - shown[0], h = shown[3] - shown[1];
        int side = Math.max(1, Math.round(Math.min(w, h) * size));
        int left = shown[0] + Math.round(Math.max(0f, Math.min(1f, u)) * w) - side / 2;
        int top = shown[1] + Math.round(Math.max(0f, Math.min(1f, v)) * h) - side / 2;
        left = Math.max(shown[0], Math.min(left, shown[2] - side));
        top = Math.max(shown[1], Math.min(top, shown[3] - side));
        return new int[]{left, top, left + side, top + side};
    }

    /** The zoom buttons: the widest (if wider than 1x), 1x and 2x. */
    public static List<Float> buttons(float min, float max) {
        ArrayList<Float> list = new ArrayList<>();
        if( min < 0.95f )
            list.add(min);
        list.add(1.0f);
        if( max >= 2.0f )
            list.add(2.0f);
        return list;
    }

    /** "1×", "1.5×", ".6×" */
    public static String label(float zoom) {
        float r = Math.round(zoom * 10) / 10.0f;
        String s = r == Math.round(r) ? String.valueOf(Math.round(r)) : String.format(Locale.US, "%.1f", r);
        return (s.startsWith("0.") ? s.substring(1) : s) + "\u00d7";
    }

    /** Which button stands for this zoom: the last one it has reached. */
    public static int chosen(List<Float> buttons, float zoom) {
        int c = 0;
        for(int i = 0; i < buttons.size(); i++) {
            if( zoom >= buttons.get(i) - 0.05f )
                c = i;
        }
        return c;
    }

    /** Exposure steps for a drag. @param drag -1 to 1, up is brighter. @param stepEv One step in EV. */
    public static int exposure(float drag, int min, int max, float stepEv) {
        if( min >= max || stepEv <= 0.0f )
            return 0;
        int steps = Math.round(Math.max(-1f, Math.min(1f, drag)) * 2.0f / stepEv); // 2 EV each way
        return Math.max(min, Math.min(max, steps));
    }
}
