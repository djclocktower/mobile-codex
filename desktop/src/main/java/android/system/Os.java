package android.system;

import java.nio.file.Files;
import java.nio.file.Path;

public final class Os {
    private Os() {}
    public static String readlink(String path) throws ErrnoException {
        try { return Files.readSymbolicLink(Path.of(path)).toString(); }
        catch (Exception error) { throw new ErrnoException("readlink", error); }
    }
    public static void symlink(String target, String path) throws ErrnoException {
        try { Files.createSymbolicLink(Path.of(path), Path.of(target)); }
        catch (Exception error) { throw new ErrnoException("symlink", error); }
    }
}
