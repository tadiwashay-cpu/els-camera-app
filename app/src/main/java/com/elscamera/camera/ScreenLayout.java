package com.elscamera.camera;

/** Where everything goes on the screen, after design/mockups (Main, Short and Tablet). All
 *  values are pixels; rectangles are {left, top, right, bottom}. No Android classes. */
public class ScreenLayout {
    public int[] top, preview, modes, gallery, shutter, flip;
    /** The lower edge for the zoom buttons, and the upper edge for the label over the preview. */
    public int zoomBottom, labelTop;
    /** The middle of the part of the preview that isn't under controls. */
    public int previewMiddle;
    public boolean wide;

    /**
     * @param width,height The screen without status bar, camera hole and navigation bar.
     * @param dp           Pixels in a dp.
     * @param aspect       The preview's width divided by its height as seen on the screen.
     */
    public static ScreenLayout of(int width, int height, float dp, double aspect) {
        ScreenLayout l = new ScreenLayout();
        if( width > height )
            l.onItsSide(width, height, dp, aspect);
        else
            l.upright(width, height, dp, aspect);
        return l;
    }

    private void upright(int width, int height, float dp, double aspect) {
        boolean small = height < 700 * dp, tablet = width >= 560 * dp;
        int bar = px(small ? 56 : 64, dp), names = px(small ? 40 : tablet ? 48 : 52, dp), least = px(104, dp);
        int room = Math.max(0, height - bar - names - least);
        top = new int[]{0, 0, width, bar};
        // the controls stay where they are for 4:3, so nothing jumps between photo and video
        int below = bar + (int)Math.min(room, Math.round(width * 4.0 / 3.0));
        modes = new int[]{0, below, width, below + names};

        double h = width / aspect;
        if( h <= below - bar + 1 ) {
            // fits above the controls; wider pictures go in the middle
            int t = bar + (int)Math.round((below - bar - h) / 2);
            preview = new int[]{0, t, width, t + (int)Math.round(h)};
        }
        else if( aspect < 0.7 ) {
            // tall video runs on under the controls
            h = Math.min(h, height);
            int w = (int)Math.round(h * aspect), t = h <= height - bar ? bar : (int)Math.round(height - h);
            preview = new int[]{(width - w) / 2, t, (width - w) / 2 + w, t + (int)Math.round(h)};
        }
        else {
            h = below - bar;
            int w = (int)Math.round(h * aspect);
            preview = new int[]{(width - w) / 2, bar, (width - w) / 2 + w, below};
        }

        int middle = (below + names + height - px(small ? 8 : 24, dp)) / 2;
        int big = px(small ? 72 : 78, dp), little = px(small ? 48 : 52, dp);
        shutter = centred(width / 2, middle, big);
        int away = tablet ? big / 2 + px(120, dp) + little / 2 : width / 2 - px(small ? 32 : 36, dp) - little / 2;
        gallery = centred(width / 2 - away, middle, little);
        flip = centred(width / 2 + away, middle, little);
        zoomBottom = Math.min(preview[3], below) - px(small ? 12 : 16, dp);
        labelTop = Math.max(preview[1], bar) + px(small ? 10 : 14, dp);
        previewMiddle = (Math.max(preview[1], bar) + Math.min(preview[3], below)) / 2;
    }

    /** Tablets and folding phones may show the app on its side: the controls go to the right. */
    private void onItsSide(int width, int height, float dp, double aspect) {
        wide = true;
        int bar = px(56, dp), side = Math.min(px(160, dp), width / 3);
        int left = width - side;
        top = new int[]{0, 0, left, bar};
        double w = left, h = left / aspect;
        if( h > height - bar ) {
            h = Math.max(1, height - bar);
            w = h * aspect;
        }
        int l = (int)Math.round((left - w) / 2), t = bar + (int)Math.round((height - bar - h) / 2);
        preview = new int[]{l, t, l + (int)Math.round(w), t + (int)Math.round(h)};
        modes = new int[]{left, 0, width, px(80, dp)}; // two rows of names
        int from = modes[3], middle = (from + height) / 2, x = left + side / 2;
        int big = Math.min(px(78, dp), (height - from) / 3), little = Math.min(px(52, dp), (height - from) / 4);
        int away = Math.min(big / 2 + little / 2 + px(36, dp), (height - from) / 2 - little / 2);
        shutter = centred(x, middle, big);
        flip = centred(x, middle - away, little);
        gallery = centred(x, middle + away, little);
        zoomBottom = preview[3] - px(12, dp);
        labelTop = preview[1] + px(10, dp);
        previewMiddle = (preview[1] + preview[3]) / 2;
    }

    private static int px(float v, float dp) {
        return Math.round(v * dp);
    }

    private static int[] centred(int x, int y, int size) {
        return new int[]{x - size / 2, y - size / 2, x - size / 2 + size, y - size / 2 + size};
    }
}
