package pj2;
import java.nio.ByteBuffer;

/**
 * TFTP-style packet (RFC 1350 + RFC 2347 options extension).
 *
 * Packet layout:
 *   [2 bytes opcode] [payload depending on type]
 *
 * RRQ   (opcode 1): [2:opcode][filename\0][mode\0][option\0][value\0]...
 * DATA  (opcode 3): [2:opcode][2:block#][data bytes]
 * ACK   (opcode 4): [2:opcode][2:block#]
 * ERROR (opcode 5): [2:opcode][2:errorCode][message\0]
 */
public class Packet {

    // Opcodes
    public static final short RRQ   = 1;
    public static final short DATA  = 3;
    public static final short ACK   = 4;
    public static final short ERROR = 5;

    // Fixed sizes
    public static final int BLOCK_SIZE = 512; // bytes per data packet

    // Fields
    public short opcode;
    public int   blockNumber; // used by DATA and ACK
    public byte[] data;       // used by DATA
    public String filename;   // used by RRQ
    public int windowSize;    // used by RRQ (RFC 2347 option)
    public String errorMsg;   // used by ERROR

    // Build a RRQ packet (client -> proxy: "I want this file/URL")
    public static byte[] buildRRQ(String filename, int windowSize) {
        // Format: opcode(2) + filename + \0 + "octet" + \0 + "windowsize" + \0 + value + \0
        String mode = "octet";
        String optName = "windowsize";
        String optVal = String.valueOf(windowSize);

        ByteBuffer buf = ByteBuffer.allocate(
            2 + filename.length() + 1 + mode.length() + 1 +
            optName.length() + 1 + optVal.length() + 1
        );
        buf.putShort(RRQ);
        buf.put(filename.getBytes());   buf.put((byte) 0);
        buf.put(mode.getBytes());       buf.put((byte) 0);
        buf.put(optName.getBytes());    buf.put((byte) 0);
        buf.put(optVal.getBytes());     buf.put((byte) 0);
        return buf.array();
    }

    // Build a DATA packet (proxy -> client: one block of file data)
    public static byte[] buildData(int blockNumber, byte[] data) {
        // Format: opcode(2) + blockNumber(2) + data
        ByteBuffer buf = ByteBuffer.allocate(2 + 2 + data.length);
        buf.putShort(DATA);
        buf.putShort((short) blockNumber);
        buf.put(data);
        return buf.array();
    }

    // Build an ACK packet (client -> proxy: "I got block N")
    public static byte[] buildACK(int blockNumber) {
        // Format: opcode(2) + blockNumber(2)
        ByteBuffer buf = ByteBuffer.allocate(4);
        buf.putShort(ACK);
        buf.putShort((short) blockNumber);
        return buf.array();
    }

    // Build an ERROR packet
    public static byte[] buildError(short errorCode, String message) {
        // Format: opcode(2) + errorCode(2) + message + \0
        ByteBuffer buf = ByteBuffer.allocate(2 + 2 + message.length() + 1);
        buf.putShort(ERROR);
        buf.putShort(errorCode);
        buf.put(message.getBytes());
        buf.put((byte) 0);
        return buf.array();
    }

    // Parse raw bytes into a Packet object
    public static Packet parse(byte[] raw) {
        Packet p = new Packet();
        ByteBuffer buf = ByteBuffer.wrap(raw);
        p.opcode = buf.getShort();

        if (p.opcode == RRQ) {
            // Read null-terminated strings: filename, mode, then option pairs
            String[] parts = splitNullTerminated(raw, 2);
            p.filename = parts[0];
            // parts[1] = mode (we only support octet, so we skip it)
            // parts[2] = option name, parts[3] = option value
            if (parts.length >= 4 && parts[2].equalsIgnoreCase("windowsize")) {
                p.windowSize = Integer.parseInt(parts[3]);
            } else {
                p.windowSize = 1; // default
            }

        } else if (p.opcode == DATA) {
            p.blockNumber = buf.getShort() & 0xFFFF; // unsigned
            p.data = new byte[buf.remaining()];
            buf.get(p.data);

        } else if (p.opcode == ACK) {
            p.blockNumber = buf.getShort() & 0xFFFF;

        } else if (p.opcode == ERROR) {
            buf.getShort(); // skip error code
            byte[] rest = new byte[buf.remaining()];
            buf.get(rest);
            p.errorMsg = new String(rest).replace("\0", "");
        }

        return p;
    }


    // Helper: split null-terminated strings from a byte array
    // starting at offset
    private static String[] splitNullTerminated(byte[] raw, int offset) {
        String str = new String(raw, offset, raw.length - offset);
        // Split on null byte, drop trailing empty entry
        String[] parts = str.split("\0", -1);
        return parts;
    }
}