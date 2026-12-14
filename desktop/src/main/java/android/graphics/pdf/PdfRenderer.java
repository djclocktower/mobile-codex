package android.graphics.pdf;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.ParcelFileDescriptor;
import java.io.IOException;

/** The JDK has no PDF rasterizer, so page previews are an Android-only feature. */
public final class PdfRenderer implements AutoCloseable {
    public PdfRenderer(ParcelFileDescriptor input) throws IOException { throw new IOException("PDF preview is not available in the PC version. Open the file instead."); }
    public int getPageCount() { return 0; }
    public Page openPage(int index) { throw new IllegalStateException(); }
    @Override public void close() { }
    public static final class Page implements AutoCloseable {
        public static final int RENDER_MODE_FOR_DISPLAY = 1;
        private Page() { }
        public int getWidth() { return 0; }
        public int getHeight() { return 0; }
        public void render(Bitmap destination, Rect clip, android.graphics.Matrix transform, int mode) { }
        @Override public void close() { }
    }
}
