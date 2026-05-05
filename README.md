# TFTP-Proxy-XOR

> A TFTP-inspired proxy server with sliding-window delivery and XOR session encryption — written in Java.

---

## Overview

**TFTP-Proxy-XOR** is a custom file-transfer proxy that combines elements of the TFTP protocol (RFC 1350 / RFC 2347) with a TCP transport layer, a sliding-window congestion model, and lightweight per-session XOR encryption.

The client sends a URL to the proxy. The proxy fetches the file over HTTP (with in-memory caching), splits it into 512-byte blocks, encrypts each block with a session-derived XOR key, and streams the blocks back using a window-based ACK protocol. Throughput results are automatically written to a live HTML benchmarking table.

This project was built for a networking course to explore protocol design, reliability mechanisms, and the cost of packet loss across different window sizes.

---

## Architecture

```
  ┌──────────────────────────────────────────────────────────┐
  │                        CLIENT                            │
  │  Client.java                                             │
  │  - Handshake (random exchange → XOR key)                 │
  │  - Send RRQ (URL + window size)                          │
  │  - Receive window of DATA packets                        │
  │  - Decrypt blocks (XorCipher)                            │
  │  - Send one ACK per window                               │
  │  - Reassemble → save to /tmp/<filename>                  │
  └───────────────────────┬──────────────────────────────────┘
                          │  TCP :5050
  ┌───────────────────────▼──────────────────────────────────┐
  │                     PROXY SERVER                         │
  │  ProxyServer.java                                        │
  │  - Handshake (random exchange → XOR key)                 │
  │  - Parse RRQ → extract URL + window size                 │
  │  - Check in-memory cache (LRU, max 10 entries)           │
  │  - Fetch via HTTP if cache miss                          │
  │  - Split into 512-byte blocks                            │
  │  - Encrypt each block (XorCipher)                        │
  │  - Sliding window sender + RTO retransmit (1s)           │
  │  - Update Throughtput.html after transfer                │
  └───────────────────────┬──────────────────────────────────┘
                          │  HTTP
  ┌───────────────────────▼──────────────────────────────────┐
  │                    ORIGIN SERVER                         │
  │  e.g. http://localhost:8080 (serves test images)         │
  └──────────────────────────────────────────────────────────┘
```

---

## Project Structure

```
pj2/
├── ProxyServer.java      # Proxy server (listener, cache, window sender)
├── Client.java           # File-fetch client (RRQ, window receiver, ACK)
├── XorCipher.java        # Symmetric XOR cipher (session key from handshake)
├── Packet.java           # TFTP-style packet builder and parser
├── Throughtput.html      # Live throughput benchmarking table
├── *.class               # Pre-compiled class files
└── tmp/
    ├── Dice.png
    ├── magic.png
    └── SU.png            # Test images for transfers
```

---

## Protocol Flow

```
CLIENT                                            PROXY
  │                                                 │
  │── send myRandom (long) ───────────────────────▶│
  │◀─ recv theirRandom (long) ──────────────────────│
  │                                                 │
  │  Both derive: key = myRandom XOR theirRandom    │
  │                                                 │
  │── RRQ [URL, windowSize] ──────────────────────▶│
  │                                                 │  check cache
  │                                                 │  fetch HTTP if miss
  │                                                 │  split into blocks
  │                                                 │
  │   ┌─ repeat until all blocks sent ─────────┐   │
  │   │                                         │   │
  │◀──│─ DATA[1] (encrypted) ──────────────────│───│
  │◀──│─ DATA[2] (encrypted) ──────────────────│───│
  │◀──│─ DATA[N] (encrypted) ──────────────────│───│  (one window)
  │   │                                         │   │
  │───│─ ACK[highest contiguous block] ─────────│──▶│
  │   │                                         │   │
  │   │  if ACK >= windowEnd → advance window   │   │
  │   │  if ACK < windowStart → resend window   │   │
  │   │  if RTO (1s) expires → resend window    │   │
  │   └─────────────────────────────────────────┘   │
  │                                                 │
  │  Client reassembles blocks, saves to /tmp       │
  │  Both print SHA-256 for integrity check         │
  │                                                 │
  │                                           update HTML
```

---

## Packet Format

All packets are length-prefixed on the wire: `[4-byte int length][payload bytes]`.

The payload follows TFTP-style encoding (RFC 1350):

### RRQ — Read Request (client → proxy)

| Field        | Size      | Value                      |
|--------------|-----------|----------------------------|
| Opcode       | 2 bytes   | `0x0001`                   |
| Filename     | variable  | URL string (null-terminated) |
| Mode         | variable  | `"octet"` (null-terminated) |
| Option name  | variable  | `"windowsize"` (null-term) |
| Option value | variable  | e.g. `"64"` (null-terminated) |

### DATA (proxy → client)

| Field       | Size      | Value                        |
|-------------|-----------|------------------------------|
| Opcode      | 2 bytes   | `0x0003`                     |
| Block #     | 2 bytes   | Unsigned block sequence (1+) |
| Data        | ≤ 512 B   | XOR-encrypted file bytes     |

A block shorter than 512 bytes signals the final block.

### ACK (client → proxy)

| Field    | Size    | Value                              |
|----------|---------|------------------------------------|
| Opcode   | 2 bytes | `0x0004`                           |
| Block #  | 2 bytes | Highest contiguous block received  |

