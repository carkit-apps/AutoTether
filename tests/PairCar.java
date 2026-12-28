package dev.autotether.phone;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Plays AutoTether on the car for one pairing run, for tests/emulator.ps1: the six digits shown on the phone,
 * the SPAKE2 exchange over GET /autotether/pair (README, "Pairing"), the phone's confirmation checked before
 * the car's is sent. Prints "key <64 hex>" on success, "wrong <reason>" otherwise (exit 1).
 *
 *     java -cp classes dev.autotether.phone.PairCar <host:port> <digits>
 */
public final class PairCar {
    public static void main(String[] a) throws Exception {
        String base = "http://" + a[0] + "/autotether/pair";
        Pake pake = new Pake(true, a[1], new SecureRandom());
        String r = get(base + "?share=" + pake.share());
        if (r == null) { System.out.println("wrong refused at the share"); System.exit(1); }
        Pake.Result res = pake.finish(field(r, "share"));
        if (res == null) { System.out.println("wrong the phone's share is not in the group"); System.exit(1); }
        if (!res.confirms(field(r, "confirm"))) { System.out.println("wrong the phone's confirmation does not match (other digits)"); System.exit(1); }
        String f = get(base + "?id=" + field(r, "id") + "&confirm=" + res.mine);
        if (f == null || !f.contains("\"ok\":true")) { System.out.println("wrong refused at the confirmation"); System.exit(1); }
        System.out.println("key " + res.key);
    }

    private static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setConnectTimeout(10000); c.setReadTimeout(20000);
        if (c.getResponseCode() != 200) return null;
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            return b.toString(StandardCharsets.UTF_8.name());
        }
    }
}
