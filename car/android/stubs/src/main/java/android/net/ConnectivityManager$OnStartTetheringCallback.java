package android.net;

/**
 * Stand-in, at compile time only, for Android's hidden android.net.ConnectivityManager.OnStartTetheringCallback
 * (Android 7 to 11; binary name "ConnectivityManager$OnStartTetheringCallback"). The car app subclasses it to turn the
 * head unit's Wi-Fi hotspot on (Tether.java); at run time the class of the head unit itself is the superclass.
 */
public abstract class ConnectivityManager$OnStartTetheringCallback {
    public ConnectivityManager$OnStartTetheringCallback() { }
    public void onTetheringStarted() { }
    public void onTetheringFailed() { }
}
