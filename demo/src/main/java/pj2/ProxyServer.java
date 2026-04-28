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
 * 6. Measures throughput and writes result to throughput.html
 */
public class ProxyServer {

    private static final int    PORT       = 5050;
    private static final int    TIMEOUT_MS = 1000; // initial RTO in ms
    private static final String HTML_FILE  = "throughput.html";

    // Cache: URL -> file bytes
    private static final Map<String, byte[]> cache = new LinkedHashMap<>();
    private static final int MAX_CACHE = 10;

    private static boolean    dropEnabled = false;
    private static final Random random    = new Random();

    public static void main(String[] args) throws Exception {
        for (String arg : args) {
            if (arg.equals("--drop")) {
                dropEnabled = true;
                System.out.println("Packet drop simulation ENABLED (1%)");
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

        // Step 5: Sliding window send with RTO retransmission
        //
        // Problem with single-threaded approach:
        //   After filling the window, proxy blocks on in.readInt() waiting
        //   for ACK. But if a packet was dropped, client keeps sending
        //   duplicate ACKs while proxy is stuck — deadlock.
        //
        // Fix: ACK reader runs in its own thread. Sender loop just sends
        //   and waits on a lock. ACK reader wakes it up when progress is made.

        // Shared state — arrays so lambda can capture and modify them
        final int[]     base          = {1};          // oldest unacked block
        final int[]     nextSeq       = {1};          // next block to send
        final double[]  estimatedRTT  = {TIMEOUT_MS};
        final double[]  devRTT        = {0};
        final int[]     rto           = {TIMEOUT_MS};
        final long[]    sendTime      = new long[totalBlocks + 1];
        final boolean[] retransmitting = {false};     // true while we are replaying lost packets
        final Object    lock          = new Object(); // coordinates sender + ACK reader

        long startTime = System.currentTimeMillis();

        // --- ACK Reader Thread ---
        // Reads ACKs continuously; updates base or triggers retransmit
        Thread ackReader = new Thread(() -> {
            try {
                while (true) {
                    int    ackLen = in.readInt();
                    byte[] ackRaw = new byte[ackLen];
                    in.readFully(ackRaw);

                    Packet ack = Packet.parse(ackRaw);
                    if (ack.opcode != Packet.ACK) continue;

                    int ackedBlock = ack.blockNumber;

                    synchronized (lock) {
                        if (ackedBlock >= base[0]) {
                            // New ACK: update RTO, slide window forward
                            System.out.println("ACK received for block " + ackedBlock);

                            long sampleRTT  = System.currentTimeMillis() - sendTime[ackedBlock];
                            estimatedRTT[0] = 0.875 * estimatedRTT[0] + 0.125 * sampleRTT;
                            devRTT[0]       = 0.75  * devRTT[0] + 0.25 * Math.abs(sampleRTT - estimatedRTT[0]);
                            rto[0]          = (int) (estimatedRTT[0] + 4 * devRTT[0]);

                            base[0]           = ackedBlock + 1;
                            retransmitting[0] = false; // fresh ACK — retransmit cycle is done
                            lock.notifyAll();          // wake sender — window has space now

                        } else if (!retransmitting[0]) {
                            // Duplicate ACK and we are NOT already retransmitting:
                            // trigger one retransmit and set the flag so we ignore
                            // further duplicates until a new ACK arrives
                            System.out.println("Duplicate ACK for block " + ackedBlock
                                + " — retransmitting from block " + base[0]);
                            nextSeq[0]        = base[0];
                            retransmitting[0] = true;
                            lock.notifyAll();

                        } else {
                            // Already retransmitting — ignore this duplicate ACK
                            System.out.println("Ignoring duplicate ACK for block "
                                + ackedBlock + " (retransmit already in progress)");
                        }
                    }
                }
            } catch (Exception e) {
                // Socket closed when transfer finishes — exit quietly
            }
        });
        ackReader.setDaemon(true); // dies automatically when main thread finishes
        ackReader.start();

        // --- Sender Loop ---
        // Sends packets within the window. Waits (releases lock) when
        // window is full so ACK reader can make progress.
        while (true) {
            int     seqToSend;
            byte[]  packetToSend;
            boolean dropPacket;

            synchronized (lock) {
                // All blocks acknowledged — done
                if (base[0] > totalBlocks) break;

                // If window has space, prepare exactly one packet and let I/O happen outside the lock.
                if (nextSeq[0] <= totalBlocks && nextSeq[0] < base[0] + windowSize) {
                    seqToSend = nextSeq[0];

                    byte[] block     = blocks.get(seqToSend - 1);
                    byte[] encrypted = cipher.encrypt(block);
                    packetToSend     = Packet.buildData(seqToSend, encrypted);

                    sendTime[seqToSend] = System.currentTimeMillis();
                    nextSeq[0]++;
                    dropPacket = dropEnabled && random.nextInt(100) == 0;
                } else {
                    // Window is full (or all data has been sent). Wait for ACK progress or timeout.
                    try {
                        lock.wait(rto[0]);
                    } catch (InterruptedException e) {
                        break;
                    }

                    // If no ACK advanced base in time, trigger Go-Back-N style retransmission.
                    if (base[0] <= totalBlocks) {
                        long oldestSent = sendTime[base[0]];
                        if (oldestSent > 0 && System.currentTimeMillis() - oldestSent > rto[0]) {
                            System.out.println("RTO expired! Retransmitting from block " + base[0]);
                            nextSeq[0] = base[0];
                            rto[0]     = Math.min(rto[0] * 2, 60000); // exponential backoff
                        }
                    }
                    continue;
                }
            }

            // Actual network I/O happens outside synchronized(lock) so ACK reader can slide base concurrently.
            if (dropPacket) {
                System.out.println("  [DROP simulated] block " + seqToSend);
            } else {
                out.writeInt(packetToSend.length);
                out.write(packetToSend);
                out.flush();
                System.out.println("Sent block " + seqToSend);
            }
        }


        // Step 6: Measure throughput and update throughput.html
        long   elapsedMs  = System.currentTimeMillis() - startTime;
        double seconds    = elapsedMs / 1000.0;
        double kilobytes  = fileData.length / 1024.0;
        double throughput = kilobytes / seconds;

        System.out.printf("Transfer complete. Throughput: %.2f KB/s%n", throughput);
        updateHTML(windowSize, dropEnabled, throughput);

        socket.close();
    }

    // Write throughput result into throughput.html (pair 1, localhost)
    private static void updateHTML(int windowSize, boolean drop, double throughputKBs) {
        try {
            File   file    = new File(HTML_FILE);
            String content = Files.readString(file.toPath());

            String dropLabel = drop ? "drop" : "nodrop";
            String cellId    = "p1-w" + windowSize + "-" + dropLabel;

            String oldCell = "id=\"" + cellId + "\">-<";
            String newCell = "id=\"" + cellId + "\">" + String.format("%.2f", throughputKBs) + "<";

            if (content.contains(oldCell)) {
                content = content.replace(oldCell, newCell);
                content = content.replace(
                    "class=\"empty\" id=\"" + cellId + "\"",
                    "id=\"" + cellId + "\""
                );
                Files.writeString(file.toPath(), content);
                System.out.println("Updated " + HTML_FILE + " cell: " + cellId);
            } else {
                System.out.println("Cell already filled or not found: " + cellId);
            }
        } catch (IOException e) {
            System.out.println("Could not update HTML: " + e.getMessage());
        }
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