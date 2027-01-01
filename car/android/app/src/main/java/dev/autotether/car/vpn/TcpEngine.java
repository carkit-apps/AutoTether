package dev.autotether.car.vpn;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import dev.autotether.car.Discovery;

/**
 * The VPN's packet path, with no Android in it: IPv4 packets from the tun device in, packets to it out.
 *
 *  - UDP to port 53 (any address): answered by FakeDns.
 *  - Other UDP (QUIC and the rest): dropped with an ICMP "port unreachable", so apps fall back to TCP at once.
 *  - TCP: ended here, a small TCP of its own per connection. For each SYN a SOCKS5 CONNECT goes to the phone (with
 *    the name when the address is a fake one, else the address); only when the phone has connected is the SYN
 *    answered, so a refusal reaches the app as a refused connection (RST). Then bytes are copied both ways.
 *
 * The TCP kept as simple as is still correct on a lossless local link: no window scaling, SACK or timestamps
 * (not offered in the SYN-ACK, so the app's side uses none), in-order data only (anything out of order is dropped
 * and the app resends), go-back-N resending on a timeout, a zero-window probe, our receive window = free space in the
 * buffer towards the phone (back-pressure), up to MAX_CONNECTIONS at a time, idle ones closed after IDLE_MS.
 *
 * One thread (run()) does all the work; receive() may be called from any thread (the tun reader).
 */
public final class TcpEngine implements Runnable {

    public interface Tun { void write(byte[] packet) throws IOException; }
    /** Keeps a socket out of the VPN (VpnService.protect); false when that failed. */
    public interface Protector { boolean protect(Socket socket); }
    public interface Events { void log(String line); }

    public static final int MTU = 1500, MSS = MTU - 40, WINDOW = 65535, SEND_BUFFER = 256 * 1024;
    public static final int MAX_CONNECTIONS = 512, MAX_QUEUE = 4096, RECENT = 16;
    public int connectTimeoutMs = 30_000, idleTimeoutMs = 10 * 60_000, rtoMinMs = 400, rtoMaxMs = 8_000, maxRetries = 12;

    // connection states
    static final int CONNECTING = 0, SYN_ACK_SENT = 1, ESTABLISHED = 2;

    private final Tun tun;
    private final FakeDns dns;
    private final Protector protector;
    private final Events events;
    private volatile InetSocketAddress phone;
    private volatile String code;
    private final Selector selector;
    private final ConcurrentLinkedQueue<byte[]> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued = new AtomicInteger();
    private final Map<String, Conn> conns = new HashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final ByteBuffer readBuffer = ByteBuffer.allocate(16 * 1024);
    private volatile boolean running = true;
    private boolean tunErrorLogged;

    public final AtomicLong total = new AtomicLong(), failed = new AtomicLong(), bytesUp = new AtomicLong(), bytesDown = new AtomicLong(),
            udpDropped = new AtomicLong(), packetsDropped = new AtomicLong();
    public final AtomicInteger active = new AtomicInteger();
    public volatile String lastFailure = "";

    public TcpEngine(Tun tun, FakeDns dns, InetSocketAddress phone, String code, Protector protector, Events events) throws IOException {
        this.tun = tun;
        this.dns = dns;
        this.phone = phone;
        this.code = code;
        this.protector = protector;
        this.events = events;
        this.selector = Selector.open();
    }

    /** New connections go to this phone from now on (open ones stay where they are). */
    public void setPhone(InetSocketAddress phone, String code) {
        this.phone = phone;
        this.code = code;
    }

    /** A packet read from the tun device (copied). Any thread. */
    public void receive(byte[] b, int len) {
        if (!running) return;
        if (queued.incrementAndGet() > MAX_QUEUE) { queued.decrementAndGet(); packetsDropped.incrementAndGet(); return; }
        queue.add(java.util.Arrays.copyOf(b, len));
        selector.wakeup();
    }

    public void stop() {
        running = false;
        selector.wakeup();
    }

    public boolean running() { return running; }

