package pj2;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/**
 * ProxyServer
 * Usage:
 *   java ProxyServer         (no drop)
 *   java ProxyServer --drop  (simulate 1% packet drop)
 *
 * 1. Waits for a client connection
 * 2. Does handshake (exchange random numbers -> XOR key)
 * 3. Receives a URL from client (via yhgbfv cRRQ packet)
 * 4. Checks cache; fetches via HTTP if not cached
 * 5. Sends file using sliding window + RTO retransmission
 *    - ACK reader runs in a separate thread so sending and
 *      receiving ACKs never block each other
 * 6. Measures throughput and writes result to the HTML table file
 */
public class ProxyServer {

    private static final int    PORT       = 5050;
    private static final int    TIMEOUT_MS = 1000; // initial RTO in ms
    // Keep both names because the project currently uses "Throughtput.html".
    private static final String HTML_FILE_PRIMARY   = "Throughtput.html";
    private static final String HTML_FILE_FALLBACK  = "throughput.html";

    // Cache: URL -> file bytes
    private static final Map<String, byte[]> cache = new LinkedHashMap<>();
    private static final int MAX_CACHE = 10;

    private static boolean    dropEnabled = false;
    private static int        pairNumber  = 1; // default to pair 1
    private static final Random random    = new Random();

    public static void main(String[] args) throws Exception {
        for (String arg : args) {
            if (arg.equals("--drop")) {
                dropEnabled = true;
                System.out.println("Packet drop simulation ENABLED (1%)");
            }
            if (arg.startsWith("--pair=")) {
                pairNumber = Integer.parseInt(arg.substring(7));
                System.out.println("Host pair set to: " + pairNumber);
            }
        }

        ServerSocket serverSocket = new ServerSocket(PORT);
        System.out.println("Proxy listening on port " + PORT);

        while (true) {
            Socket socket = serverSocket.accept();
            System.out.println("Client connected: " + socket.getInetAddress());
            handleClient(socket);
        }
    }

    private static void handleClient(Socket socket) throws Exception {
        DataInputStream  in  = new DataInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());

        // Step 1: Handshake - exchange random numbers -> XOR key
        long myRandom    = new Random().nextLong();
        long theirRandom = in.readLong();
        out.writeLong(myRandom);
        out.flush();

        XorCipher cipher = new XorCipher(myRandom, theirRandom);
        System.out.println("Handshake complete. Session key established.");

        // Step 2: Receive RRQ packet (URL + window size)
        int    rrqLen = in.readInt();
        byte[] rrqRaw = new byte[rrqLen];
        in.readFully(rrqRaw);

        Packet rrq = Packet.parse(rrqRaw);
        if (rrq.opcode != Packet.RRQ) {
            System.out.println("Expected RRQ, got opcode: " + rrq.opcode);
            socket.close();
            return;
        }

        String url        = rrq.filename;
        int    windowSize = rrq.windowSize;
        System.out.println("Requested URL: " + url + " | Window size: " + windowSize);

        // Step 3: Check cache or fetch via HTTP
        byte[] fileData = cache.get(url);
        if (fileData != null) {
            System.out.println("Cache hit: " + url);
        } else {
            System.out.println("Cache miss. Fetching: " + url);
            fileData = fetchHTTP(url);
            if (fileData == null) {
                byte[] err = Packet.buildError((short) 0, "Failed to fetch URL");
                out.writeInt(err.length);
                out.write(err);
                out.flush();
                socket.close();
                return;
            }
            if (cache.size() >= MAX_CACHE) {
                String oldest = cache.keySet().iterator().next();
                cache.remove(oldest);
            }
            cache.put(url, fileData);
        }

