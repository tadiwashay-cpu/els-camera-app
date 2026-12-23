package com.elscamera.camera;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Names for photos and videos: IMG_20261224_183005, and _2 for a second one in the same
 *  second. A RAW photo has the name of its JPEG. No Android classes. */
public final class FileNames {
    private String last = "";
    private int count;

    public String photo(Date now) {
        return next("IMG_", now);
    }

    public String video(Date now) {
        return next("VID_", now);
    }

    private synchronized String next(String start, Date now) {
        String name = start + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now);
        if( name.equals(last) )
            return name + "_" + (++count);
        last = name;
        count = 1;
        return name;
    }
}