    @Override public void run() {
        try {
            while (running) {
                selector.select(nextWait(System.currentTimeMillis()));
                if (!running) break;
                byte[] p;
                while ((p = queue.poll()) != null) {
                    queued.decrementAndGet();
                    try { packet(p); } catch (RuntimeException e) { packetsDropped.incrementAndGet(); }
                }
                Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                while (it.hasNext()) {
                    SelectionKey k = it.next();
                    it.remove();
                    Conn c = (Conn) k.attachment();
                    if (c == null || c.closed) continue;
                    try { ready(c, k); } catch (IOException | RuntimeException e) { abort(c, "the phone's connection broke (" + e.getClass().getSimpleName() + ")"); }
                }
                timers(System.currentTimeMillis());
            }
        } catch (IOException e) {
            events.log("the VPN's network loop failed: " + e);
        } finally {
            for (Conn c : new ArrayList<>(conns.values())) { c.ended = "reset (the VPN stopped)"; rst(c); close(c); }
            try { selector.close(); } catch (IOException ignored) { }
            running = false;
        }
    }

    // ------------------------------------------------------------------ packets from the apps

    private void packet(byte[] b) {
        Packet.Ip p = Packet.parse(b, b.length);
        if (p == null) { packetsDropped.incrementAndGet(); return; }
        if (p.protocol == Packet.UDP) {
            if (p.dstPort == 53) {
                byte[] a = dns.answer(b, p.dataOffset, p.dataLength);
                if (a != null) write(Packet.udp(p.dst, 53, p.src, p.srcPort, a, 0, a.length));
            } else {
                udpDropped.incrementAndGet();
                write(Packet.unreachable(p, 3));
            }
            return;
        }
        String key = key(p.src, p.srcPort, p.dst, p.dstPort);
        Conn c = conns.get(key);
        if (c == null) {
            if (p.has(Packet.RST)) return;
            if (p.has(Packet.SYN) && !p.has(Packet.ACK)) { open(key, p); return; }
            // not ours (any more): tell the app so
            if (p.has(Packet.ACK)) write(Packet.tcp(p.dst, p.dstPort, p.src, p.srcPort, p.ack, 0, Packet.RST, 0, 0, null, 0, 0));
            else write(Packet.tcp(p.dst, p.dstPort, p.src, p.srcPort, 0, p.seq + p.dataLength + (p.has(Packet.SYN) ? 1 : 0) + (p.has(Packet.FIN) ? 1 : 0),
                    Packet.RST | Packet.ACK, 0, 0, null, 0, 0));
            return;
        }
        segment(c, p);
    }

    private void open(String key, Packet.Ip p) {
        String name = null;
        if (dns.inPool(p.dst)) {
            name = dns.nameFor(p.dst);
            if (name == null) { refuse(p); return; }          // the DNS server's own address, the tun's, or a forgotten one
        }
        InetSocketAddress to = phone;
        if (to == null || conns.size() >= MAX_CONNECTIONS) { refuse(p); failed.incrementAndGet(); lastFailure = to == null ? "no phone" : "too many connections"; return; }
        Conn c = new Conn(key, p.src, p.srcPort, p.dst, p.dstPort);
        c.rcvNxt = p.seq + 1;
        c.mss = p.mss > 0 ? Math.min(p.mss, MSS) : 536;
        c.appWnd = p.window;
        c.iss = random.nextInt();
        c.sndUna = c.sndNxt = c.iss;
        c.socks = new Socks5(name, p.dst, p.dstPort, code);
        c.to = (name != null ? name : Discovery.toString(p.dst)) + ":" + p.dstPort;
        c.deadline = System.currentTimeMillis() + connectTimeoutMs;
        c.last = System.currentTimeMillis();
        try {
            SocketChannel ch = SocketChannel.open();
            c.ch = ch;
            if (!protector.protect(ch.socket())) throw new IOException("the socket could not be kept out of the VPN");
            ch.configureBlocking(false);
            ch.socket().setTcpNoDelay(true);
            boolean now = ch.connect(to);
            c.key = ch.register(selector, now ? SelectionKey.OP_READ : SelectionKey.OP_CONNECT, c);
            conns.put(key, c);
            active.incrementAndGet();
            total.incrementAndGet();
            if (now) connected(c);
        } catch (IOException | RuntimeException e) {
            if (c.ch != null) try { c.ch.close(); } catch (IOException ignored) { }
            failed.incrementAndGet();
            lastFailure = "could not reach the phone (" + e.getMessage() + ")";
            refuse(p);
        }
    }

