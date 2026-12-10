package android.util;

/** JVM unit tests only: android.jar's stub throws; the RAW develop's half-float output needs the real conversion. */
public final class Half {
    private Half() {}
    public static short toHalf(float f) { return Float.floatToFloat16(f); }
}
