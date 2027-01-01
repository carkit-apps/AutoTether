import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * What Phonestick's LanPath does, for tests\phone.ps1: a relay on 127.0.0.1 whose connections to the phone start
 * from the Wi-Fi adapter's address, so a VPN that routes the home network (Tailscale) does not take them.
 *
 *   java Relay.java <local-address> <phone-ip> <phone-port>      prints "port N", then relays until killed
 */
public class Relay {
    public static void main(String[] a) throws Exception {
        InetAddress from = InetAddress.getByName(a[0]);
        InetSocketAddress to = new InetSocketAddress(a[1], Integer.parseInt(a[2]));
        ServerSocket ss = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
        System.out.println("port " + ss.getLocalPort());
        System.out.flush();
        while (true) {
            Socket in = ss.accept();
            Socket out = new Socket();
            out.bind(new InetSocketAddress(from, 0));
            try { out.connect(to, 10000); } catch (Exception e) { in.close(); out.close(); continue; }
            pipe(in, out);
            pipe(out, in);
        }
    }

    static void pipe(Socket x, Socket y) {
        Thread t = new Thread(() -> {
            try (InputStream i = x.getInputStream(); OutputStream o = y.getOutputStream()) {
                byte[] b = new byte[65536];
                int n;
                while ((n = i.read(b)) > 0) { o.write(b, 0, n); o.flush(); }
            } catch (Exception ignored) {
            } finally {
                try { x.close(); y.close(); } catch (Exception ignored) {}
            }
        });
        t.setDaemon(true);
        t.start();
    }
}