    /** RST for a SYN (connection refused). */
    private void refuse(Packet.Ip p) {
        write(Packet.tcp(p.dst, p.dstPort, p.src, p.srcPort, 0, p.seq + 1, Packet.RST | Packet.ACK, 0, 0, null, 0, 0));
    }

    private void segment(Conn c, Packet.Ip p) {
        c.last = System.currentTimeMillis();
        if (p.has(Packet.RST)) { c.ended = "reset by the app"; close(c); return; }
        if (p.has(Packet.SYN)) {
            if (c.state == SYN_ACK_SENT) synAck(c);            // our SYN-ACK was lost: again
            return;
        }
        if (c.state == CONNECTING) return;
        if (!p.has(Packet.ACK)) return;
        if (c.state == SYN_ACK_SENT) {
            if (p.ack != c.iss + 1) { write(Packet.tcp(c.dstIp, c.dstPort, c.appIp, c.appPort, p.ack, 0, Packet.RST, 0, 0, null, 0, 0)); return; }
            c.state = ESTABLISHED;
            c.sndUna = c.sndNxt = c.iss + 1;
            c.rtoAt = 0;
            c.retries = 0;
            c.rto = rtoMinMs;
            interest(c);
        }
        // the ACK
        int acked = p.ack - c.sndUna, inflight = c.sndNxt - c.sndUna;
        boolean wasShut = c.appWnd == 0;
        if (acked > 0 && acked <= inflight) {
            int data = Math.min(acked, c.sLen);
            if (data > 0) {
                System.arraycopy(c.sbuf, data, c.sbuf, 0, c.sLen - data);
                c.sLen -= data;
                c.toApp += data;
            }
            c.sndUna = p.ack;
            if (c.finSent && p.ack == c.finSeq + 1) c.finAcked = true;
            c.retries = 0;
            c.rto = rtoMinMs;
            c.rtoAt = c.sndNxt != c.sndUna ? System.currentTimeMillis() + c.rto : 0;
            interest(c);
        } else if (acked == 0 && inflight > 0 && wasShut) {
            if (p.window > 0) {
                // the app's window opens again and it did not take what we sent while it was shut (the zero-window
                // probe): it was dropped, so send from where the app is now, at once, instead of after a timeout
                // (which the probing has backed off to seconds) with the bytes after the probe out of order
                c.sndNxt = c.sndUna;
                if (c.finSent && !c.finAcked) c.finSent = false;
                c.retries = 0;
                c.rto = rtoMinMs;
                c.rtoAt = 0;
            } else {
                // the app answers our probe and its window is still shut: it is there, only not reading. That is
                // no reason to give up on it (a paused player may not read for minutes); keep probing, slowly
                c.retries = 0;
            }
        }
        c.appWnd = p.window;
        // data
        if (p.dataLength > 0) {
            int off = c.rcvNxt - p.seq;
            if (c.appFin || off < 0 || off >= p.dataLength) {
                ack(c);                                         // out of order, or old: say where we are
            } else {
                int take = Math.min(p.dataLength - off, c.toUp.remaining());
                c.toUp.put(p.buf, p.dataOffset + off, take);
                c.rcvNxt += take;
                bytesUp.addAndGet(take);
                ack(c);
                flush(c);
                if (c.closed) return;
            }
        }
        // the app's FIN, once everything before it is here
        if (p.has(Packet.FIN)) {
            if (!c.appFin && p.seq + p.dataLength == c.rcvNxt) {
                c.appFin = true;
                c.rcvNxt++;
                ack(c);
                flush(c);
                if (c.closed) return;
            } else if (c.appFin) {
                ack(c);
            }
        }
        pump(c);
        done(c);
    }