### ERROR (proxy → client)

| Field      | Size     | Value                      |
|------------|----------|----------------------------|
| Opcode     | 2 bytes  | `0x0005`                   |
| Error code | 2 bytes  | Error category             |
| Message    | variable | Human-readable (null-term) |

---

## XOR Cipher

Session encryption uses a symmetric XOR stream cipher with an ephemeral per-connection key.

### Key Derivation

```
client generates: myRandom   (random long)
proxy  generates: myRandom   (random long)

Both exchange their random values over the wire.

session key (8 bytes) = toLittleEndianBytes(clientRandom XOR proxyRandom)
```

Because XOR is commutative, both sides independently arrive at the same 8-byte key without ever transmitting the key itself.

### Encryption / Decryption

```java
result[i] = data[i] ^ key[i % 8]
```

XOR is its own inverse — the same `encrypt()` call is used for both directions.

> **Note:** This cipher provides obfuscation, not cryptographic security. For production use, replace with AES-GCM or ChaCha20-Poly1305.

---

## Features

- **TCP transport** — reliable connection, no UDP packet reordering surprises
- **TFTP-like protocol** — familiar RRQ/DATA/ACK/ERROR opcode structure
- **RFC 2347 window size option** — client negotiates window size in the RRQ
- **Sliding window sender** — configurable window (1, 8, or 64 blocks tested)
- **RTO retransmission** — 1-second timeout triggers whole-window resend
- **XOR session encryption** — ephemeral key per connection, symmetric
- **SHA-256 integrity check** — both proxy and client print the file hash
- **HTTP caching** — LRU cache (max 10 entries) avoids redundant fetches
- **Packet drop simulation** — `--drop` flag enables 1% random drop for testing
- **Live throughput table** — results written directly into `Throughtput.html`

---

## Prerequisites

| Requirement | Version  |
|-------------|----------|
| Java        | 17+      |
| `javac`     | 17+      |

Java 17 is required for `HexFormat` (used for SHA-256 hex output).

---

## Build

Pre-compiled `.class` files are included. To recompile from source:

```bash
# From the directory containing the pj2/ folder
javac pj2/*.java
```

---

## Running

### Start the Proxy Server

```bash
# Standard mode (no packet drop)
java pj2.ProxyServer

# With simulated 1% packet drop
java pj2.ProxyServer --drop

# With pair number (for multi-team throughput table)
java pj2.ProxyServer --pair=2

# Both flags
java pj2.ProxyServer --drop --pair=2
```

The proxy listens on **TCP port 5050** and handles one client at a time.

### Run the Client

```bash
java pj2.Client
```

When prompted, enter a URL:

```
Enter URL: http://localhost:8080/Dice.png
```

The file is saved to `/tmp/<filename>` and opened automatically if a desktop is available.

### Test Image Server (optional)

Serve the bundled test images from the `tmp/` folder using any static HTTP server:

```bash
# Python 3
cd pj2/tmp
python3 -m http.server 8080
```

Then use these URLs from the client:

```
http://localhost:8080/Dice.png
http://localhost:8080/magic.png
http://localhost:8080/SU.png
```

---

## Configuration

Edit these constants directly in the source files before compiling:

### `ProxyServer.java`

| Constant        | Default | Description                           |
|-----------------|---------|---------------------------------------|
| `PORT`          | `5050`  | TCP listening port                    |
| `TIMEOUT_MS`    | `1000`  | RTO in milliseconds                   |
| `MAX_CACHE`     | `10`    | Maximum cached URLs                   |

### `Client.java`

| Constant         | Default | Description                              |
|------------------|---------|------------------------------------------|
| `PROXY_HOST`     | `"localhost"` | Proxy hostname or IP               |
| `PROXY_PORT`     | `5050`  | Proxy TCP port                           |
| `WINDOW_SIZE`    | `64`    | Blocks per window (try 1, 8, or 64)      |
| `WINDOW_WAIT_MS` | `350`   | Per-window receive timeout (ms)          |

### `Packet.java`

| Constant     | Default | Description                    |
|--------------|---------|--------------------------------|
| `BLOCK_SIZE` | `512`   | Bytes per data block           |

---

## Throughput Benchmarking

After each successful transfer, `ProxyServer` automatically writes the measured throughput into `Throughtput.html` (note the intentional filename spelling — it matches the HTML cell IDs in the file).

### Cell ID Format

```
p{pairNumber}-w{windowSize}-{nodrop|drop}
```

**Examples:**

| Cell ID        | Meaning                                    |
|----------------|--------------------------------------------|
| `p1-w1-nodrop` | Pair 1, window size 1, no packet drop      |
| `p1-w8-drop`   | Pair 1, window size 8, 1% packet drop      |
| `p2-w64-nodrop`| Pair 2, window size 64, no packet drop     |

To populate a row, run the client three times (window sizes 1, 8, 64) and once more with `--drop` for each size.

---

## Integrity Verification

After every transfer, both sides print the SHA-256 hash of the file:

```
# Proxy output
Original file size: 48941 bytes
Original SHA-256: e3b0c44298fc1c149afb...

# Client output
File size: 48941 bytes
SHA-256: e3b0c44298fc1c149afb...
```

The hashes must match. A mismatch indicates decryption failure or data corruption.

---

## License

MIT License — see [LICENSE](LICENSE) for details.
