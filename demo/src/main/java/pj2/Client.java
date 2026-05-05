package pj2;

import java.awt.Desktop;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/**
 * 
http://localhost:8080/Dice.png
http://localhost:8080/magic.png
http://localhost:8080/Su.png
 */
public class Client {

    private static final String PROXY_HOST  = "localhost";
    private static final int    PROXY_PORT  = 5050;
    private static final int    WINDOW_SIZE = 64; // change to 1, 8, or 64
    private static final int    WINDOW_WAIT_MS = 350; // wait briefly for the rest of a window

    public static void main(String[] args) throws Exception {
        Socket socket = new Socket(PROXY_HOST, PROXY_PORT);
        System.out.println("Connected to proxy.");

        DataInputStream  in  = new DataInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());

        // Step 1: Handshake
        long myRandom    = new Random().nextLong();
        out.writeLong(myRandom);
        long theirRandom = in.readLong();
        out.flush();

        XorCipher cipher = new XorCipher(myRandom, theirRandom);
        System.out.println("Handshake complete. Session key established.");

        // Step 2: Send RRQ
        String url;
        try (Scanner scanner = new Scanner(System.in)) {
            System.out.print("Enter URL: ");
            url = scanner.nextLine().trim();
        }

        byte[] rrq = Packet.buildRRQ(url, WINDOW_SIZE);
        out.writeInt(rrq.length);
        out.write(rrq);
        out.flush();
        System.out.println("RRQ sent for: " + url);

        // Step 3: Receive one full window, then send one ACK.
        // ACK meaning: highest contiguous block we have.
        List<byte[]> receivedBlocks = new ArrayList<>();
        int expectedBlock = 1;
        socket.setSoTimeout(WINDOW_WAIT_MS);

        while (true) {
            int windowStart = expectedBlock;
            int receivedInWindow = 0;
            boolean sawLastBlock = false;
            int finalBlockNumber = -1;

            // Read packets for this window until:
            // - full window received, or
            // - timeout (likely missing packet), or
            // - we detect final short block
            while (receivedInWindow < WINDOW_SIZE && !sawLastBlock) {
                try {
                    int pktLen = in.readInt();
                    byte[] pktRaw = new byte[pktLen];
                    in.readFully(pktRaw);
                    Packet pkt = Packet.parse(pktRaw);

                    if (pkt.opcode == Packet.ERROR) {
                        System.out.println("Error from proxy: " + pkt.errorMsg);
                        expectedBlock = -1;
                        break;
                    }
                    if (pkt.opcode != Packet.DATA) {
                        continue;
                    }

                    int blockNum = pkt.blockNumber;
                    if (blockNum == expectedBlock) {
                        byte[] decrypted = cipher.encrypt(pkt.data);
                        receivedBlocks.add(decrypted);
                        expectedBlock++;
                        receivedInWindow++;
                        System.out.println("Received block " + blockNum);

                        if (pkt.data.length < Packet.BLOCK_SIZE) {
                            sawLastBlock = true;
                            finalBlockNumber = blockNum;
                        }
                    } else if (blockNum < expectedBlock) {
                        // Duplicate block from retransmission. Ignore it.
                        System.out.println("Duplicate block " + blockNum + " ignored.");
                    } else {
                        // Future block means a gap exists. Ignore this out-of-order block.
                        System.out.println("Out-of-order block " + blockNum + " ignored. Expected " + expectedBlock);
                    }
                } catch (SocketTimeoutException e) {
                    // End of this send burst.
                    break;
                }
            }

            if (expectedBlock == -1) break;

            int ackBlock = expectedBlock - 1;
            sendACK(out, ackBlock);
            System.out.println("Sent window ACK: " + ackBlock + " (window started at " + windowStart + ")");

            if (sawLastBlock && ackBlock == finalBlockNumber) {
                System.out.println("Last partial window confirmed. Transfer complete.");
                break;
            }
        }

        // Step 4: Reassemble and save to /tmp
        if (!receivedBlocks.isEmpty()) {
            String filename = url.substring(url.lastIndexOf('/') + 1);
            if (filename.isEmpty()) filename = "downloaded_file";

            Path outputPath = Path.of("/tmp/" + filename);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            for (byte[] block : receivedBlocks) {
                baos.write(block);
            }
            Files.createDirectories(outputPath.getParent());
            Files.write(outputPath, baos.toByteArray());
            byte[] fileBytes = baos.toByteArray();
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(fileBytes);
            String hashHex = HexFormat.of().formatHex(hash);
            System.out.println("File size: " + fileBytes.length + " bytes");
            System.out.println("SHA-256: " + hashHex);
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().open(outputPath.toFile());
                System.out.println("Opening file: " + outputPath);
            } else {
                System.out.println("Cannot open file automatically. View it at: " + outputPath);
            }
            System.out.println("File saved to: " + outputPath);
        }

        socket.close();
    }

    private static void sendACK(DataOutputStream out, int blockNumber) throws IOException {
        byte[] ack = Packet.buildACK(blockNumber);
        out.writeInt(ack.length);
        out.write(ack);
        out.flush();
    }
}