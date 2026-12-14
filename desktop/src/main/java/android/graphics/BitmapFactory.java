package android.graphics;

import java.awt.image.BufferedImage;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import javax.imageio.ImageIO;

public final class BitmapFactory {
    private BitmapFactory() {}
    public static final class Options {
        public boolean inJustDecodeBounds;
        public int inSampleSize = 1;
        public int outWidth = -1, outHeight = -1;
        public String outMimeType;
    }

    /** Bounds come from the container header, so WebP works without a decoder. */
    public static Bitmap decodeStream(InputStream in, Rect padding, Options options) {
        if (options == null || !options.inJustDecodeBounds) {
            try { return scaled(ImageIO.read(in), options); } catch (Exception failure) { return null; }
        }
        try { probe(new DataInputStream(in), options); } catch (IOException | RuntimeException unreadable) { options.outWidth = options.outHeight = -1; options.outMimeType = null; }
        return null;
    }
    public static Bitmap decodeFile(String path, Options options) {
        try { return scaled(ImageIO.read(new File(path)), options); } catch (Exception failure) { return null; }
    }
    private static Bitmap scaled(BufferedImage image, Options options) {
        if (image == null) return null;
        int sample = options == null ? 1 : Math.max(1, options.inSampleSize);
        if (sample == 1) return new Bitmap(image);
        int width = Math.max(1, image.getWidth() / sample), height = Math.max(1, image.getHeight() / sample);
        BufferedImage small = new BufferedImage(width, height, image.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D graphics = small.createGraphics();
        graphics.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        graphics.drawImage(image, 0, 0, width, height, null); graphics.dispose();
        return new Bitmap(small);
    }
    private static void probe(DataInputStream in, Options out) throws IOException {
        byte[] head = new byte[12];
        in.readFully(head);
        if ((head[0] & 255) == 0x89 && head[1] == 'P' && head[2] == 'N' && head[3] == 'G') {
            byte[] rest = new byte[12]; in.readFully(rest);
            set(out, "image/png", int32(rest, 4), int32(rest, 8));
        } else if (head[0] == 'G' && head[1] == 'I' && head[2] == 'F' && head[3] == '8') {
            set(out, "image/gif", (head[6] & 255) | (head[7] & 255) << 8, (head[8] & 255) | (head[9] & 255) << 8);
        } else if (head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F' && head[8] == 'W' && head[9] == 'E' && head[10] == 'B' && head[11] == 'P') {
            byte[] chunk = new byte[18]; in.readFully(chunk);
            String kind = new String(chunk, 0, 4, java.nio.charset.StandardCharsets.US_ASCII);
            if (kind.equals("VP8 ")) set(out, "image/webp", ((chunk[14] & 255) | (chunk[15] & 255) << 8) & 0x3fff, ((chunk[16] & 255) | (chunk[17] & 255) << 8) & 0x3fff);
            else if (kind.equals("VP8L")) {
                if ((chunk[8] & 255) != 0x2f) return;
                long bits = (chunk[9] & 255L) | (chunk[10] & 255L) << 8 | (chunk[11] & 255L) << 16 | (chunk[12] & 255L) << 24;
                set(out, "image/webp", (int) (bits & 0x3fff) + 1, (int) ((bits >> 14) & 0x3fff) + 1);
            } else if (kind.equals("VP8X"))
                set(out, "image/webp", ((chunk[12] & 255) | (chunk[13] & 255) << 8 | (chunk[14] & 255) << 16) + 1, ((chunk[15] & 255) | (chunk[16] & 255) << 8 | (chunk[17] & 255) << 16) + 1);
        } else if ((head[0] & 255) == 0xff && (head[1] & 255) == 0xd8) {
            // Walk JPEG segments to the first start-of-frame marker.
            java.io.SequenceInputStream all = new java.io.SequenceInputStream(new java.io.ByteArrayInputStream(head, 2, 10), in);
            DataInputStream data = new DataInputStream(all);
            while (true) {
                int marker = data.readUnsignedByte();
                if (marker != 0xff) continue;
                int type = data.readUnsignedByte();
                while (type == 0xff) type = data.readUnsignedByte();
                if (type == 0x00 || type == 0x01 || (type >= 0xd0 && type <= 0xd8)) continue;
                if (type == 0xd9 || type == 0xda) return;
                int length = data.readUnsignedShort();
                if (length < 2) return;
                if (type >= 0xc0 && type <= 0xcf && type != 0xc4 && type != 0xc8 && type != 0xcc) {
                    data.readUnsignedByte(); int height = data.readUnsignedShort(), width = data.readUnsignedShort();
                    set(out, "image/jpeg", width, height); return;
                }
                data.skipBytes(length - 2);
            }
        }
    }
    private static int int32(byte[] bytes, int at) { return (bytes[at] & 255) << 24 | (bytes[at + 1] & 255) << 16 | (bytes[at + 2] & 255) << 8 | (bytes[at + 3] & 255); }
    private static void set(Options out, String mime, int width, int height) {
        if (width <= 0 || height <= 0) return;
        out.outMimeType = mime; out.outWidth = width; out.outHeight = height;
    }
}
