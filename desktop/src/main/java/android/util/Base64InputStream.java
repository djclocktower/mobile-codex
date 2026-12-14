package android.util;

import java.io.FilterInputStream;
import java.io.InputStream;

/** Decoding only, which is all the shared code uses. Line breaks are tolerated like Android's DEFAULT. */
public class Base64InputStream extends FilterInputStream {
    public Base64InputStream(InputStream in, int flags) { super(java.util.Base64.getMimeDecoder().wrap(in)); }
}
