# Simple Wave

Simple Wave sends audio from a selected Windows playback device to the Android
receiver over local Wi-Fi. Rust handles Windows WASAPI loopback capture, Opus
encoding, and UDP transport. A Kotlin app uses native Android audio and
background service APIs to receive and play the stream.

## Run the PC sender

Install Node.js, Rust, and the Windows C++ build tools, then run:

```powershell
npm install
npm run tauri dev
```

Create a Windows installer with `npm run tauri build`. Windows WebView2 must be
available on the PC.

The frameless desktop window has custom window controls and separate **Audio**
and **Connect phone** tabs. Select the Windows render output whose sound you
want to send (including a virtual output, when present), then start streaming.
The Android app discovers the PC on the local network; tap **Connect** there.
Scanning the PC's QR code or pasting its pairing link remain fallbacks. The URI
contains the local address and current session key; treat it like a password.
Closing the PC window while a stream is active hides it to the system tray;
the tray menu can reopen the window, stop streaming, or explicitly exit. Closing
when idle exits normally.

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

## In-app updates

The update buttons include a **debug-only offline simulation of the online
updater** to exercise its available-update Yes/No prompt without contacting a
server. Accepting the simulation never downloads or installs anything. Release
builds with no configured online feed report that updates are not configured.

Android can use a manifest URL supplied at build time through the Gradle
property `simpleWaveUpdateManifestUrl` or the environment variable
`SIMPLE_WAVE_UPDATE_MANIFEST_URL`. It must be HTTPS and return JSON with
`packageName`, a higher `versionCode`, `versionName`, an HTTPS `downloadUrl`,
and the APK's lowercase-or-uppercase SHA-256 hex digest in `sha256`. Android's
package installer still verifies the app signing certificate and asks the user
to approve installation; the app does not bypass that prompt. Production APKs
must be signed with the same release key as the installed app.

Windows update delivery is deliberately disabled until a real HTTPS feed and
Tauri updater signing configuration are provisioned. A production setup needs
the private signing key kept outside the repository/build artifacts, its
matching public verification key in the app configuration, signed update
packages/manifests hosted at the configured HTTPS endpoint, and a release
process that builds and signs each update. No public endpoint or signing key
is included here.

## Audio and network behavior

- Windows shared-mode WASAPI loopback captures the selected render endpoint at
  48 kHz stereo float, with shared-mode sample-rate conversion enabled. The UI
  reports the actual source, packet rate, peak and RMS levels. A silent
  diagnostic indicates the selected endpoint is not producing audio.
- Opus produces 20 ms stereo frames; encoder complexity is set to 8 and
  in-band FEC is enabled. The Wi-Fi saver, balanced, and high-fidelity presets
  use 48, 96, and 160 kbps.
- One UDP datagram per Opus frame avoids TCP head-of-line stalls. UDP can lose
  packets; the receiver uses sequence numbers, one-frame FEC, and a three-frame
  bounded queue. It drops oldest audio rather than accumulating playback delay.
- Audio capture begins only after an authorized receiver connects. When its
  heartbeat stops, capture ends and the sender waits without recording.
- Android requests low-latency AudioTrack output with at least two frames of
  buffering and a low-latency Wi-Fi lock while connected. The receiver reports
  packet loss, FEC recovery, queue drops, output buffer capacity, and underruns.
  Hardware, Wi-Fi jitter, device audio routing, and Bluetooth can add delay;
  zero latency is not possible. No end-to-end measurement is claimed without a
  physical phone and PC on the same network.
- Discovery exposes the PC name only; tapping **Connect** creates a one-time
  encrypted session. The PC allows one receiver at a time. Audio uses
  AES-256-GCM; control uses encrypted, authenticated messages. Scanned pairing
  authenticates the PC using the token without sending the token over UDP.
  Discovery pairing does not authenticate the PC against an active attacker
  on the LAN, so use it only on a trusted private network.

The pairing protocol and binary packet layout are in [PROTOCOL.md](PROTOCOL.md).
Bundled dependency notices are in [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
