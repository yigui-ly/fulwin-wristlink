package com.snowballtech.digital;

/**
 * JNI surface of the official Snowball (雪球) digital-key native core.
 * Bindings are declared locally so the vendor library can be driven from this app.
 */
public final class NativeLib {
    private NativeLib() {}

    public static native String stringFromJNI();

    public static native void initParams(String params);

    public static native String getCardId(String cardJson);

    public static native String getVSeId(String cardJson);

    public static native String process(String cardJson, String apdu, String param);
}
