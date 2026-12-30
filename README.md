# Stream App

Stream App sends audio from the default Windows playback device to the Android
receiver over local Wi-Fi. Rust handles Windows WASAPI capture, Opus encoding,
and UDP transport. A Kotlin app uses native Android audio and background
service APIs to receive and play the stream.

## Run the PC sender

Install Node.js, Rust, and the Windows C++ build tools, then run:

```powershell
npm install
npm run tauri dev
```

Create a Windows installer with `npm run tauri build`. Windows WebView2 must be
available on the PC.

The frameless desktop window has custom window controls and separate **Stream**
and **Connect a phone** tabs. Start streaming, then scan the pairing code from
the Connect tab with the Android app. The URI contains the local address and
current session key; treat it like a password. Copy/paste is also available.

## Build and install the Android receiver

The receiver uses Kotlin, a pure-Java Opus decoder, Android's low-latency
`AudioTrack`, audio focus, and a foreground media-playback service. Its
Google Play services QR scanner requests no camera permission and installs its
scanner module on demand; paste-link pairing remains available without it.
Android 10 (API 29) or later is required. Install JDK 17 and Android SDK API 35,
then run:

```powershell
cd android-app
.\gradlew.bat assembleDebug
```

The installable **debug APK** is at
`android-app\app\build\outputs\apk\debug\app-debug.apk`. To install via USB with
Android platform tools:

```powershell
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
```

The APK is signed with the Android debug key, not a production signing key.
Android requests notification permission on first connection; the ongoing
notification provides a disconnect action. A small wake lock keeps audio
processing active while the screen is off. Some vendors' battery policies can
still limit background work.

## Audio and network behavior

- Windows shared-mode WASAPI captures the default playback output at 48 kHz.
  A 5 ms polling interval avoids a constantly busy capture loop.
- Opus produces 20 ms stereo frames; encoder complexity is set to 5 and
  in-band FEC is enabled. The Wi-Fi saver, balanced, and high-fidelity presets
  use 48, 96, and 160 kbps.
- One UDP datagram per Opus frame avoids TCP head-of-line stalls. UDP can lose
  packets; the receiver uses sequence numbers and FEC but does not add a larger
  jitter queue.
- Audio capture begins only after an authorized receiver connects. When its
  heartbeat stops, capture ends and the sender waits without recording.
- The Android player requests low-latency output and sizes AudioTrack for at
  least three Opus frames. No end-to-end latency measurement is claimed: that
  requires a physical phone and PC on the same network. Wi-Fi, device audio
  routing, and Bluetooth add delay; zero latency is not possible.
- Neither the session key nor audio is encrypted. Use only on a trusted local
  network. The pairing URI contains the key.

The pairing protocol and binary packet layout are in [PROTOCOL.md](PROTOCOL.md).
Bundled dependency notices are in [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
