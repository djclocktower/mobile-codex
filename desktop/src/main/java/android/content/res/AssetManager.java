package android.content.res;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;

/** Packaged assets live on the classpath under {@code assets/}. */
public class AssetManager {
    public InputStream open(String name) throws IOException {
        if (name == null || name.startsWith("/") || name.contains("..") || name.indexOf('\\') >= 0) throw new FileNotFoundException(name);
        InputStream stream = AssetManager.class.getResourceAsStream("/assets/" + name);
        if (stream == null) throw new FileNotFoundException(name);
        return stream;
    }
}