        // Step 4: Split file into blocks
        List<byte[]> blocks      = splitIntoBlocks(fileData);
        int          totalBlocks = blocks.size();
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] hash = md.digest(fileData);
        String hashHex = HexFormat.of().formatHex(hash);
        System.out.println("Original file size: " + fileData.length + " bytes");
        System.out.println("Original SHA-256: " + hashHex);
        System.out.println("Sending " + totalBlocks + " blocks with window size " + windowSize);

        // Step 5: Single-thread window sender
        //
        // Protocol:
        // 1) Send one whole window of blocks.
        // 2) Wait for one ACK from client.
        // 3) If ACK says full window arrived, move to next window.
        // 4) If ACK is old or timeout happens, resend same window.
        //
        // ACK meaning in this version:
        //   ACK = highest contiguous block client has.
    
        int base = 1; // first block of current window

        long startTime = System.currentTimeMillis();
        socket.setSoTimeout(TIMEOUT_MS);
        while (base <= totalBlocks) {
            int windowStart = base;
            int windowEnd   = Math.min(windowStart + windowSize - 1, totalBlocks);

            System.out.println("\nSending window [" + windowStart + " .. " + windowEnd + "]");

            for (int seq = windowStart; seq <= windowEnd; seq++) {
                byte[] block     = blocks.get(seq - 1);
                byte[] encrypted = cipher.encrypt(block);
                byte[] dataPkt   = Packet.buildData(seq, encrypted);

                boolean dropPacket = dropEnabled && random.nextInt(100) == 0;
                if (dropPacket) {
                    System.out.println("  [DROP simulated] block " + seq);
                    continue;
                }

                out.writeInt(dataPkt.length);
                out.write(dataPkt);
                out.flush();
                System.out.println("Sent block " + seq);
            }

            try {
                int ackLen = in.readInt();
                byte[] ackRaw = new byte[ackLen];
                in.readFully(ackRaw);
                Packet ack = Packet.parse(ackRaw);

                if (ack.opcode != Packet.ACK) {
                    System.out.println("Received non-ACK packet while waiting. Resending same window.");
                    continue;
                }

                int ackedBlock = ack.blockNumber;
                System.out.println("Window ACK received: " + ackedBlock);

                if (ackedBlock >= windowEnd) {
                    // Client confirms this whole window arrived.
                    base = windowEnd + 1;
                } else if (ackedBlock < windowStart) {
                    // Old ACK means something in this window was missing.
                    // Keep base unchanged and resend this same window.
                    System.out.println("Old ACK detected. Resending window [" + windowStart + " .. " + windowEnd + "]");
                } else {
                    // Partial ACK (rare in this protocol). Move to next missing block.
                    base = ackedBlock + 1;
                    System.out.println("Partial ACK. Continuing from block " + base);
                }
            } catch (SocketTimeoutException e) {
                // No ACK arrived in time. Resend the same window.
                System.out.println("RTO expired waiting for window ACK. Resending window [" + windowStart + " .. " + windowEnd + "]");
            }
        }


        // Step 6: Measure throughput and update throughput.html
        long   elapsedMs  = System.currentTimeMillis() - startTime;
        double seconds    = elapsedMs / 1000.0;
        double kilobytes  = fileData.length / 1024.0;
        double throughput = kilobytes / seconds;

        System.out.printf("Transfer complete. Throughput: %.2f KB/s%n", throughput);
        updateHTML(windowSize, dropEnabled, throughput, pairNumber);

        socket.close();
    }

    // Write throughput result into the HTML results table.
    private static void updateHTML(int windowSize, boolean drop, double throughputKBs, int pair) {
        try {
            Path htmlPath = resolveHtmlPath();
            String content = Files.readString(htmlPath);

            String dropLabel = drop ? "drop" : "nodrop";
            String cellId    = "p" + pair + "-w" + windowSize + "-" + dropLabel;

            // Match the exact <td ... id="cellId" ...>...</td>, whatever current value is.
            String regex = "(<td[^>]*id=\"" + cellId + "\"[^>]*>)(.*?)(</td>)";
            String replacement = "$1" + String.format("%.2f KB/s", throughputKBs) + "$3";

            if (content.matches("(?s).*" + regex + ".*")) {
                content = content.replaceFirst("(?s)" + regex, replacement);

                // Remove "empty" class once a value exists.
                content = content.replace("class=\"empty\" id=\"" + cellId + "\"", "id=\"" + cellId + "\"");
                content = content.replace("id=\"" + cellId + "\" class=\"empty\"", "id=\"" + cellId + "\"");

                Files.writeString(htmlPath, content);
                System.out.println("Updated " + htmlPath + " cell: " + cellId);
            } else {
                System.out.println("Cell not found in HTML: " + cellId);
            }
        } catch (IOException e) {
            System.out.println("Could not update HTML: " + e.getMessage());
        }
    }

    // Locate the results HTML file from common run locations.
    private static Path resolveHtmlPath() {
        Path cwd = Path.of(System.getProperty("user.dir"));

        // 1) Current working directory
        Path inCwdPrimary = cwd.resolve(HTML_FILE_PRIMARY);
        if (Files.exists(inCwdPrimary)) return inCwdPrimary;
        Path inCwdFallback = cwd.resolve(HTML_FILE_FALLBACK);
        if (Files.exists(inCwdFallback)) return inCwdFallback;

        // 2) Typical project-root run location
        Path fromRootPrimary = cwd.resolve("demo/src/main/java/pj2/" + HTML_FILE_PRIMARY);
        if (Files.exists(fromRootPrimary)) return fromRootPrimary;
        Path fromRootFallback = cwd.resolve("demo/src/main/java/pj2/" + HTML_FILE_FALLBACK);
        if (Files.exists(fromRootFallback)) return fromRootFallback;

        // 3) If not found, create/target the primary name in cwd.
        return inCwdPrimary;
    }

    // Fetch a file from a URL using HTTP
    private static byte[] fetchHTTP(String urlStr) {
        try {
            URL               url  = new URL(urlStr);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            InputStream is  = conn.getInputStream();
            byte[]      buf = is.readAllBytes();
            is.close();
            return buf;
        } catch (Exception e) {
            System.out.println("HTTP fetch error: " + e.getMessage());
            return null;
        }
    }

    // Split file bytes into 512-byte blocks
    private static List<byte[]> splitIntoBlocks(byte[] data) {
        List<byte[]> blocks = new ArrayList<>();
        int i = 0;
        while (i < data.length) {
            int    end   = Math.min(i + Packet.BLOCK_SIZE, data.length);
            byte[] block = Arrays.copyOfRange(data, i, end);
            blocks.add(block);
            i = end;
        }
        return blocks;
    }
}