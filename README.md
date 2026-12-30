# Stream App for Windows

Stream App captures the default Windows playback device and prepares a private
audio stream for a future phone receiver on the same Wi-Fi network. It is a
Windows desktop app built with Tauri and Rust; the Android receiver is not
included in this phase.

Rust handles the audio, Opus encoding, and UDP transport. Tauri provides the
polished desktop UI through Windows WebView2 rather than shipping a full
Chromium runtime; WebView2 must be available on the PC.

## Start the desktop app

Install Node.js, Rust, and the Windows C++ build tools, then run:

```powershell
npm install
npm run tauri dev
```

Create a Windows installer with `npm run tauri build`.

## Audio and network behavior

- Windows shared-mode WASAPI captures the default playback output at 48 kHz.
  A short 5 ms polling interval keeps frame collection predictable without a
  constantly busy capture loop.
- Opus produces 20 ms stereo frames; the CPU-friendly encoder complexity is
  set to 5, and in-band FEC is enabled for modest packet loss.
- The Wi-Fi saver, balanced, and high-fidelity presets use 48, 96, and 160
  kbps respectively. A receiver heartbeat keeps a session active; when the
  heartbeat stops, capture ends and the sender waits without recording.
- The sender uses one UDP datagram per Opus frame to avoid TCP head-of-line
  stalls. UDP can lose packets, so the future receiver must use sequence and
  timestamp fields to detect loss and buffer/jitter correctly.
- Audio capture begins only after an authorized receiver connects. Network
  traffic and the session key are not encrypted in this first version; use a
  trusted local network.

The pairing protocol and binary packet layout are in [PROTOCOL.md](PROTOCOL.md).
