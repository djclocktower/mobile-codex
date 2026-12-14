package android.graphics;

import java.awt.image.BufferedImage;
import java.io.OutputStream;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

public final class Bitmap {
    public enum CompressFormat { JPEG, PNG }
    public enum Config { ARGB_8888 }
    public static Bitmap createBitmap(int width, int height, Config config) { return new Bitmap(new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)); }
    public void eraseColor(int color) {
        java.awt.Graphics2D graphics = image.createGraphics();
        graphics.setComposite(java.awt.AlphaComposite.Src); graphics.setColor(new java.awt.Color(color, true));
        graphics.fillRect(0, 0, image.getWidth(), image.getHeight()); graphics.dispose();
    }
    private final BufferedImage image;
    Bitmap(BufferedImage image) { this.image = image; }
    public int getWidth() { return image.getWidth(); }
    public int getHeight() { return image.getHeight(); }
    public void recycle() { }
    public boolean compress(CompressFormat format, int quality, OutputStream output) {
        try {
            if (format == CompressFormat.PNG) return ImageIO.write(image, "png", output);
            // JPEG has no alpha channel; flatten onto white as Android does onto black-free output.
            BufferedImage opaque = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D graphics = opaque.createGraphics();
            graphics.setColor(java.awt.Color.WHITE); graphics.fillRect(0, 0, opaque.getWidth(), opaque.getHeight());
            graphics.drawImage(image, 0, 0, null); graphics.dispose();
            ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
            try (ImageOutputStream stream = ImageIO.createImageOutputStream(output)) {
                ImageWriteParam parameters = writer.getDefaultWriteParam();
                parameters.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                parameters.setCompressionQuality(Math.max(0, Math.min(100, quality)) / 100f);
                writer.setOutput(stream);
                writer.write(null, new IIOImage(opaque, null, null), parameters);
            } finally { writer.dispose(); }
            return true;
        } catch (Exception failure) { return false; }
    }
}