    // ------------------------------------------------------------------ the phone's side

    private void ready(Conn c, SelectionKey k) throws IOException {
        if (k.isConnectable()) {
            if (!c.ch.finishConnect()) return;
            connected(c);
            return;
        }
        if (k.isValid() && k.isWritable()) flush(c);
        if (c.closed) return;
        if (k.isValid() && k.isReadable()) read(c);
    }

    private void connected(Conn c) throws IOException {
        byte[] g = c.socks.start();
        c.toUp.put(g);
        flush(c);
    }

    private void read(Conn c) throws IOException {
        if (c.socks != null) {
            readBuffer.clear();
            int n = c.ch.read(readBuffer);
            if (n < 0) { failConnect(c, "the phone closed the connection during SOCKS"); return; }
            byte[] send = c.socks.feed(readBuffer.array(), 0, n);
            if (c.socks.failed()) { failConnect(c, c.socks.why()); return; }
            if (send.length > 0) { c.toUp.put(send); flush(c); }
            if (c.socks.done()) {
                byte[] rest = c.socks.rest();
                c.socks = null;
                if (rest.length > 0) { System.arraycopy(rest, 0, c.sbuf, 0, rest.length); c.sLen = rest.length; bytesDown.addAndGet(rest.length); c.fromPhone += rest.length; }
                c.state = SYN_ACK_SENT;
                c.rto = rtoMinMs;
                synAck(c);
                interest(c);
            }
            return;
        }
        int room = SEND_BUFFER - c.sLen;
        if (room <= 0) { interest(c); return; }
        readBuffer.clear();
        readBuffer.limit(Math.min(room, readBuffer.capacity()));
        int n = c.ch.read(readBuffer);
        if (n < 0) { c.upEof = true; interest(c); pump(c); done(c); return; }
        if (n > 0) {
            ensure(c, c.sLen + n);
            System.arraycopy(readBuffer.array(), 0, c.sbuf, c.sLen, n);
            c.sLen += n;
            bytesDown.addAndGet(n);
            c.fromPhone += n;
            c.last = System.currentTimeMillis();
            pump(c);
        }
        interest(c);
    }

    private static void ensure(Conn c, int size) {
        if (c.sbuf.length >= size) return;
        c.sbuf = java.util.Arrays.copyOf(c.sbuf, Math.min(SEND_BUFFER, Math.max(size, c.sbuf.length * 2)));
    }

    private void failConnect(Conn c, String why) {
        failed.incrementAndGet();
        lastFailure = why;
        if (c.ended.isEmpty()) c.ended = "refused (" + why + ")";
        write(Packet.tcp(c.dstIp, c.dstPort, c.appIp, c.appPort, 0, c.rcvNxt, Packet.RST | Packet.ACK, 0, 0, null, 0, 0));
        close(c);
    }

    /** Writes what is waiting to the phone; shuts the phone's side for writing after the app's FIN. */
    private void flush(Conn c) {
        try {
            int before = c.toUp.remaining();
            c.toUp.flip();
            if (c.toUp.hasRemaining()) c.ch.write(c.toUp);
            c.toUp.compact();
            if (c.appFin && c.toUp.position() == 0 && !c.shutOut && c.socks == null && c.state == ESTABLISHED) {
                c.shutOut = true;
                try { c.ch.shutdownOutput(); } catch (IOException ignored) { }
            }
            // our window had been (nearly) shut, and opened: tell the app
            if (c.state == ESTABLISHED && before < c.mss && c.toUp.remaining() >= c.mss && !c.appFin) ack(c);
            interest(c);
        } catch (IOException e) {
            abort(c, "the phone's connection broke while writing");
        }
    }

    private void interest(Conn c) {
        if (c.closed || c.key == null || !c.key.isValid()) return;
        int ops = 0;
        if (c.state == CONNECTING && !c.ch.isConnected()) ops = SelectionKey.OP_CONNECT;
        else {
            if (c.toUp.position() > 0) ops |= SelectionKey.OP_WRITE;
            if (c.socks != null || (!c.upEof && c.sLen < SEND_BUFFER)) ops |= SelectionKey.OP_READ;
        }
        if (c.key.interestOps() != ops) c.key.interestOps(ops);
    }

