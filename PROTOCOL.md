# Stream App LAN audio protocol

The PC sender listens for UDP control messages on port `45820` while its user
has started a stream. The Android app broadcasts a `discover` request over the
local network every two seconds. The PC replies to the requesting address with
its name, but no key:

```json
{"type":"discover","protocol":"airwave/1"}
{"type":"server","protocol":"airwave/1","name":"<PC name>"}
```

The user taps a discovered PC in Android to explicitly request pairing. The PC
returns its current 128-bit session token only to that phone's UDP address:

```json
{"type":"pair","protocol":"airwave/1"}
{"type":"paired","protocol":"airwave/1","token":"<session key>"}
```

The receiver can still use the `airwave://pair` URI from the PC's QR code or
copy button. Keep that link private because its key is a bearer credential.

The receiver binds an ephemeral UDP port and sends the JSON hello below from
that same port. The PC replies to it and sends audio back to that port:

```json
{"type":"hello","protocol":"airwave/1","token":"<session key shown by the PC>"}
```

The receiver repeats `hello` every 2 seconds to keep the session alive. A
successful pair request reserves the receiver for 20 seconds; only that
address can activate its token during the reservation. The sender responds
with a JSON `welcome` containing the codec, sample rate,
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
FEC to recover one missing frame when a following packet arrives. Decoding and
blocking AudioTrack writes run on separate threads. A four-frame bounded queue
drops the oldest audio under sustained output backpressure instead of building
unbounded latency; losses beyond four frames reset the decoder rather than
playing a long catch-up sequence. AudioTrack requests Android's low-latency
mode and at least two frames of buffer, although Android devices may choose a
larger hardware buffer. Short Wi-Fi jitter may still cause gaps; adaptive
bitrate and loss feedback are deferred.

The session key and audio are not encrypted. A device on the same LAN can
observe or spoof UDP traffic, request a token while streaming is active, or
disrupt playback. Pair only on a trusted private network, do not share the QR
code or pairing URI, and stop the PC stream when not using it.
