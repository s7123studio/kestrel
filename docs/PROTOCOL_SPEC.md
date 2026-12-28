# Kestrel Host ↔ Guest Wire Protocol (`KST1`)

All communication between Android `kestrel-hostd` and Debian 13 `kestrel-guestd` flows over a single persistent multiplexed connection:

- **Tier 1 (AVF)**: `AF_VSOCK` (Host CID `2` ↔ Guest dynamic CID)
- **Tier 2 & Tier 3**: Unix Domain Socket (`/run/kestrel/host.sock`)
- **Dev / Integration Testing**: Loopback TCP (`127.0.0.1:47291`)

## Frame Header (16 Bytes, Big-Endian)

| Offset | Size | Field | Description |
| :--- | :--- | :--- | :--- |
| `0` | 4 | `magic` | ASCII `KST1` (`0x4B 0x53 0x54 0x31`) |
| `4` | 1 | `version` | Protocol version (`1`) |
| `5` | 1 | `channel` | Logical channel ID (`1..8`) |
| `6` | 2 | `flags` | Bitmask (`OPEN_STREAM`, `CLOSE_STREAM`, `ACK`, `COMPRESSED`, `PRIORITY`) |
| `8` | 4 | `stream_id` | Odd IDs initiated by Host, even IDs initiated by Guest |
| `12` | 4 | `payload_len` | Payload length in bytes (max 16 MiB) |

## Logical Channels

1. `Control (1)` — Protobuf `ControlEnvelope` (Handshake, Ping/Pong, SystemMetrics, Mode switch, Wakelock, Perf profile, OpenHostUri, Port rules, Display geometry).
2. `Pty (2)` — Interactive 120Hz terminal I/O and `SIGWINCH` resize events.
3. `Clipboard (3)` — Bidirectional UTF-8 text & image sync with `generation_id` + SHA-256 anti-loop guard.
4. `Audio (4)` — Low-latency PipeWire → Android AAudio PCM/Opus ring stream.
5. `PortForward (5)` — Dynamic TCP/UDP socket tunnel frames.
6. `FilesystemSaf (6)` — `SafRequest`/`SafResponse` powering Android `DocumentsProvider`.
7. `UsbIp (7)` — Encapsulated USB/IP URBs and userspace serial PTY data.
8. `DisplayControl (8)` — Framebuffer damage notifications and evdev input events.
