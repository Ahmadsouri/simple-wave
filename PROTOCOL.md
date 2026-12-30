# Stream App LAN audio protocol

The PC sender listens for UDP control messages on port `45820`. Its **Copy
pairing link** button creates an `airwave://pair` URI with the PC's local
address and the current 128-bit session key. Paste the link in the Android
receiver; keep it private because its key is a bearer credential.

The receiver binds an ephemeral UDP port and sends the JSON hello below from
that same port. The PC replies to it and sends audio back to that port:

```json
{"type":"hello","protocol":"airwave/1","token":"<session key shown by the PC>"}
```

The receiver repeats `hello` every 2 seconds to keep the session alive. The
sender responds with a JSON `welcome` containing the codec, sample rate,
channel count, frame duration, selected bitrate, FEC settings, stream port, and
session identifier. Only one receiver is streamed to at a time.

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

The sender enables Opus in-band FEC. The Android app uses sequence numbers and
FEC to recover one missing frame when a following packet arrives. AudioTrack
requests Android's low-latency mode with room for at least three frames. There
is no extra app-level jitter buffer; variable Wi-Fi delay or heavy loss may
cause gaps. Adaptive bitrate and loss feedback are deferred.

The session key and audio are not encrypted. Use only on a trusted local
network, and do not share the pairing URI outside that network.
