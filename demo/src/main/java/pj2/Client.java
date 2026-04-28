package pj2;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/**
 * 
http://localhost:8080/Dice.png
http://localhost:8080/magic.png
http://localhost:8080/SU.png
 */
public class Client {

    private static final String PROXY_HOST  = "pi.cs.oswego.edu";
    private static final int    PROXY_PORT  = 8080;
    private static final int    WINDOW_SIZE = 64; // change to 1, 8, or 64 for testing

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
        Scanner scanner = new Scanner(System.in);
        System.out.print("Enter URL: ");
        String url = scanner.nextLine().trim();

        byte[] rrq = Packet.buildRRQ(url, WINDOW_SIZE);
        out.writeInt(rrq.length);
        out.write(rrq);
        out.flush();
        System.out.println("RRQ sent for: " + url);

        // Step 3: Receive DATA packets with cumulative ACKs
        List<byte[]> receivedBlocks = new ArrayList<>();
        int expectedBlock = 1;

        while (true) {
            int    pktLen = in.readInt();
            byte[] pktRaw = new byte[pktLen];
            in.readFully(pktRaw);

            Packet pkt = Packet.parse(pktRaw);

            if (pkt.opcode == Packet.ERROR) {
                System.out.println("Error from proxy: " + pkt.errorMsg);
                break;
            }

            if (pkt.opcode == Packet.DATA) {
                int blockNum = pkt.blockNumber;

                if (blockNum == expectedBlock) {
                    // In-order: accept and ACK
                    byte[] decrypted = cipher.encrypt(pkt.data);
                    receivedBlocks.add(decrypted);
                    System.out.println("Received block " + blockNum);
                    expectedBlock++;
                    sendACK(out, blockNum);

                } else if (blockNum < expectedBlock) {
                    // Already received — proxy retransmitted an old block
                    // ACK our current position so proxy knows where we are
                    System.out.println("Already have block " + blockNum
                        + " — re-ACKing " + (expectedBlock - 1) + " to catch proxy up");
                    sendACK(out, expectedBlock - 1);

                } else {
                    // Future block — gap exists, re-ACK last good block
                    System.out.println("Out of order block " + blockNum
                        + ", expected " + expectedBlock
                        + " — re-ACKing " + (expectedBlock - 1));
                    sendACK(out, expectedBlock - 1);
                }

                // Last block is smaller than BLOCK_SIZE — transfer complete
                if (blockNum == expectedBlock - 1 && pkt.data.length < Packet.BLOCK_SIZE) {
                    System.out.println("Last block received. Transfer complete.");
                    break;
                }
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