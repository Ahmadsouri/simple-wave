# Stream App LAN audio protocol

The PC sender listens for UDP control messages on port `45820` only while the
user has started a stream. Android broadcasts a metadata-only discovery request
on the local network every two seconds. Discovering a PC does not pair or start
audio; the user must tap **Connect** on the phone, and streaming remains off
until the user starts it on the PC.

```json
{"type":"discover","protocol":"airwave/2"}
{"type":"server","protocol":"airwave/2","name":"<PC name>","pairingVersion":1}
```

Receivers use `pairingVersion` to identify senders that predate the current
pairing field format and show an update warning rather than timing out.

## Pairing and session keys

The receiver creates an ephemeral P-256 ECDH key pair and a random client
nonce, then sends its uncompressed public point as lowercase hexadecimal. The
PC replies with its own ephemeral point and a random 128-bit session ID. Both
derive the same 256-bit key using HKDF-SHA256 over the ECDH secret, with the
session ID as salt and `airwave/2 audio and control` as context.
Control-message JSON field names use lower camel case on the wire.

```json
{"type":"pair","protocol":"airwave/2","clientPublicKey":"<130 hex chars>","clientNonce":"<32 hex chars>","tokenProof":"<optional HMAC-SHA256>"}
{"type":"paired","protocol":"airwave/2","serverPublicKey":"<130 hex chars>","sessionId":"<32 hex chars>","auth":"<HMAC-SHA256>","tokenAuth":"<optional HMAC-SHA256>"}
```

When the user scans or pastes the PC pairing URI, the receiver proves
possession of its 128-bit pairing token with HMAC-SHA256; the token itself is
never sent over UDP. That proof is carried in `tokenProof` on the pair request.
The PC's response includes `tokenAuth`, which authenticates the PC to that
receiver. Discovery pairing has no pre-shared identity, so it encrypts against
passive observers but does not authenticate the PC against an active
local-network attacker. Use discovery only on a trusted private network and
connect to the expected PC.

After pairing, `hello` messages keep the stream alive. All control payloads
after the pairing exchange are AES-GCM encrypted and authenticated using the
derived session key, inside this UDP JSON envelope:

```json
{"type":"secure","protocol":"airwave/2","controlNonce":"<24 hex chars>","ciphertext":"<hex AES-GCM ciphertext and tag>"}
```

The encrypted `welcome` contains codec settings and the session ID; it also
includes an HMAC-SHA256 proof. Only one receiver can stream at a time. Pairing
reservations expire after 20 seconds and a receiver heartbeat timeout stops
capture.

The URI remains `airwave://pair?host=<local-address>&port=45820&token=<token>`.
Keep it private like a password. The version 2 wire protocol is not compatible
with version 1; update the PC and Android apps together.

## Encrypted audio datagram

The header is 32 bytes. All integer fields are unsigned, big-endian. It is
authenticated as AES-GCM additional data. The encrypted Opus payload is
followed by its 16-byte authentication tag.

| Offset | Size | Meaning |
| --- | --- | --- |
| 0 | 4 | ASCII magic `AWV2` |
| 4 | 1 | Protocol version (`2`) |
| 5 | 1 | Header size (`32`) |
| 6 | 2 | Flags (currently `0`) |
| 8 | 16 | Opaque session ID |
| 24 | 4 | Sequence number, incremented per frame |
| 28 | 4 | Presentation timestamp in 48 kHz samples |
| 32 | variable | AES-256-GCM encrypted Opus frame and 16-byte tag |

The 96-bit GCM nonce is the first eight session-ID bytes followed by the
sequence number. Each session derives a new key and random session ID, so a
nonce is not reused under the same key. The receiver authenticates and decrypts
each datagram before passing its Opus payload to the decoder.

## Audio and latency behavior

Windows shared-mode WASAPI loopback captures the selected active render
endpoint at 48 kHz stereo float with shared-mode sample-rate conversion.
Opus produces 20 ms stereo frames with in-band FEC. UDP avoids TCP
head-of-line stalls. The Android receiver uses the sequence number and FEC to
recover a single lost frame, a three-frame bounded playback queue, and
low-latency `AudioTrack` output. It reports received/lost/FEC-recovered frames,
queue drops, output buffer capacity, and underruns. These are diagnostics, not
an end-to-end latency measurement; Wi-Fi, device audio hardware, and Bluetooth
can add delay.
