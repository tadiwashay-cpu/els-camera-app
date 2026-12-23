package com.elscamera.camera;

/** A width and height in pixels. (Android's own Size doesn't work in tests on a computer.) */
public final class Dim {
    public final int width, height;

    public Dim(int width, int height) {
        this.width = width;
        this.height = height;
    }

    public long pixels() {
        return (long)width * height;
    }

    /** The long side divided by the short one. */
    public double ratio() {
        int s = shortSide();
        return s <= 0 ? 0.0 : longSide() / (double)s;
    }

    public int longSide() {
        return Math.max(width, height);
    }

    public int shortSide() {
        return Math.min(width, height);
    }

    /** From "1920x1080", or null. */
    public static Dim parse(String text) {
        if( text == null )
            return null;
        int x = text.indexOf('x');
        if( x <= 0 )
            return null;
        try {
            Dim d = new Dim(Integer.parseInt(text.substring(0, x)), Integer.parseInt(text.substring(x + 1)));
            return d.width > 0 && d.height > 0 ? d : null;
        }
        catch(NumberFormatException e) {
            return null;
        }
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Dim && ((Dim)o).width == width && ((Dim)o).height == height;
    }

    @Override
    public int hashCode() {
        return width * 31 + height;
    }

    @Override
    public String toString() {
        return width + "x" + height;
    }
}
