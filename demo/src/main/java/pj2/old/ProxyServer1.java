package pj2.old;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;


public class ProxyServer1 {

    // ── Where DataServer lives ─────────────────────────────────────────
    /** Default; override with {@code --data-host=name} for remote DataServer. */
    String dataHost = "localhost";
    /** UDP port where DataServer listens (default 8069; override with --data-port=). */
    int dataPort = 8069;
    static final int    BLKSIZE   = 1024;
    static final int    MAX_PKT   = 65535;

    // ── Packet opcodes ────────────────────────────────────────────────
    static final int OP_RRQ           = 1;
    static final int OP_DATA          = 3;
    static final int OP_ACK           = 4;
    static final int OP_ERROR         = 5;
    static final int OP_HANDSHAKE     = 11;
    static final int OP_HANDSHAKE_ACK = 12;

    // ── Runtime config ────────────────────────────────────────────────
    int    httpPort   = 8080;
    int    windowSize = 8;
    double dropRate   = 0.0;

    /** Set when tftpFetch fails so the 502 page can explain why. */
    volatile String lastFetchDetail = "";

    static final int CACHE_MAX = 10;

    static class CachedFile {
        final byte[] data;
        final String mime;
        CachedFile(byte[] data, String mime) { this.data = data; this.mime = mime; }
    }

