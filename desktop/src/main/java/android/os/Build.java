package android.os;

public final class Build {
    private Build() {}
    public static final String[] SUPPORTED_ABIS = {System.getProperty("os.arch", "unknown")};
    public static final String MANUFACTURER = "pc";
    public static final class VERSION {
        private VERSION() {}
        /** The shared code only branches on "modern Android"; a PC takes the modern path. */
        public static final int SDK_INT = 35;
    }
}