    // ------------------------------------------------------------------ to the app

    private void synAck(Conn c) {
        write(Packet.tcp(c.dstIp, c.dstPort, c.appIp, c.appPort, c.iss, c.rcvNxt, Packet.SYN | Packet.ACK, window(c), MSS, null, 0, 0));
        c.sndNxt = c.iss + 1;
        if (c.rtoAt == 0) c.rtoAt = System.currentTimeMillis() + c.rto;
    }

    private void ack(Conn c) {
        write(Packet.tcp(c.dstIp, c.dstPort, c.appIp, c.appPort, c.sndNxt, c.rcvNxt, Packet.ACK, window(c), 0, null, 0, 0));
    }

    private static int window(Conn c) { return Math.min(WINDOW, c.toUp.remaining()); }

    /** Sends what the app's window allows; then the FIN, once the phone's side has ended and all is sent. */
    private void pump(Conn c) {
        if (c.closed || c.state != ESTABLISHED) return;
        int segMax = Math.min(c.mss, MSS);
        while (true) {
            int inflight = c.sndNxt - c.sndUna;
            int sentData = Math.min(inflight, c.sLen);
            int unsent = c.sLen - sentData;
            if (c.finSent) unsent = 0;
            int n = Math.min(segMax, Math.min(unsent, c.appWnd - inflight));
            if (n <= 0) break;
            write(Packet.tcp(c.dstIp, c.dstPort, c.appIp, c.appPort, c.sndNxt, c.rcvNxt, Packet.ACK | Packet.PSH, window(c), 0, c.sbuf, sentData, n));
            c.sndNxt += n;
            if (c.rtoAt == 0) c.rtoAt = System.currentTimeMillis() + c.rto;
        }
        int inflight = c.sndNxt - c.sndUna;
        if (c.upEof && !c.finSent && inflight == c.sLen) {
            c.finSeq = c.sndNxt;
            write(Packet.tcp(c.dstIp, c.dstPort, c.appIp, c.appPort, c.sndNxt, c.rcvNxt, Packet.FIN | Packet.ACK, window(c), 0, null, 0, 0));
            c.sndNxt++;
            c.finSent = true;
            if (c.rtoAt == 0) c.rtoAt = System.currentTimeMillis() + c.rto;
        }
        // the app's window is shut with data waiting: probe it later
        if (c.rtoAt == 0 && c.sLen > inflight && c.appWnd <= inflight) c.rtoAt = System.currentTimeMillis() + c.rto;
    }

    private void done(Conn c) {
        if (!c.closed && c.appFin && c.finAcked) close(c);
    }

    // ------------------------------------------------------------------ time

    private void timers(long now) {
        if (conns.isEmpty()) return;
        for (Conn c : new ArrayList<>(conns.values())) {
            if (c.closed) continue;
            if (c.state == CONNECTING && now > c.deadline) { failConnect(c, "the phone did not connect in time"); continue; }
            if (now - c.last > idleTimeoutMs) { abort(c, "idle"); continue; }
            if (c.rtoAt != 0 && now >= c.rtoAt) {
                if (++c.retries > maxRetries) { abort(c, "the app stopped answering"); continue; }
                c.rto = Math.min(rtoMaxMs, c.rto * 2);
                c.rtoAt = 0;
                if (c.state == SYN_ACK_SENT) { synAck(c); continue; }
                if (c.state != ESTABLISHED) continue;
                int inflight = c.sndNxt - c.sndUna;
                if (inflight > 0) {
                    c.sndNxt = c.sndUna;                         // go back: send it all again
                    if (c.finSent && !c.finAcked) c.finSent = false;
                    pump(c);
                } else if (c.sLen > 0 && c.appWnd == 0) {
                    // zero-window probe: one byte past the window
                    write(Packet.tcp(c.dstIp, c.dstPort, c.appIp, c.appPort, c.sndNxt, c.rcvNxt, Packet.ACK, window(c), 0, c.sbuf, 0, 1));
                    c.sndNxt += 1;
                    c.rtoAt = now + c.rto;
                }
                if (c.rtoAt == 0 && c.sndNxt != c.sndUna) c.rtoAt = now + c.rto;
            }
        }
    }

