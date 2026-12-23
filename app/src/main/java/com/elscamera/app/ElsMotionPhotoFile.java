package com.elscamera.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** ELS motion photos: joins a JPEG and a short MP4 into one file, in the open Motion Photo
 *  format 1.0 (developer.android.com/media/platform/motion-photo-format): an XMP block in the
 *  JPEG says a video follows and how long it is, and the video sits after the JPEG's end. Any
 *  other app just sees a normal JPEG. The older "MicroVideo" tags are written too, for galleries
 *  from before the format was settled. No Android classes, so it can be tested on a computer.
 */
public class ElsMotionPhotoFile {
    private static final byte[] XMP_ID = "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.US_ASCII);

    static String xmp(long videoLength, long presentationUs) {
        return "<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n" +
                "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n" +
                " <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n" +
                "  <rdf:Description rdf:about=\"\"\n" +
                "    xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"\n" +
                "    xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"\n" +
                "    xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n" +
                "    GCamera:MotionPhoto=\"1\"\n" +
                "    GCamera:MotionPhotoVersion=\"1\"\n" +
                "    GCamera:MotionPhotoPresentationTimestampUs=\"" + presentationUs + "\"\n" +
                "    GCamera:MicroVideo=\"1\"\n" +
                "    GCamera:MicroVideoVersion=\"1\"\n" +
                "    GCamera:MicroVideoOffset=\"" + videoLength + "\"\n" +
                "    GCamera:MicroVideoPresentationTimestampUs=\"" + presentationUs + "\">\n" +
                "   <Container:Directory>\n" +
                "    <rdf:Seq>\n" +
                "     <rdf:li rdf:parseType=\"Resource\">\n" +
                "      <Container:Item Item:Mime=\"image/jpeg\" Item:Semantic=\"Primary\" Item:Length=\"0\" Item:Padding=\"0\"/>\n" +
                "     </rdf:li>\n" +
                "     <rdf:li rdf:parseType=\"Resource\">\n" +
                "      <Container:Item Item:Mime=\"video/mp4\" Item:Semantic=\"MotionPhoto\" Item:Length=\"" + videoLength + "\" Item:Padding=\"0\"/>\n" +
                "     </rdf:li>\n" +
                "    </rdf:Seq>\n" +
                "   </Container:Directory>\n" +
                "  </rdf:Description>\n" +
                " </rdf:RDF>\n" +
                "</x:xmpmeta>\n" +
                "<?xpacket end=\"w\"?>";
    }

    /** The start of the finished file: the JPEG with the XMP block in it. The video goes
     *  straight after it.
     * @param presentationUs When in the video the photo was taken.
     * @throws IOException if it isn't a JPEG this can safely add to.
     */
    public static byte[] jpegPart(byte[] jpeg, long videoLength, long presentationUs) throws IOException {
        if( jpeg == null || jpeg.length < 4 || (jpeg[0] & 0xFF) != 0xFF || (jpeg[1] & 0xFF) != 0xD8 )
            throw new IOException("not a JPEG");
        // after the JFIF and Exif blocks at the start; an XMP block already there is replaced
        int at = 2;
        int oldStart = -1, oldEnd = -1;
        int insert = 2;
        while( at + 4 <= jpeg.length && (jpeg[at] & 0xFF) == 0xFF ) {
            int marker = jpeg[at + 1] & 0xFF;
            if( marker < 0xE0 || marker > 0xEF )
                break;
            int end = at + 2 + (((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF));
            if( end > jpeg.length )
                throw new IOException("damaged JPEG");
            if( marker == 0xE1 && startsWith(jpeg, at + 4, XMP_ID) ) {
                String old = new String(jpeg, at + 4, end - at - 4, StandardCharsets.ISO_8859_1);
                if( old.contains("Container:Directory") || old.contains("hdrgm") )
                    throw new IOException("the JPEG already has other parts (such as Ultra HDR)");
                oldStart = at;
                oldEnd = end;
            }
            else if( oldStart < 0 && (marker == 0xE0 || marker == 0xE1) ) {
                insert = end;
            }
            at = end;
        }
        byte[] text = xmp(videoLength, presentationUs).getBytes(StandardCharsets.UTF_8);
        int size = 2 + XMP_ID.length + text.length;
        if( size > 0xFFFF )
            throw new IOException("XMP too long");
        byte[] block = new byte[2 + size];
        block[0] = (byte)0xFF;
        block[1] = (byte)0xE1;
        block[2] = (byte)(size >> 8);
        block[3] = (byte)size;
        System.arraycopy(XMP_ID, 0, block, 4, XMP_ID.length);
        System.arraycopy(text, 0, block, 4 + XMP_ID.length, text.length);

        int skip = oldStart >= 0 ? oldEnd - oldStart : 0;
        int first = oldStart >= 0 ? oldStart : insert;
        int rest = first + skip;
        byte[] out = new byte[jpeg.length - skip + block.length];
        System.arraycopy(jpeg, 0, out, 0, first);
        System.arraycopy(block, 0, out, first, block.length);
        System.arraycopy(jpeg, rest, out, first + block.length, jpeg.length - rest);
        return out;
    }

    private static boolean startsWith(byte[] data, int at, byte[] what) {
        return at + what.length <= data.length && Arrays.equals(Arrays.copyOfRange(data, at, at + what.length), what);
    }
}
