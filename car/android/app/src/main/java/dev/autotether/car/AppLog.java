package dev.autotether.car;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The app's log: events only, never destinations or the pairing key. In the app's own folder (log.txt, at most
 * 256 KB, then log.1.txt), and the last lines in memory for the screen.
 */
public final class AppLog {
    private AppLog() { }

    private static final long MAX = 256 * 1024;
    private static final int KEEP = 60;
    private static File file;
    private static final ArrayDeque<String> recent = new ArrayDeque<>();

    public static synchronized void init(Context context) {
        if (file == null) file = new File(context.getApplicationContext().getFilesDir(), "log.txt");
    }

    public static synchronized void write(String line) {
        String l = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()) + "  " + line;
        android.util.Log.i("AutoTether", line);
        recent.addLast(l);
        while (recent.size() > KEEP) recent.removeFirst();
        if (file == null) return;
        try {
            if (file.length() > MAX) {
                File old = new File(file.getParentFile(), "log.1.txt");
                if (old.exists()) old.delete();
                file.renameTo(old);
            }
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write((l + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) { }
    }

    public static synchronized List<String> recent() { return new ArrayList<>(recent); }
}