    /** How long the loop may sleep: until the next timer of any connection (0 = until woken, when there is none). */
    private long nextWait(long now) {
        if (conns.isEmpty()) return 0;
        long next = Long.MAX_VALUE;
        for (Conn c : conns.values()) {
            if (c.state == CONNECTING) next = Math.min(next, c.deadline);
            if (c.rtoAt != 0) next = Math.min(next, c.rtoAt);
            next = Math.min(next, c.last + idleTimeoutMs);
        }
        return Math.max(10, Math.min(60_000, next - now + 1));
    }

    // ------------------------------------------------------------------ inside

    private void rst(Conn c) {
        if (c.state == CONNECTING) return;
        write(Packet.tcp(c.dstIp, c.dstPort, c.appIp, c.appPort, c.sndNxt, c.rcvNxt, Packet.RST | Packet.ACK, 0, 0, null, 0, 0));
    }

    private void abort(Conn c, String why) {
        if (c.closed) return;
        if (c.state == CONNECTING) { failConnect(c, why); return; }
        if (c.ended.isEmpty()) c.ended = "reset (" + why + ")";
        rst(c);
        close(c);
    }

    private void close(Conn c) {
        if (c.closed) return;
        c.closed = true;
        conns.remove(c.key0);
        active.decrementAndGet();
        if (c.key != null) c.key.cancel();
        try { if (c.ch != null) c.ch.close(); } catch (IOException ignored) { }
        remember(c);
    }

    private final java.util.ArrayDeque<String> recent = new java.util.ArrayDeque<>();

    private void remember(Conn c) {
        String line = c.to + ": " + c.fromPhone + " bytes from the phone, " + c.toApp + " taken by the app, "
                + (c.ended.isEmpty() ? (c.appFin && c.finAcked ? "ended" : "closed") : c.ended);
        synchronized (recent) {
            recent.addLast(line);
            while (recent.size() > RECENT) recent.removeFirst();
        }
    }

    /** The last connections that ended (newest last): where to, the data bytes read from the phone and taken by the
     *  app (the same when nothing was lost on the way), and how it ended. For the status and tests. */
    public List<String> recent() {
        synchronized (recent) { return new ArrayList<>(recent); }
    }

    private void write(byte[] packet) {
        try {
            tun.write(packet);
        } catch (IOException e) {
            packetsDropped.incrementAndGet();
            if (!tunErrorLogged) { tunErrorLogged = true; events.log("writing to the tun device failed: " + e.getMessage()); }
        }
    }

    static String key(int src, int sp, int dst, int dp) { return src + ":" + sp + ">" + dst + ":" + dp; }

    /** Open connections (for tests and the status). */
    public int connections() { return active.get(); }

    static final class Conn {
        final String key0;
        final int appIp, appPort, dstIp, dstPort;
        int state = CONNECTING;
        int rcvNxt, iss, sndUna, sndNxt, finSeq, appWnd, mss;
        byte[] sbuf = new byte[16 * 1024];
        int sLen;
        final ByteBuffer toUp = ByteBuffer.allocate(WINDOW);
        boolean appFin, upEof, finSent, finAcked, shutOut, closed;
        String to = "", ended = "";
        long fromPhone, toApp;          // data bytes: read from the phone; taken (acknowledged) by the app
        SocketChannel ch;
        SelectionKey key;
        Socks5 socks;
        long deadline, last, rtoAt;
        int rto = 400, retries;

        Conn(String key, int appIp, int appPort, int dstIp, int dstPort) {
            this.key0 = key;
            this.appIp = appIp;
            this.appPort = appPort;
            this.dstIp = dstIp;
            this.dstPort = dstPort;
        }
    }
}
