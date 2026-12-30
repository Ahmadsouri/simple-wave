# Airwave LAN audio protocol

The PC sender listens for UDP control messages on port `45820`. A receiver sends
the JSON hello below from the UDP port on which it wants to receive audio:

```json
{"type":"hello","protocol":"airwave/1","token":"<session key shown by the PC>"}
```

The receiver must repeat `hello` every 2 seconds to keep the session alive.
The sender responds with a JSON `welcome` containing the codec, sample rate,
channel count, frame duration, selected bitrate, FEC settings, stream port, and
session identifier. A receiver may instead send a `ping` with the same protocol
and token. Audio then arrives from that same PC address and port as one Opus
frame per UDP datagram. Only one receiver is streamed to at a time.

```json
{"type":"welcome","protocol":"airwave/1","codec":"opus","sampleRate":48000,"channels":2,"frameDurationMs":20,"bitrateBps":96000,"fec":true,"packetLossTargetPercent":5,"streamPort":45820,"sessionId":"<hex session id>"}
```

## Audio datagram

All integer fields in the header are unsigned, big-endian, and the header is 32
bytes. The Opus payload follows immediately after the header.

| Offset | Size | Meaning |
| --- | --- | --- |
| 0 | 4 | ASCII magic `AWV1` |
| 4 | 1 | Protocol version (`1`) |
| 5 | 1 | Header size (`32`) |
| 6 | 2 | Flags (currently `0`) |
| 8 | 16 | Opaque session ID bytes |
| 24 | 4 | Sequence number, incremented per frame |
| 28 | 4 | Presentation timestamp in 48 kHz samples |
| 32 | variable | One Opus frame, 20 ms, stereo, 48 kHz |

The sender enables Opus in-band FEC. Choose the lower bitrate preset on
congested Wi-Fi. Adaptive bitrate and loss feedback are deferred until a
receiver exists to measure and report network conditions.
