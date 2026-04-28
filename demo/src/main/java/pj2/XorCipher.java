package pj2;
public class XorCipher {

    private final byte[] key;

    // Constructor: takes two random numbers (exchanged during session handshake)
    // and XORs them together to produce the session key
    public XorCipher(long myRandom, long theirRandom) {
        long rawKey = myRandom ^ theirRandom;
        key = longToBytes(rawKey);
    }

    // Encrypt or decrypt data (XOR is symmetric, same operation both ways)
    public byte[] encrypt(byte[] data) {
        byte[] result = new byte[data.length];
        for (int i = 0; i < data.length; i++) {
            result[i] = (byte) (data[i] ^ key[i % key.length]);
        }
        return result;
    }

    // Return a copy of the key (for debugging or logging)
    public byte[] getKey() {
        return key.clone();
    }

    // Helper: convert long to 8 bytes
    private byte[] longToBytes(long value) {
        byte[] bytes = new byte[8];
        for (int i = 7; i >= 0; i--) {
            bytes[i] = (byte) (value & 0xFF);
            value >>= 8;
        }
        return bytes;
    }
}