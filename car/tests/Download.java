import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * The download of tests\emulator.ps1, run on the emulator as one of the head unit's apps (app_process, shell uid,
 * so inside the VPN): connects, ends its own side at once (as a client with nothing to send does; toybox nc with
 * its input at its end did the same), reads to the end, and prints what it got:
 *
 *   read <bytes> first-difference <offset or -1> end <eof or the exception>
 *
 * The bytes are checked against PhoneSim's "big" pattern (64 KB blocks of a..z repeated). Not toybox nc (Android
 * 11's, 0.8.3): with its own side ended ("< /dev/null") it now and then printed fewer bytes than its socket had
 * taken (in one run 5,237,069 where the car app's count and a capture of the tun device showed 5,242,872 taken
 * and acknowledged, and the FIN), never with its input left open. Most likely it stops reading once poll() reports
 * POLLHUP, which a socket ended both ways does as soon as the FIN is in, with data still unread.
 *
 *   CLASSPATH=/data/local/tmp/download.dex app_process / Download <host> <port>
 */
public class Download {
    public static void main(String[] a) throws Exception {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(a[0], Integer.parseInt(a[1])), 15000);
        s.setSoTimeout(30000);
        s.shutdownOutput();
        InputStream in = s.getInputStream();
        byte[] b = new byte[65536];
        long total = 0, firstBad = -1;
        String end = "eof";
        try {
            int n;
            while ((n = in.read(b)) > 0) {
                for (int i = 0; i < n && firstBad < 0; i++) {
                    long o = total + i;
                    if (b[i] != (byte) ('a' + (o % 65536) % 26)) firstBad = o;
                }
                total += n;
            }
        } catch (Exception e) {
            end = e.getClass().getSimpleName();
        }
        s.close();
        System.out.println("read " + total + " first-difference " + firstBad + " end " + end);
    }
}