    final Map<String, CachedFile> cache = Collections.synchronizedMap(
        new LinkedHashMap<String, CachedFile>(CACHE_MAX, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String,CachedFile> e) {
                boolean evict = size() > CACHE_MAX;
                if (evict) System.out.println("[Cache] Evicted: " + e.getKey());
                return evict;
            }
        }
    );

    public static void main(String[] args) throws Exception {
        ProxyServer1 proxy = new ProxyServer1();
        for (String a : args) {
            if (a.equals("--drop"))         proxy.dropRate   = 0.01;
            if (a.startsWith("--window="))  proxy.windowSize = Integer.parseInt(a.substring(9));
            if (a.startsWith("--port="))    proxy.httpPort   = Integer.parseInt(a.substring(7));
            if (a.startsWith("--data-port=")) proxy.dataPort = Integer.parseInt(a.substring(12));
            if (a.startsWith("--data-host=")) proxy.dataHost = a.substring(12);
        }
        proxy.run();
    }

    void run() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        try (ServerSocket ss = new ServerSocket(httpPort)) {
            System.out.println("ProxyServer (HTTP) — this is your web server; no Python needed.");
            System.out.println("  Listening: http://localhost:" + httpPort);
            System.out.println("  → DataServer must be running: UDP " + dataHost + ":" + dataPort);
            System.out.println("  → Window size: " + windowSize);
            System.out.println("  → Packet drop: " + (dropRate > 0 ? "1% ON" : "OFF"));
            System.out.println();
            System.out.println("In a BROWSER use this host (not http://picture.png):");
            System.out.println("  http://localhost:" + httpPort + "/<filename>   e.g. /Su.png or /magic.png");
            System.out.println("  (put files in Project2/photos/ or demo/photos/)");
            System.out.println("Also: http://localhost:" + httpPort + "/throughput");

            while (true) {
                Socket client = ss.accept();
                pool.submit(() -> handleHttpClient(client));
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────
    //  HTTP: handle one browser/client connection
    // ─────────────────────────────────────────────────────────────────
    void handleHttpClient(Socket client) {
        try (client;
             BufferedReader in  = new BufferedReader(
                 new InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1));
             OutputStream   out = client.getOutputStream()) {

            // Read the first line of the HTTP request, e.g.:
            //   "GET /Su.png HTTP/1.1"
            //   "GET http://localhost:8080/magic.png HTTP/1.1"  (absolute form)
            String line = in.readLine();
            if (line == null || line.isBlank()) return;

            // Drain the rest of the headers (we don't need them)
            String h;
            while ((h = in.readLine()) != null && !h.isBlank()) {}

            String[] parts  = line.split("\\s+");
            String   method = parts.length > 0 ? parts[0] : "GET";
            String   path   = parts.length > 1 ? parseRequestTarget(parts[1]) : "/";

            // ── Special API endpoints ──────────────────────────────────
            if (path.equals("/api/cache")) {
                sendHtml(out, buildCachePage());
                return;
            }
            if (path.equals("/throughput") || path.equals("/results")) {
                sendHtml(out, buildThroughputPage());
                return;
            }

            // ── Regular file request ───────────────────────────────────
            if (path.equals("/")) path = "/index.html";
            serveFile(out, path);

        } catch (Exception e) {
            System.err.println("[Proxy] HTTP handler failed: " + e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * Path only: strips {@code ?query} and {@code #fragment}, handles
     * absolute request-URLs, percent-decoding. Wrong MIME / empty responses
     * in browsers often come from a raw {@code /file.png?...} path.
     */
    static String parseRequestTarget(String raw) {
        if (raw == null || raw.isEmpty()) return "/";
        int cut = raw.length();
        int q = raw.indexOf('?');
        int h = raw.indexOf('#');
        if (q >= 0) cut = Math.min(cut, q);
        if (h >= 0) cut = Math.min(cut, h);
        String s = raw.substring(0, cut);
        if (s.isEmpty()) return "/";
        if (s.startsWith("http://") || s.startsWith("https://")) {
            try {
                URI u = new URI(s);
                String p = u.getPath();
                s = (p == null || p.isEmpty()) ? "/" : p;
            } catch (URISyntaxException e) {
                return "/";
            }
        }
        try {
            s = URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ignored) { /* malformed % */ }
        if (!s.startsWith("/")) s = "/" + s;
        return s.isEmpty() ? "/" : s;
    }

    // ─────────────────────────────────────────────────────────────────
    //  Serve a file: check cache first, then fetch from DataServer
    // ─────────────────────────────────────────────────────────────────
    void serveFile(OutputStream out, String filePath) throws Exception {
        // Check the cache first
        CachedFile cached;
        synchronized (cache) { cached = cache.get(filePath); }

        if (cached != null) {
            System.out.println("[Proxy] Cache HIT: " + filePath);
            sendBytes(out, 200, cached.mime, cached.data, "HIT");
            return;
        }

        // Cache MISS → fetch from DataServer via TFTP+XOR
        System.out.println("[Proxy] Cache MISS: " + filePath + " → fetching from DataServer...");
        CachedFile fetched = tftpFetch(filePath);

        if (fetched == null) {
            String msg = "<h1>502 Bad Gateway</h1><p>Could not fetch: " + esc(filePath) + "</p>";
            if (lastFetchDetail != null && !lastFetchDetail.isEmpty()) {
                msg += "<p style='color:#c00'><b>Reason:</b> " + esc(lastFetchDetail) + "</p>";
            }
            msg += "<p>Check: (1) <code>DataServer</code> is running on UDP " + dataPort
                + ", (2) put the file in <code>Project2/photos/</code> or <code>demo/photos/</code> "
                + "(filenames are matched case-insensitively, e.g. <code>Su.png</code> vs <code>su.PNG</code>).</p>";
            sendHtml(out, msg);
            return;
        }

        // Store in cache and respond
        synchronized (cache) { cache.put(filePath, fetched); }
        System.out.println("[Proxy] Fetched and cached: " + filePath
            + " (" + fetched.data.length + " bytes)");
        sendBytes(out, 200, fetched.mime, fetched.data, "MISS");
    }

    // ─────────────────────────────────────────────────────────────────
    //  TFTP+XOR client: fetch one file from DataServer
    // ─────────────────────────────────────────────────────────────────
    CachedFile tftpFetch(String filePath) {
        lastFetchDetail = "";
        try (DatagramSocket sock = new DatagramSocket()) {
            sock.setSoTimeout(5000);
            InetAddress ds = InetAddress.getByName(dataHost);

            // ── Step 1: Send RRQ ───────────────────────────────────────
            byte[] rrq = buildRRQ(filePath, windowSize);
            sock.send(new DatagramPacket(rrq, rrq.length, ds, dataPort));

            byte[]         buf = new byte[MAX_PKT];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);

            // ── Step 2: Receive HANDSHAKE ──────────────────────────────
            //  The DataServer replies from a NEW ephemeral port (its session port).
            //  We must remember that port — all future packets for THIS session
            //  come from it.
            sock.receive(pkt);
            int sessionPort = pkt.getPort();   // DataServer's session port

            if (opcode(buf) == OP_ERROR) {
                lastFetchDetail = errorMsg(buf, pkt.getLength());
                System.err.println("[Proxy] Server error: " + lastFetchDetail);
                return null;
            }
            if (opcode(buf) != OP_HANDSHAKE) {
                lastFetchDetail = "Expected HANDSHAKE, got opcode " + opcode(buf);
                System.err.println("[Proxy] " + lastFetchDetail);
                return null;
            }

            long serverNonce = nonce(buf);

            // ── Step 3: Send HANDSHAKE_ACK with our own nonce ──────────
            SecureRandom rng   = new SecureRandom();
            long myNonce       = rng.nextLong();
            byte[] ack = buildHandshake(OP_HANDSHAKE_ACK, rng.nextInt(), myNonce);
            sock.send(new DatagramPacket(ack, ack.length, ds, sessionPort));

            // Both sides compute the same key: serverNonce XOR myNonce
            long xorKey = serverNonce ^ myNonce;
            if (xorKey == 0) xorKey = 0xDEADBEEFL;
            System.out.printf("[Proxy] Session key: 0x%016X%n", xorKey);

            // ── Step 4: Receive DATA blocks ────────────────────────────
            //  We use a sliding window receiver:
            //   - Keep a buffer of out-of-order blocks
            //   - Send cumulative ACK = highest in-order block received
            //   - Reassemble blocks in order into the output stream
            //
            ByteArrayOutputStream assembled = new ByteArrayOutputStream();
            TreeMap<Integer,byte[]> outOfOrder = new TreeMap<>();
            int  nextExpected = 1;
            int  retransmits  = 0;
            double rto        = 1000;
            double srtt       = -1, rttvar = 0;
            Map<Integer,Long> sentAck = new HashMap<>();
            boolean done      = false;

            while (!done) {
                sock.setSoTimeout((int) Math.max(200, rto));
                pkt = new DatagramPacket(buf, buf.length);

                try {
                    sock.receive(pkt);
                    // Optional 1% loss on receive (same flag as DataServer --drop)
                    if (dropRate > 0 && Math.random() < dropRate) {
                        continue;
                    }
                } catch (SocketTimeoutException e) {
                    // Re-send cumulative ACK so DataServer knows where we stopped
                    rto = Math.min(60000, rto * 2);
                    retransmits++;
                    byte[] cumAck = buildAck(nextExpected - 1);
                    sock.send(new DatagramPacket(cumAck, cumAck.length, ds, sessionPort));
                    continue;
                }

                // Ignore packets from wrong port (stale from previous session)
                if (pkt.getPort() != sessionPort) continue;

                if (opcode(buf) == OP_ERROR) {
                    lastFetchDetail = errorMsg(buf, pkt.getLength());
                    System.err.println("[Proxy] TFTP error: " + lastFetchDetail);
                    return null;
                }
                if (opcode(buf) != OP_DATA) continue;

                int seqno = seqno(buf);

                // Only accept blocks within our window
                if (seqno < nextExpected || seqno >= nextExpected + windowSize) {
                    // Out-of-window: send a duplicate ACK to help the server
                    byte[] dupAck = buildAck(nextExpected - 1);
                    sock.send(new DatagramPacket(dupAck, dupAck.length, ds, sessionPort));
                    continue;
                }

                // Extract and DECRYPT the payload
                int    payloadLen = pkt.getLength() - 4;
                byte[] encrypted  = Arrays.copyOfRange(buf, 4, 4 + payloadLen);
                int    blockIndex = seqno - 1;   // 0-based for encryption
                byte[] plain      = xorDecrypt(encrypted, xorKey, blockIndex);

                // Buffer this block (may be out of order)
                outOfOrder.put(seqno, plain);

                // Drain any consecutive in-order blocks into the output
                while (!outOfOrder.isEmpty() && outOfOrder.firstKey() == nextExpected) {
                    assembled.write(outOfOrder.remove(nextExpected));
                    nextExpected++;
                }

                // Update RTT estimate
                Long t = sentAck.get(seqno);
                if (t != null) {
                    double sample = System.currentTimeMillis() - t;
                    if (srtt < 0) { srtt = sample; rttvar = sample / 2.0; }
                    else {
                        rttvar = 0.75 * rttvar + 0.25 * Math.abs(srtt - sample);
                        srtt   = 0.875 * srtt   + 0.125 * sample;
                    }
                    rto = Math.min(60000, Math.max(200, srtt + 4 * rttvar));
                }

                // Send cumulative ACK
                byte[] cumAck = buildAck(nextExpected - 1);
                sentAck.put(nextExpected - 1, System.currentTimeMillis());
                sock.send(new DatagramPacket(cumAck, cumAck.length, ds, sessionPort));

                // RFC 1350: the last block is shorter than BLKSIZE
                if (payloadLen < BLKSIZE) done = true;
            }

            byte[] data = assembled.toByteArray();
            System.out.printf("[Proxy] Received %d bytes  retransmits=%d%n",
                data.length, retransmits);

            // ── Step 5: Validate — write to /tmp and compare ──────────
            validate(filePath, data);

            return new CachedFile(data, mimeFor(filePath));

        } catch (Exception e) {
            lastFetchDetail = e.getMessage() != null ? e.getMessage() : e.toString();
            System.err.println("[Proxy] Fetch failed: " + lastFetchDetail);
            return null;
        }
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Same rules as DataServer: {@code photos/} or {@code ../photos/}, case-insensitive name. */
    static File findOriginalForCompare(String name) {
        for (String root : new String[] { "../photos", "photos" }) {
            File exact = new File(root, name);
            if (exact.isFile()) return exact;
            File dir = new File(root);
            if (!dir.isDirectory()) continue;
            String[] list = dir.list();
            if (list == null) continue;
            String want = name.toLowerCase(Locale.ROOT);
            for (String n : list) {
                if (n != null && n.toLowerCase(Locale.ROOT).equals(want)) {
                    return new File(dir, n);
                }
            }
        }
        return new File("photos", name);
    }

    // ─────────────────────────────────────────────────────────────────
    //  Validate by writing to /tmp and comparing with the source
    // ─────────────────────────────────────────────────────────────────
    static void validate(String path, byte[] data) {
        try {
            String fname = path.replaceAll("^/+", "").replace('/', '_');
            Path   dir   = Paths.get("/tmp/proxy_recv");
            Files.createDirectories(dir);
            Path   tmp   = dir.resolve(fname);
            Files.write(tmp, data);

            String baseName = path.replaceAll("^/+", "");
            File orig = findOriginalForCompare(baseName);
            if (!orig.isFile()) {
                System.out.println("[Validate] No source file to compare (looked in photos/ and ../photos/).");
                return;
            }
            int rc = new ProcessBuilder("cmp", "--silent",
                         orig.getAbsolutePath(), tmp.toString())
                     .redirectErrorStream(true).start().waitFor();
            System.out.println("[Validate] " + (rc == 0 ? "✓ MATCH" : "✗ MISMATCH")
                + "  " + tmp);
        } catch (Exception e) {
            System.err.println("[Validate] " + e.getMessage());
        }
    }

    // ─────────────────────────────────────────────────────────────────
    //  XOR Decrypt  (identical to encrypt — XOR is its own inverse)
    // ─────────────────────────────────────────────────────────────────
    static byte[] xorDecrypt(byte[] input, long masterKey, int blockIndex) {
        long   seed   = masterKey ^ ((long) blockIndex << 16);
        if (seed == 0) seed = 0xCAFEBABEL;
        byte[] output = new byte[input.length];
        for (int i = 0; i < input.length; i++) {
            seed ^= (seed << 13);
            seed ^= (seed >>> 7);
            seed ^= (seed << 17);
            output[i] = (byte) (input[i] ^ seed);
        }
        return output;
    }

    // ─────────────────────────────────────────────────────────────────
    //  Packet builders
    // ─────────────────────────────────────────────────────────────────

    /** Build an RRQ packet with windowsize option. */
    static byte[] buildRRQ(String filename, int winSize) {
        String s = "\u0000\u0001" + filename + "\u0000octet\u0000windowsize\u0000" + winSize + "\u0000";
        return s.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** Build a 4-byte ACK: [0x00][0x04][blockHi][blockLo] */
    static byte[] buildAck(int blockNum) {
        return new byte[]{0, (byte) OP_ACK,
                          (byte)(blockNum >> 8), (byte)(blockNum & 0xFF)};
    }

    /** Build a HANDSHAKE or HANDSHAKE_ACK packet: 14 bytes. */
    static byte[] buildHandshake(int opcode, int id, long nonce) {
        byte[] b = new byte[14];
        b[0] = 0; b[1] = (byte) opcode;
        b[2] = (byte)(id >> 24); b[3] = (byte)(id >> 16);
        b[4] = (byte)(id >>  8); b[5] = (byte) id;
        for (int i = 0; i < 8; i++) b[6 + i] = (byte)(nonce >> (56 - 8*i));
        return b;
    }

    // ─────────────────────────────────────────────────────────────────
    //  Packet parsers
    // ─────────────────────────────────────────────────────────────────

    static int opcode(byte[] buf) {
        return ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
    }
    static int seqno(byte[] buf) {
        return ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
    }
    static long nonce(byte[] buf) {
        long n = 0;
        for (int i = 0; i < 8; i++) n = (n << 8) | (buf[6 + i] & 0xFF);
        return n;
    }
    static String errorMsg(byte[] buf, int len) {
        return len > 4 ? new String(buf, 4, len - 5) : "(no message)";
    }

    // ─────────────────────────────────────────────────────────────────
    //  HTTP response helpers
    // ─────────────────────────────────────────────────────────────────

    /** Send a byte array as an HTTP response. */
    void sendBytes(OutputStream out, int status, String mime,
                   byte[] body, String cacheStatus) throws IOException {
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 ").append(status).append(" OK\r\n");
        hdr.append("Content-Type: ").append(mime).append("\r\n");
        hdr.append("Content-Length: ").append(body.length).append("\r\n");
        hdr.append("X-Cache: ").append(cacheStatus).append("\r\n");
        hdr.append("Access-Control-Allow-Origin: *\r\n");
        if (mime != null && mime.startsWith("image/")) {
            hdr.append("Content-Disposition: inline\r\n");
        }
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes("US-ASCII"));
        out.write(body);
        out.flush();
    }

    /** Send an HTML string as an HTTP response. */
    void sendHtml(OutputStream out, String html) throws IOException {
        sendBytes(out, 200, "text/html; charset=utf-8",
                  html.getBytes("UTF-8"), "N/A");
    }

    // ─────────────────────────────────────────────────────────────────
    //  Cache status page (served at /api/cache)
    // ─────────────────────────────────────────────────────────────────
    String buildCachePage() {
        StringBuilder sb = new StringBuilder(
            "<html><head><title>Proxy Cache</title>" +
            "<style>body{font-family:monospace;background:#111;color:#eee;padding:2rem}" +
            "table{border-collapse:collapse;width:100%}" +
            "th,td{border:1px solid #444;padding:8px;text-align:left}" +
            "th{background:#222}</style></head><body>" +
            "<h2>Proxy Cache Contents</h2><table>" +
            "<tr><th>Path</th><th>Size (bytes)</th><th>MIME</th></tr>");
        synchronized (cache) {
            if (cache.isEmpty()) {
                sb.append("<tr><td colspan=3>(empty)</td></tr>");
            } else {
                for (Map.Entry<String, CachedFile> e : cache.entrySet()) {
                    sb.append("<tr><td><a href='").append(e.getKey())
                      .append("' style='color:#7af'>").append(e.getKey()).append("</a></td>")
                      .append("<td>").append(e.getValue().data.length).append("</td>")
                      .append("<td>").append(e.getValue().mime).append("</td></tr>");
                }
            }
        }
        sb.append("</table><br><a href='/api/cache'>Refresh</a> · <a href='/throughput'>Throughput</a></body></html>");
        return sb.toString();
    }

    /**
     * Throughput results page: Pair A (DataServer on pi, proxy on laptop); Pair B (LAN rho→pi).
     * kbps from DataServer console when each transfer completes.
     */
    String buildThroughputPage() {
        String css = ""
            + "body{font-family:system-ui,-apple-system,Segoe UI,sans-serif;background:#12121a;color:#e8e8ed;line-height:1.5;"
            + "max-width:920px;margin:0 auto;padding:2rem 1.25rem 3rem}"
            + "h1{font-size:1.75rem;font-weight:600;letter-spacing:-.02em;margin:0 0 .25rem;color:#f2f2f7}"
            + "h2{font-size:1.15rem;font-weight:600;margin:0 0 .5rem;color:#c7c7d1}"
            + "h3{font-size:.95rem;font-weight:600;margin:1rem 0 .4rem;color:#a8a8b8}"
            + ".lead{color:#9b9ba8;font-size:.95rem;margin:0 0 1.75rem}"
            + ".pair{border-radius:10px;padding:1.25rem 1.35rem;margin-bottom:1.75rem;border:1px solid #2a2a38;"
            + "background:linear-gradient(145deg,#1c1c28 0%,#181822 100%)}"
            + ".pair-a{border-left:4px solid #34c759}"
            + ".pair-b{border-left:4px solid #ff9f0a}"
            + ".pair-desc{color:#a5a5b3;font-size:.9rem;margin:0 0 1rem}"
            + ".pair-badge{display:inline-block;font-size:.7rem;font-weight:600;text-transform:uppercase;"
            + "letter-spacing:.06em;padding:.2rem .5rem;border-radius:4px;margin-bottom:.6rem}"
            + ".badge-measured{background:#1a3d2a;color:#6ee7a0}"
            + ".badge-pending{background:#3d3018;color:#ffc14d}"
            + "table{border-collapse:collapse;width:100%;margin:.75rem 0 0}"
            + "caption{caption-side:top;text-align:left;font-weight:600;color:#b8b8c8;padding:0 0 .5rem;font-size:.88rem}"
            + "th,td{border:1px solid #35354a;padding:10px 12px;text-align:left}"
            + "th{background:#222230;color:#d0d0dc;font-weight:600;font-size:.85rem}"
            + "td{color:#e4e4ea}"
            + "td.pending{color:#888896;font-style:italic}"
            + "code,pre{font-family:ui-monospace,SFMono-Regular,Consolas,monospace;font-size:.82rem}"
            + "code{background:#252532;padding:.15rem .45rem;border-radius:4px;color:#b8e0ff}"
            + "pre{background:#0d0d12;border:1px solid #2e2e3d;border-radius:8px;padding:1rem 1.1rem;"
            + "overflow-x:auto;color:#c8cad4;line-height:1.45;margin:.4rem 0}"
            + "pre code{background:none;padding:0;color:inherit}"
            + ".howto,.conditions{margin-top:2rem}"
            + ".conditions ul{margin:.4rem 0 0;padding-left:1.25rem;color:#b4b4c0}"
            + ".conditions li{margin:.35rem 0}"
            + ".note{font-size:.88rem;color:#8e8e9c;margin:1rem 0 0}"
            + "a{color:#64b5f6}a:hover{color:#90caf9}"
            + ".footer{margin-top:2rem;padding-top:1rem;border-top:1px solid #2a2a38;color:#7a7a8a;font-size:.9rem}";
        return "<!DOCTYPE html><html lang='en'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<title>TFTP proxy throughput</title><style>" + css + "</style></head><body>"
            + "<h1>Throughput</h1>"
            + "<p class='lead'>Effective throughput (kbps) is reported by <code>DataServer</code> when each transfer finishes. "
            + "<strong>Pair&nbsp;A</strong>: data on <code>pi.cs.oswego.edu</code>, HTTP proxy on your laptop. "
            + "<strong>Pair&nbsp;B</strong>: two lab hosts on the Oswego CS LAN (rho → pi).</p>"

            + "<section class='pair pair-a' aria-labelledby='pair-a-h'>"
            + "<span class='pair-badge badge-pending'>Pending measurement</span>"
            + "<h2 id='pair-a-h'>Pair A — pi (data) + laptop (proxy)</h2>"
            + "<p class='pair-desc'><code>DataServer</code> on <strong>pi.cs.oswego.edu</strong> (UDP 8069). "
            + "<code>ProxyServer</code> on your Mac with <code>--data-host=pi.cs.oswego.edu</code>. "
            + "Put files under <code>demo/photos/</code> on <strong>pi</strong>. If UDP from home is blocked, use campus Wi‑Fi or Oswego VPN.</p>"
            + "<table>"
            + "<caption>Fill after you measure (read kbps on pi’s DataServer output)</caption>"
            + "<tr><th>Window</th><th>No drop (kbps)</th><th>1% drop (kbps)</th></tr>"
            + "<tr><td>1</td><td class='pending'>—</td><td class='pending'>—</td></tr>"
            + "<tr><td>8</td><td class='pending'>—</td><td class='pending'>—</td></tr>"
            + "<tr><td>64</td><td class='pending'>—</td><td class='pending'>—</td></tr>"
            + "</table></section>"

            + "<section class='pair pair-b' aria-labelledby='pair-b-h'>"
            + "<span class='pair-badge badge-pending'>Pending measurement</span>"
            + "<h2 id='pair-b-h'>Pair B — LAN (rho → pi)</h2>"
            + "<p class='pair-desc'><code>DataServer</code> on <strong>rho.cs.oswego.edu</strong> (UDP 8069). "
            + "<code>ProxyServer</code> on <strong>pi.cs.oswego.edu</strong> with <code>--data-host=rho.cs.oswego.edu</code>.</p>"
            + "<table>"
            + "<caption>Measured over SUNY Oswego LAN, April 2026</caption>"
            + "<tr><th>Window</th><th>No drop (kbps)</th><th>1% drop (kbps)</th></tr>"
            + "<tr><td>1</td><td class='pending'>—</td><td class='pending'>—</td></tr>"
            + "<tr><td>8</td><td class='pending'>—</td><td class='pending'>—</td></tr>"
            + "<tr><td>64</td><td class='pending'>—</td><td class='pending'>—</td></tr>"
            + "</table></section>"

            + "<section class='howto' aria-labelledby='howto-h'>"
            + "<h2 id='howto-h'>How to run</h2>"
            + "<p class='pair-desc' style='margin-bottom:.75rem'>Use the Maven <strong>demo</strong> directory (where <code>pom.xml</code> lives). "
            + "Build with <code>mvn -q compile</code> before <code>java -cp target/classes …</code>.</p>"

            + "<h3>Pair A — DataServer on pi, proxy on your laptop</h3>"
            + "<p class='pair-desc' style='margin-bottom:.5rem'><strong>1) SSH to pi</strong> (replace with your CS username):</p>"
            + "<pre><code>ssh YOU@pi.cs.oswego.edu\n"
            + "cd ~/Xor-TFTP-Proxy/demo\n"
            + "mvn -q compile\n"
            + "java -cp target/classes pj2.DataServer --port=8069</code></pre>"
            + "<p class='pair-desc' style='margin-bottom:.5rem'><strong>2) On your Mac</strong> (new terminal, your clone of the repo):</p>"
            + "<pre><code>cd ~/Desktop/CSC445/Xor-TFTP-Proxy/demo\n"
            + "mvn -q compile\n"
            + "java -cp target/classes pj2.ProxyServer --port=8080 --data-host=pi.cs.oswego.edu --window=8</code></pre>"
            + "<p class='note'>Adjust <code>cd</code> to match where your project lives. Change <code>--window=</code>; add <code>--drop</code> on proxy and/or DataServer for 1% runs.</p>"
            + "<p class='pair-desc' style='margin-bottom:.5rem'><strong>3) Fetch via your laptop’s proxy:</strong></p>"
            + "<pre><code>curl http://localhost:8080/Su.png -o /dev/null</code></pre>"
            + "<p class='note'>Watch the <strong>pi</strong> terminal for <code>[DataServer] Done … kbps</code>.</p>"

            + "<h3>Pair B — DataServer on rho, proxy on pi</h3>"
            + "<p class='pair-desc' style='margin-bottom:.5rem'><strong>SSH session 1 (rho):</strong></p>"
            + "<pre><code>ssh YOU@rho.cs.oswego.edu\n"
            + "cd ~/Xor-TFTP-Proxy/demo\n"
            + "mvn -q compile\n"
            + "java -cp target/classes pj2.DataServer --port=8069</code></pre>"
            + "<p class='pair-desc' style='margin-bottom:.5rem'><strong>SSH session 2 (pi):</strong></p>"
            + "<pre><code>ssh YOU@pi.cs.oswego.edu\n"
            + "cd ~/Xor-TFTP-Proxy/demo\n"
            + "mvn -q compile\n"
            + "java -cp target/classes pj2.ProxyServer --port=8080 --data-host=rho.cs.oswego.edu --window=8</code></pre>"
            + "<p class='note'>Change <code>--window=</code> (and add <code>--drop</code> on proxy and/or server for 1% runs). Put test files under <code>demo/photos/</code> on <strong>rho</strong>.</p>"

            + "<h3>Pair B — trigger a fetch</h3>"
            + "<pre><code>curl http://pi.cs.oswego.edu:8080/Su.png -o /dev/null</code></pre>"
            + "<p class='note'>Read <strong>kbps</strong> on <strong>rho</strong>’s DataServer. Avoid cache hits: new filename or restart <code>ProxyServer</code> on pi.</p>"
            + "</section>"

            + "<section class='conditions' aria-labelledby='cond-h'>"
            + "<h2 id='cond-h'>Test conditions</h2>"
            + "<ul>"
            + "<li><strong>File used:</strong> ~5&nbsp;MB for no-drop runs; ~200&nbsp;KB for 1% drop runs.</li>"
            + "<li><strong>Pair A:</strong> laptop ↔ <code>pi.cs.oswego.edu</code> over the internet (or VPN / on-campus); UDP&nbsp;8069 must reach pi from your Mac.</li>"
            + "<li><strong>Pair B:</strong> SUNY Oswego CS LAN (rho ↔ pi) — short RTT between lab hosts.</li>"
            + "</ul></section>"

            + "<p class='footer'><a href='/'>Home</a> · <a href='/api/cache'>Cache</a></p>"
            + "</body></html>";
    }

    // ─────────────────────────────────────────────────────────────────
    //  MIME type lookup
    // ─────────────────────────────────────────────────────────────────
    static String mimeFor(String filename) {
        String f = filename.toLowerCase();
        if (f.endsWith(".png"))                return "image/png";
        if (f.endsWith(".jpg")||f.endsWith(".jpeg")) return "image/jpeg";
        if (f.endsWith(".gif"))                return "image/gif";
        if (f.endsWith(".html")||f.endsWith(".htm")) return "text/html";
        if (f.endsWith(".txt"))                return "text/plain";
        if (f.endsWith(".css"))                return "text/css";
        if (f.endsWith(".js"))                 return "application/javascript";
        return "application/octet-stream";
    }
}