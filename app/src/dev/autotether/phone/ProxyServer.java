package dev.autotether.phone;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SOCKS5 (CONNECT) and HTTP proxy (CONNECT and plain http://) on one port, told apart by the
 * first byte (5 = SOCKS). Plain Java, no Android classes, so it is desk-tested on the laptop.
 *
 * One thread does all the I/O (a Selector); host names are resolved on at most
 * {@link Config#resolverThreads} short-lived threads (resolving blocks). With no connection open
 * the I/O thread sleeps in select() with no timeout: it wakes for nothing.
 *
 * Where connections go out, and how names are resolved, is the {@link Upstream}'s business: on the
 * phone that is the default (mobile) network, bound explicitly.
 */
public final class ProxyServer {

    public interface Upstream {
        /** False when there is no internet network to use: requests are refused. */
        boolean available();
        InetAddress[] resolve(String host) throws IOException;
        /** Called on each outgoing channel before it connects (binds it to the upstream network). */
        void prepare(SocketChannel ch) throws IOException;
    }

    public interface ClientFilter { boolean allowed(InetAddress client); }

    /** Extra say on where connections may go (besides the built-in refusals: loopback, link-local, multicast, any). */
    public interface DestinationFilter { boolean allowed(InetAddress destination); }

    public interface Events {
        void info(String message);
        /** Only called when debug logging is on; gets the host name (or address) asked for, nothing else. */
        void host(String host);
    }

    public static final class Config {
        public final List<InetSocketAddress> listen = new ArrayList<>();
        public ClientFilter clients = a -> true;
        public volatile DestinationFilter destinations = a -> true;
        /** Only for the desk tests, whose servers are on 127.0.0.1. */
        public boolean allowLocalDestinations = false;
        public int maxConnections = 128;
        public int handshakeTimeoutMs = 15_000;
        public int connectTimeoutMs = 15_000;
        /** A tunnel with no byte either way for this long is closed. */
        public int idleTimeoutMs = 10 * 60_000;
        public int bufferSize = 16 * 1024;
        public int maxHeader = 16 * 1024;
        public int resolverThreads = 4;
        public volatile boolean debugHosts = false;
        /** Pairing only (PairListener, on any Wi-Fi the phone is on): hello and pair; no login, no proxy, no SOCKS. */
        public boolean pairingOnly = false;
    }

    // ------------------------------------------------------------------ state

    private final Config cfg;
    private final Auth auth;
    private final Upstream upstream;
    private final Events events;
    private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private final Set<Conn> conns = new HashSet<>();
    private final List<ServerSocketChannel> servers = new ArrayList<>();
    private Selector selector;
    private Thread thread;
    private ThreadPoolExecutor resolver;
    private volatile boolean running;
    private final List<InetSocketAddress> bound = new ArrayList<>();

    public final AtomicLong bytesUp = new AtomicLong();     // car -> internet
    public final AtomicLong bytesDown = new AtomicLong();   // internet -> car
    public final AtomicLong connectionsTotal = new AtomicLong();
    public final AtomicLong refused = new AtomicLong();     // wrong or missing credentials, other clients
    public final AtomicInteger active = new AtomicInteger();

    public ProxyServer(Config cfg, Auth auth, Upstream upstream, Events events) {
        this.cfg = cfg;
        this.auth = auth;
        this.upstream = upstream;
        this.events = events;
    }

    /** Binds every listen address (throws if one cannot be bound) and starts the I/O thread. */
    public synchronized void start() throws IOException {
        if (running) return;
        selector = Selector.open();
        try {
            for (InetSocketAddress a : cfg.listen) {
                ServerSocketChannel s = ServerSocketChannel.open();
                servers.add(s);
                s.setOption(StandardSocketOptions.SO_REUSEADDR, true);
                s.bind(a, 32);
                s.configureBlocking(false);
                s.register(selector, SelectionKey.OP_ACCEPT);
                bound.add((InetSocketAddress) s.getLocalAddress());
            }
        } catch (IOException e) {
            closeQuietly();
            throw e;
        }
        resolver = new ThreadPoolExecutor(cfg.resolverThreads, cfg.resolverThreads, 20, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(), r -> {
                    Thread t = new Thread(r, "autotether-dns");
                    t.setDaemon(true);
                    return t;
                });
        resolver.allowCoreThreadTimeOut(true);
        running = true;
        thread = new Thread(this::loop, "autotether-io");
        thread.setDaemon(true);
        thread.start();
    }

    /** The addresses really bound (with the port chosen when 0 was asked). */
    public synchronized List<InetSocketAddress> boundAddresses() { return new ArrayList<>(bound); }

    public void stop() {
        Thread t;
        synchronized (this) {
            if (!running) return;
            running = false;
            t = thread;
        }
        selector.wakeup();
        try { t.join(3000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        resolver.shutdownNow();
    }

    public boolean isRunning() { return running; }

    // ------------------------------------------------------------------ I/O loop

    private void loop() {
        try {
            while (running) {
                long timeout = nextDeadline() - System.currentTimeMillis();
                if (conns.isEmpty()) selector.select();               // nothing open: sleep until something happens
                else selector.select(Math.max(1, Math.min(timeout, 60_000)));
                Runnable r;
                while ((r = tasks.poll()) != null) r.run();
                Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                while (it.hasNext()) {
                    SelectionKey k = it.next();
                    it.remove();
                    if (!k.isValid()) continue;
                    Object a = k.attachment();
                    if (a == null) {
                        if (k.isAcceptable()) {
                            try { accept((ServerSocketChannel) k.channel()); } catch (IOException e) { events.info("accept: " + e.getMessage()); }
                        }
                        continue;
                    }
                    Conn c = (Conn) a;
                    try {
                        if (k.channel() == c.client) onClient(c, k);
                        else onRemote(c, k);
                    } catch (IOException | RuntimeException e) {
                        close(c);
                    }
                }
                expire(System.currentTimeMillis());
            }
        } catch (IOException e) {
            events.info("proxy stopped: " + e.getMessage());
        } finally {
            for (Conn c : new ArrayList<>(conns)) close(c);
            closeQuietly();
            running = false;
        }
    }

    private void closeQuietly() {
        for (ServerSocketChannel s : servers) try { s.close(); } catch (IOException ignored) {}
        servers.clear();
        try { if (selector != null) selector.close(); } catch (IOException ignored) {}
    }

    private long nextDeadline() {
        long d = Long.MAX_VALUE;
        for (Conn c : conns) d = Math.min(d, c.deadline());
        return d;
    }

    private void expire(long now) {
        if (conns.isEmpty()) return;
        for (Conn c : new ArrayList<>(conns)) {
            if (c.deadline() > now) continue;
            if (c.state == Conn.CONNECTING) {        // this address did not answer in time: try the next
                closeRemote(c);
                connectNext(c);
            } else if (c.state == Conn.RESOLVING) {
                fail(c, "timeout");
            } else {
                close(c);
            }
        }
    }

    private void accept(ServerSocketChannel s) throws IOException {
        SocketChannel ch;
        while ((ch = s.accept()) != null) {
            InetAddress from = ((InetSocketAddress) ch.getRemoteAddress()).getAddress();
            if (!cfg.clients.allowed(from) || conns.size() >= cfg.maxConnections) {
                refused.incrementAndGet();
                ch.close();
                continue;
            }
            ch.configureBlocking(false);
            try { ch.setOption(StandardSocketOptions.TCP_NODELAY, true); } catch (IOException ignored) {}
            Conn c = new Conn(ch, from, cfg.bufferSize);
            c.timeout = System.currentTimeMillis() + cfg.handshakeTimeoutMs;
            c.ck = ch.register(selector, SelectionKey.OP_READ, c);
            conns.add(c);
            active.set(conns.size());
            connectionsTotal.incrementAndGet();
        }
    }

    private void onClient(Conn c, SelectionKey k) throws IOException {
        if (k.isReadable()) {
            int n = c.client.read(c.c2r);
            if (n < 0) {
                c.clientEof = true;
                if (c.state != Conn.RELAY) { close(c); return; }
            } else if (n > 0) {
                c.touch(cfg.idleTimeoutMs);
                if (c.state == Conn.RELAY) bytesUp.addAndGet(n);
            }
            if (c.state == Conn.HANDSHAKE) handshake(c);
        }
        if (c.state == Conn.CLOSED) return;
        if (k.isValid() && k.isWritable()) flush(c.r2c, c.client);
        pump(c);
    }

    private void onRemote(Conn c, SelectionKey k) throws IOException {
        if (c.state == Conn.CONNECTING && k.isConnectable()) {
            boolean ok;
            try { ok = c.remote.finishConnect(); } catch (IOException e) { ok = false; closeRemote(c); connectNext(c); return; }
            if (!ok) return;
            connected(c);
            return;
        }
        if (k.isReadable()) {
            int n = c.remote.read(c.r2c);
            if (n < 0) c.remoteEof = true;
            else if (n > 0) { c.touch(cfg.idleTimeoutMs); bytesDown.addAndGet(n); }
        }
        if (k.isValid() && k.isWritable()) flush(c.c2r, c.remote);
        pump(c);
    }

    /** Moves what can be moved, half-closes what is done, and sets what each side waits for. */
    private void pump(Conn c) throws IOException {
        if (c.state == Conn.CLOSED) return;
        if (c.r2c.position() > 0) flush(c.r2c, c.client);
        if (c.state == Conn.RELAY && c.c2r.position() > 0) flush(c.c2r, c.remote);

        if (c.closeAfterReply) {
            if (c.r2c.position() == 0) close(c);
            else interest(c.ck, SelectionKey.OP_WRITE);
            return;
        }
        if (c.state == Conn.RELAY) {
            if (c.clientEof && c.c2r.position() == 0 && !c.upShut) {
                c.upShut = true;
                try { c.remote.shutdownOutput(); } catch (IOException ignored) {}
            }
            if (c.remoteEof && c.r2c.position() == 0 && !c.downShut) {
                c.downShut = true;
                try { c.client.shutdownOutput(); } catch (IOException ignored) {}
            }
            if (c.upShut && c.downShut) { close(c); return; }
            int ci = 0, ri = 0;
            if (!c.clientEof && c.c2r.hasRemaining()) ci |= SelectionKey.OP_READ;
            if (c.r2c.position() > 0) ci |= SelectionKey.OP_WRITE;
            if (!c.remoteEof && c.r2c.hasRemaining()) ri |= SelectionKey.OP_READ;
            if (c.c2r.position() > 0) ri |= SelectionKey.OP_WRITE;
            interest(c.ck, ci);
            interest(c.rk, ri);
        } else if (c.state == Conn.HANDSHAKE) {
            interest(c.ck, SelectionKey.OP_READ | (c.r2c.position() > 0 ? SelectionKey.OP_WRITE : 0));
        } else {
            // resolving or connecting: hold the client's further bytes until the tunnel is up
            interest(c.ck, c.r2c.position() > 0 ? SelectionKey.OP_WRITE : 0);
        }
    }

    private static void interest(SelectionKey k, int ops) {
        if (k != null && k.isValid() && k.interestOps() != ops) k.interestOps(ops);
    }

    /** Writes what the buffer holds (it is kept in fill mode: data is 0..position). */
    private static void flush(ByteBuffer b, SocketChannel to) throws IOException {
        if (b.position() == 0 || to == null) return;
        b.flip();
        try { to.write(b); } finally { b.compact(); }
    }

    // ------------------------------------------------------------------ handshakes

    private void handshake(Conn c) throws IOException {
        if (c.c2r.position() == 0) return;
        if (c.proto == 0) c.proto = (c.c2r.get(0) == 5) ? Conn.SOCKS : Conn.HTTP;
        if (c.proto == Conn.SOCKS && cfg.pairingOnly) { refused.incrementAndGet(); close(c); return; }
        if (c.proto == Conn.SOCKS) socks(c);
        else http(c);
    }

    private static void consume(ByteBuffer b, int n) {
        b.flip();
        b.position(n);
        b.compact();
    }

    private void socks(Conn c) throws IOException {
        ByteBuffer b = c.c2r;
        while (c.state == Conn.HANDSHAKE && !c.closeAfterReply) {
            int have = b.position();
            if (c.socksStep == 0) {                            // greeting: 05 n methods...
                if (have < 2) return;
                int n = b.get(1) & 0xff;
                if (have < 2 + n) return;
                boolean noAuth = false, userPass = false;
                for (int i = 0; i < n; i++) {
                    int m = b.get(2 + i) & 0xff;
                    if (m == 0) noAuth = true;
                    if (m == 2) userPass = true;
                }
                consume(b, 2 + n);
                if (noAuth && auth.loggedIn(c.from)) { reply(c, new byte[] {5, 0}); c.socksStep = 2; }
                else if (userPass) { reply(c, new byte[] {5, 2}); c.socksStep = 1; }
                else { refused.incrementAndGet(); reply(c, new byte[] {5, (byte) 0xff}); c.closeAfterReply = true; }
            } else if (c.socksStep == 1) {                     // RFC 1929: 01 ulen user plen pass
                if (have < 2) return;
                int ulen = b.get(1) & 0xff;
                if (have < 3 + ulen) return;
                int plen = b.get(2 + ulen) & 0xff;
                if (have < 3 + ulen + plen) return;
                byte[] u = new byte[ulen], p = new byte[plen];
                for (int i = 0; i < ulen; i++) u[i] = b.get(2 + i);
                for (int i = 0; i < plen; i++) p[i] = b.get(3 + ulen + i);
                consume(b, 3 + ulen + plen);
                if (auth.checkUserPass(new String(u, StandardCharsets.UTF_8), new String(p, StandardCharsets.UTF_8))) {
                    reply(c, new byte[] {1, 0});
                    c.socksStep = 2;
                } else {
                    refused.incrementAndGet();
                    reply(c, new byte[] {1, 1});
                    c.closeAfterReply = true;
                }
            } else {                                           // request: 05 cmd 00 atyp addr port
                if (have < 5) return;
                int cmd = b.get(1) & 0xff, atyp = b.get(3) & 0xff;
                int len;
                if (atyp == 1) len = 4 + 4 + 2;
                else if (atyp == 4) len = 4 + 16 + 2;
                else if (atyp == 3) len = 5 + (b.get(4) & 0xff) + 2;
                else { socksReply(c, 8, null); c.closeAfterReply = true; return; }
                if (have < len) return;
                String host;
                if (atyp == 3) {
                    byte[] h = new byte[len - 7];
                    for (int i = 0; i < h.length; i++) h[i] = b.get(5 + i);
                    host = new String(h, StandardCharsets.ISO_8859_1);
                } else {
                    byte[] a = new byte[atyp == 1 ? 4 : 16];
                    for (int i = 0; i < a.length; i++) a[i] = b.get(4 + i);
                    host = InetAddress.getByAddress(a).getHostAddress();
                }
                int port = ((b.get(len - 2) & 0xff) << 8) | (b.get(len - 1) & 0xff);
                consume(b, len);
                if (cmd != 1) { socksReply(c, 7, null); c.closeAfterReply = true; return; }   // only CONNECT
                if (host.isEmpty() || port == 0) { socksReply(c, 1, null); c.closeAfterReply = true; return; }
                open(c, host, port);
            }
        }
    }

    private void socksReply(Conn c, int rep, InetSocketAddress bnd) {
        byte[] addr = new byte[4];
        int port = 0;
        if (bnd != null && bnd.getAddress() instanceof Inet4Address) {
            addr = bnd.getAddress().getAddress();
            port = bnd.getPort();
        }
        reply(c, new byte[] {5, (byte) rep, 0, 1, addr[0], addr[1], addr[2], addr[3], (byte) (port >> 8), (byte) port});
    }

    private static void reply(Conn c, byte[] bytes) {
        if (c.r2c.remaining() >= bytes.length) c.r2c.put(bytes);
    }

    private static void reply(Conn c, String text) {
        reply(c, text.getBytes(StandardCharsets.ISO_8859_1));
    }

    private void http(Conn c) throws IOException {
        ByteBuffer b = c.c2r;
        int end = headEnd(b);
        if (end < 0) {
            if (b.position() >= cfg.maxHeader || !b.hasRemaining()) httpError(c, 431, "Request Header Fields Too Large");
            return;
        }
        byte[] headBytes = new byte[end];
        for (int i = 0; i < end; i++) headBytes[i] = b.get(i);
        String head = new String(headBytes, StandardCharsets.ISO_8859_1);
        String[] lines = head.split("\r\n");
        String[] rl = lines[0].split(" ");
        if (rl.length != 3 || !rl[2].startsWith("HTTP/")) { httpError(c, 400, "Bad Request"); return; }
        String method = rl[0], target = rl[1], version = rl[2];
        List<String[]> headers = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) continue;
            headers.add(new String[] {lines[i].substring(0, colon).trim(), lines[i].substring(colon + 1).trim()});
        }

        if (target.startsWith("/")) {                       // not a proxy request: our own small endpoints
            consume(b, end);
            control(c, method, target);
            return;
        }

        if (cfg.pairingOnly) {                              // no proxy here: only pairing
            refused.incrementAndGet();
            consume(b, end);
            httpError(c, 403, "Forbidden");
            return;
        }

        if (!auth.loggedIn(c.from)) {
            String pa = header(headers, "Proxy-Authorization");
            if (pa == null || !auth.checkBasic(pa)) {
                refused.incrementAndGet();
                consume(b, end);
                reply(c, "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"autotether\"\r\n"
                        + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                c.closeAfterReply = true;
                return;
            }
        }

        if (method.equals("CONNECT")) {
            HostPort hp = HostPort.parse(target, -1);
            if (hp == null) { httpError(c, 400, "Bad Request"); return; }
            consume(b, end);
            c.httpConnect = true;
            open(c, hp.host, hp.port);
            return;
        }
        if (!target.regionMatches(true, 0, "http://", 0, 7)) { httpError(c, 400, "Bad Request"); return; }
        int slash = target.indexOf('/', 7);
        String authority = slash < 0 ? target.substring(7) : target.substring(7, slash);
        String path = slash < 0 ? "/" : target.substring(slash);
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        HostPort hp = HostPort.parse(authority, 80);
        if (hp == null) { httpError(c, 400, "Bad Request"); return; }

        StringBuilder out = new StringBuilder();
        out.append(method).append(' ').append(path).append(' ').append(version).append("\r\n");
        boolean hasHost = false;
        for (String[] h : headers) {
            String n = h[0].toLowerCase(Locale.ROOT);
            if (n.startsWith("proxy-") || n.equals("connection") || n.equals("keep-alive")) continue;
            if (n.equals("host")) hasHost = true;
            out.append(h[0]).append(": ").append(h[1]).append("\r\n");
        }
        if (!hasHost) out.append("Host: ").append(authority).append("\r\n");
        out.append("Connection: close\r\n\r\n");
        byte[] newHead = out.toString().getBytes(StandardCharsets.ISO_8859_1);
        // replace the head in the buffer, keep whatever body bytes came after it
        b.flip();
        b.position(end);
        byte[] rest = new byte[b.remaining()];
        b.get(rest);
        b.clear();
        if (newHead.length + rest.length > b.capacity()) { httpError(c, 431, "Request Header Fields Too Large"); return; }
        b.put(newHead).put(rest);
        open(c, hp.host, hp.port);
    }

    /** Index just after the blank line ending the head, or -1. */
    private static int headEnd(ByteBuffer b) {
        int n = b.position();
        for (int i = 3; i < n; i++) {
            if (b.get(i) == '\n' && b.get(i - 1) == '\r' && b.get(i - 2) == '\n' && b.get(i - 3) == '\r') return i + 1;
        }
        return -1;
    }

    private static String header(List<String[]> headers, String name) {
        for (String[] h : headers) if (h[0].equalsIgnoreCase(name)) return h[1];
        return null;
    }

    private void httpError(Conn c, int code, String text) {
        String body = code + " " + text + "\n";
        reply(c, "HTTP/1.1 " + code + " " + text + "\r\nContent-Type: text/plain\r\nContent-Length: " + body.length()
                + "\r\nConnection: close\r\n\r\n" + body);
        c.closeAfterReply = true;
    }

    /** GET /autotether/hello, /autotether/login and /autotether/pair: discovery, login and pairing (README, "Car-side contract"). */
    private void control(Conn c, String method, String target) {
        String path = target, query = "";
        int q = target.indexOf('?');
        if (q >= 0) { path = target.substring(0, q); query = target.substring(q + 1); }
        Map<String, String> p = new HashMap<>();
        for (String kv : query.split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            try { p.put(kv.substring(0, eq), URLDecoder.decode(kv.substring(eq + 1), "UTF-8")); } catch (Exception ignored) {}
        }
        if (!method.equals("GET")) { httpError(c, 405, "Method Not Allowed"); return; }
        if (path.equals("/autotether/hello")) {
            String cn = p.get("cn");
            StringBuilder j = new StringBuilder("{\"app\":\"autotether\",\"proto\":2");
            j.append(",\"port\":").append(c.client.socket().getLocalPort());
            j.append(",\"paired\":").append(auth.paired());
            j.append(",\"pairing\":").append(auth.pairing());
            j.append(",\"internet\":").append(upstream.available());
            j.append(",\"loggedIn\":").append(auth.loggedIn(c.from));
            j.append(",\"you\":\"").append(c.from.getHostAddress()).append('"');
            if (Codes.isHex(cn, 16, 128) && auth.paired() && !cfg.pairingOnly) {
                String sn = auth.newNonce();
                j.append(",\"sn\":\"").append(sn).append("\",\"proof\":\"").append(auth.phoneProof(cn, sn)).append('"');
            }
            j.append("}\n");
            json(c, 200, "OK", j.toString());
        } else if (path.equals("/autotether/login") && !cfg.pairingOnly) {
            boolean ok = auth.login(p.get("cn"), p.get("sn"), p.get("mac"), c.from);
            if (ok) events.info("car logged in from " + c.from.getHostAddress());
            else refused.incrementAndGet();
            json(c, ok ? 200 : 403, ok ? "OK" : "Forbidden", "{\"ok\":" + ok + "}\n");
        } else if (path.equals("/autotether/pair") && p.containsKey("share")) {
            String[] r = auth.pairStart(p.get("share"));
            events.info(r != null ? "pairing: the car sent its share (" + auth.pairTriesLeft() + " tries left)" : "pairing: refused (no pairing open, or not a share)");
            if (r == null) { refused.incrementAndGet(); json(c, 403, "Forbidden", "{\"ok\":false}\n"); return; }
            json(c, 200, "OK", "{\"ok\":true,\"id\":\"" + r[0] + "\",\"share\":\"" + r[1] + "\",\"confirm\":\"" + r[2] + "\"}\n");
        } else if (path.equals("/autotether/pair") && p.containsKey("confirm")) {
            boolean ok = auth.pairFinish(p.get("id"), p.get("confirm"));
            events.info(ok ? "pairing: done, the car confirmed the key" : "pairing: the car's confirmation did not match");
            if (!ok) refused.incrementAndGet();
            json(c, ok ? 200 : 403, ok ? "OK" : "Forbidden", "{\"ok\":" + ok + "}\n");
        } else {
            httpError(c, 404, "Not Found");
        }
    }

    private void json(Conn c, int code, String text, String body) {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        reply(c, "HTTP/1.1 " + code + " " + text + "\r\nContent-Type: application/json\r\nContent-Length: " + b.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n");
        reply(c, b);
        c.closeAfterReply = true;
    }

    // ------------------------------------------------------------------ connecting out

    private void open(Conn c, String host, int port) {
        if (cfg.debugHosts) events.host(host);
        c.host = host;
        c.port = port;
        if (!upstream.available()) { fail(c, "no internet"); return; }
        InetAddress literal = HostPort.literal(host);
        if (literal != null) {
            c.addrs = new InetAddress[] {literal};
            c.next = 0;
            connectNext(c);
            return;
        }
        c.state = Conn.RESOLVING;
        c.timeout = System.currentTimeMillis() + cfg.connectTimeoutMs;
        resolver.execute(() -> {
            InetAddress[] a;
            try { a = upstream.resolve(host); } catch (Exception e) { a = null; }
            final InetAddress[] found = a;
            tasks.add(() -> {
                if (c.state != Conn.RESOLVING) return;
                if (found == null || found.length == 0) { fail(c, "unknown host"); return; }
                c.addrs = found;
                c.next = 0;
                connectNext(c);
            });
            selector.wakeup();
        });
    }

    private void connectNext(Conn c) {
        while (c.addrs != null && c.next < c.addrs.length) {
            InetAddress a = c.addrs[c.next++];
            if (!destinationAllowed(a)) { c.blocked = true; continue; }
            SocketChannel ch = null;
            try {
                ch = SocketChannel.open();
                ch.configureBlocking(false);
                upstream.prepare(ch);
                try { ch.setOption(StandardSocketOptions.TCP_NODELAY, true); } catch (IOException ignored) {}
                c.remote = ch;
                c.state = Conn.CONNECTING;
                c.timeout = System.currentTimeMillis() + cfg.connectTimeoutMs;
                if (ch.connect(new InetSocketAddress(a, c.port))) {
                    c.rk = ch.register(selector, 0, c);
                    connected(c);
                } else {
                    c.rk = ch.register(selector, SelectionKey.OP_CONNECT, c);
                }
                return;
            } catch (IOException e) {
                if (ch != null) try { ch.close(); } catch (IOException ignored) {}
                c.remote = null;
            }
        }
        fail(c, c.blocked ? "not allowed" : "connect failed");
    }

    private boolean destinationAllowed(InetAddress a) {
        if (!cfg.allowLocalDestinations
                && (a.isLoopbackAddress() || a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isMulticastAddress())) return false;
        return cfg.destinations.allowed(a);
    }

    private void connected(Conn c) {
        c.state = Conn.RELAY;
        c.touch(cfg.idleTimeoutMs);
        try {
            if (c.proto == Conn.SOCKS) socksReply(c, 0, (InetSocketAddress) c.remote.getLocalAddress());
            else if (c.httpConnect) reply(c, "HTTP/1.1 200 Connection established\r\n\r\n");
            pump(c);
        } catch (IOException e) {
            close(c);
        }
    }

    private void fail(Conn c, String why) {
        closeRemote(c);
        c.state = Conn.HANDSHAKE;
        c.timeout = System.currentTimeMillis() + 5_000;      // time to deliver the answer
        if (c.proto == Conn.SOCKS) {
            int rep = why.equals("no internet") ? 3 : why.equals("not allowed") ? 2
                    : (why.equals("unknown host") || why.equals("timeout")) ? 4 : 5;
            socksReply(c, rep, null);
        } else if (why.equals("no internet")) {
            httpError(c, 503, "Service Unavailable");
        } else if (why.equals("not allowed")) {
            httpError(c, 403, "Forbidden");
        } else {
            httpError(c, 502, "Bad Gateway");
        }
        c.closeAfterReply = true;
        try { pump(c); } catch (IOException e) { close(c); }
    }

    private void closeRemote(Conn c) {
        if (c.rk != null) c.rk.cancel();
        if (c.remote != null) try { c.remote.close(); } catch (IOException ignored) {}
        c.rk = null;
        c.remote = null;
    }

    private void close(Conn c) {
        if (c.state == Conn.CLOSED) return;
        c.state = Conn.CLOSED;
        if (c.ck != null) c.ck.cancel();
        try { c.client.close(); } catch (IOException ignored) {}
        closeRemote(c);
        conns.remove(c);
        active.set(conns.size());
    }

    // ------------------------------------------------------------------ helpers

    static final class Conn {
        static final int HANDSHAKE = 0, RESOLVING = 1, CONNECTING = 2, RELAY = 3, CLOSED = 4;
        static final int SOCKS = 1, HTTP = 2;
        final SocketChannel client;
        final InetAddress from;
        final ByteBuffer c2r, r2c;
        SocketChannel remote;
        SelectionKey ck, rk;
        int state = HANDSHAKE, proto, socksStep;
        boolean httpConnect, closeAfterReply, clientEof, remoteEof, upShut, downShut, blocked;
        String host;
        int port;
        InetAddress[] addrs;
        int next;
        long timeout;

        Conn(SocketChannel client, InetAddress from, int buf) {
            this.client = client;
            this.from = from;
            c2r = ByteBuffer.allocate(buf);
            r2c = ByteBuffer.allocate(buf);
        }

        void touch(int idleMs) {
            if (state == RELAY) timeout = System.currentTimeMillis() + idleMs;
        }

        long deadline() { return timeout; }
    }

    static final class HostPort {
        final String host;
        final int port;

        HostPort(String host, int port) { this.host = host; this.port = port; }

        /** host:port, [v6]:port, or host alone (then defaultPort; -1 = a port is required). */
        static HostPort parse(String s, int defaultPort) {
            if (s == null || s.isEmpty()) return null;
            String host;
            String port = null;
            if (s.startsWith("[")) {
                int close = s.indexOf(']');
                if (close < 0) return null;
                host = s.substring(1, close);
                if (close + 1 < s.length()) {
                    if (s.charAt(close + 1) != ':') return null;
                    port = s.substring(close + 2);
                }
            } else {
                int colon = s.lastIndexOf(':');
                if (colon >= 0 && s.indexOf(':') == colon) { host = s.substring(0, colon); port = s.substring(colon + 1); }
                else host = s;
            }
            int p = defaultPort;
            if (port != null) {
                try { p = Integer.parseInt(port); } catch (NumberFormatException e) { return null; }
            }
            if (host.isEmpty() || p < 1 || p > 65535) return null;
            for (int i = 0; i < host.length(); i++) {
                char ch = host.charAt(i);
                if (ch <= ' ' || ch == '/' || ch == '\\' || ch == '@') return null;
            }
            return new HostPort(host, p);
        }

        /** An address written as such (no DNS involved), or null for a name. */
        static InetAddress literal(String host) {
            try {
                if (host.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
                    InetAddress a = InetAddress.getByName(host);
                    return a instanceof Inet4Address ? a : null;
                }
                if (host.indexOf(':') >= 0 && host.matches("[0-9A-Fa-f:.%a-zA-Z]+")) {
                    InetAddress a = InetAddress.getByName(host);
                    return a instanceof Inet6Address ? a : null;
                }
            } catch (IOException ignored) {
            }
            return null;
        }
    }
}
