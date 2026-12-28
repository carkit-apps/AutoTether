package dev.autotether.car;

/**
 * The "System proxy" mode's one rule about Android's global proxy setting (Settings.Global http_proxy), with no
 * Android in it: which values this app may clear. It clears only a value it set itself (the one it wrote last), or
 * one that points at the phone app's port (left by a crash of an earlier run); never someone else's proxy.
 * ":0" is Android's own "no proxy" value: an empty or deleted setting can leave some Android versions' apps with
 * no network at all, so clearing writes ":0".
 */
public final class SystemProxy {
    private SystemProxy() { }

    public static final String SETTING = "http_proxy";
    public static final String NONE = ":0";

    /** Is this value one this app may have set (and so may clear)? */
    public static boolean ours(String value, String lastSet) {
        if (value == null || value.isEmpty() || NONE.equals(value)) return false;
        return value.equals(lastSet) || value.endsWith(":" + Contract.PROXY_PORT);
    }

    /** No proxy set at all (as Android reads it). */
    public static boolean empty(String value) {
        return value == null || value.isEmpty() || NONE.equals(value) || "null".equals(value);
    }
}
