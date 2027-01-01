package com.streamapp.receiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.net.wifi.WifiManager
import org.concentus.OpusDecoder
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

class AudioStreamService : Service() {
    interface Listener {
        fun onStatus(state: String, message: String?)
    }

    inner class LocalBinder : Binder() {
        val service: AudioStreamService get() = this@AudioStreamService
    }

    @Volatile var listener: Listener? = null
    @Volatile var currentStatus: String = STATE_DISCONNECTED
        private set
    @Volatile var currentMessage: String? = null
        private set
    @Volatile var currentVolume: Float = DEFAULT_VOLUME
        private set

    private val binder = LocalBinder()
    private val worker = Executors.newSingleThreadExecutor()
    private val playbackQueue = ArrayBlockingQueue<ShortArray>(PLAYBACK_QUEUE_CAPACITY)
    private val running = AtomicBoolean(false)
    private val playbackRunning = AtomicBoolean(false)
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var playbackThread: Thread? = null
    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var wifiLock: WifiManager.WifiLock? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    @Volatile private var hasAudioFocus = false
    @Volatile private var mutedByFocus = false

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                stopStreaming()
                stopSelf()
            }
            ACTION_CONNECT -> {
                val host = intent.getStringExtra(EXTRA_HOST)
                val token = intent.getStringExtra(EXTRA_TOKEN)
                if (host.isNullOrBlank() || token.isNullOrBlank()) {
                    publish(STATE_ERROR, "Pairing details are missing.")
                    stopSelf()
                } else if (running.compareAndSet(false, true)) {
                    startAsForeground()
                    acquireWakeLock()
                    publish(STATE_CONNECTING, null)
                    worker.execute { receive(host, token) }
                }
            }
            ACTION_DISCOVER_CONNECT -> {
                val host = intent.getStringExtra(EXTRA_HOST)
                if (host.isNullOrBlank()) {
                    publish(STATE_ERROR, "Choose a discovered PC on your Wi-Fi.")
                    stopSelf()
                } else if (running.compareAndSet(false, true)) {
                    startAsForeground()
                    acquireWakeLock()
                    publish(STATE_CONNECTING, null)
                    worker.execute { receive(host, null) }
                }
            }
        }
        return START_NOT_STICKY
    }

    fun setVolume(volume: Float) {
        currentVolume = volume.coerceIn(0f, 1f)
        track?.setVolume(if (mutedByFocus) currentVolume * 0.2f else currentVolume)
    }

    private fun receive(host: String, token: String?) {
        var retryAttempt = 0
        var connectedOnce = false
        try {
            while (running.get()) {
                try {
                    receiveAttempt(host, token, connectedOnce) { connectedOnce = true }
                    break
                } catch (error: Exception) {
                    if (!running.get()) break
                    if (!isRetryableDisconnect(error, connectedOnce)) {
                        publish(STATE_ERROR, error.message ?: "Audio connection failed.")
                        break
                    }

                    retryAttempt++
                    val delayMs = reconnectDelayMs(retryAttempt)
                    publish(STATE_RECONNECTING, "Connection lost. Retrying in ${delayMs / 1000}s…")
                    try {
                        Thread.sleep(delayMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        running.set(false)
                    }
                }
            }
        } finally {
            running.set(false)
            socket?.close()
            socket = null
            releasePlayer(null)
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (currentStatus != STATE_ERROR) publish(STATE_DISCONNECTED, null)
            stopSelf()
        }
    }

    private fun receiveAttempt(
        host: String,
        token: String?,
        reconnecting: Boolean,
        onConnected: () -> Unit
    ) {
        var decoder: OpusDecoder? = null
        try {
            val peer = InetAddress.getByName(host)
            if (!peer.isSiteLocalAddress && !peer.isLinkLocalAddress) {
                throw IllegalArgumentException("Use a PC address on your local Wi-Fi network.")
            }
            val udp = DatagramSocket(null).apply {
                reuseAddress = false
                soTimeout = SOCKET_POLL_MS
                receiveBufferSize = RECEIVE_BUFFER_BYTES
                bind(InetSocketAddress(0))
            }
            socket = udp
            val clientPairing = AirwaveCrypto.createClientPairing()
            val tokenProof = token?.let {
                AirwaveCrypto.tokenPairProof(it, clientPairing.publicKey, clientPairing.nonce)
            }
            var lastHandshake = 0L
            var streamId: ByteArray? = null
            var streamIdHex: String? = null
            var streamKey: ByteArray? = null
            var expectedSequence: Long? = null
            val output = ShortArray(FRAME_SAMPLES * CHANNELS)
            val packetBytes = ByteArray(MAX_DATAGRAM_BYTES)
            val packet = DatagramPacket(packetBytes, packetBytes.size)
            val handshakeStarted = System.currentTimeMillis()
            var lastControlResponse = 0L
            var lastStatsAt = handshakeStarted
            var receivedFrames = 0L
            var lostFrames = 0L
            var recoveredFrames = 0L
            var queueDrops = 0L
            var invalidFrames = 0L

            while (running.get()) {
                val now = System.currentTimeMillis()
                if (decoder == null && now - handshakeStarted > HANDSHAKE_TIMEOUT_MS) {
                    val message =
                        "No valid response from $host:$CONTROL_PORT. Update Simple Wave on that PC and keep streaming active. In Windows Firewall, allow Simple Wave for UDP $CONTROL_PORT on this Wi-Fi/local network only; do not disable the firewall. If that PC has multiple networks or a VPN, select it from Nearby PCs instead of using an old QR link."
                    if (reconnecting) throw SocketTimeoutException(message)
                    throw IllegalStateException(message)
                }
                if (decoder != null && now - lastControlResponse > SERVER_TIMEOUT_MS) {
                    throw SocketTimeoutException("The PC stopped responding.")
                }
                if (now - lastHandshake >= HELLO_INTERVAL_MS) {
                    val control = if (streamKey == null) {
                        val pair = JSONObject()
                            .put("type", "pair")
                            .put("protocol", PROTOCOL)
                            .put("clientPublicKey", clientPairing.publicKey)
                            .put("clientNonce", clientPairing.nonce)
                        if (tokenProof != null) pair.put("tokenProof", tokenProof)
                        pair
                    } else {
                        val activeSessionId = streamIdHex ?: continue
                        JSONObject()
                            .put("type", "hello")
                            .put("protocol", PROTOCOL)
                            .put("sessionId", activeSessionId)
                            .put("auth", AirwaveCrypto.controlAuth(streamKey!!, "hello", activeSessionId))
                    }
                    val plaintext = control.toString().toByteArray(StandardCharsets.UTF_8)
                    val bytes = if (streamKey == null) {
                        plaintext
                    } else {
                        val encrypted = AirwaveCrypto.encryptControlMessage(streamKey!!, plaintext)
                        JSONObject()
                            .put("type", "secure")
                            .put("protocol", PROTOCOL)
                            .put("controlNonce", encrypted.nonce)
                            .put("ciphertext", encrypted.ciphertext)
                            .toString()
                            .toByteArray(StandardCharsets.UTF_8)
                    }
                    udp.send(DatagramPacket(bytes, bytes.size, peer, CONTROL_PORT))
                    lastHandshake = now
                }

                packet.length = packetBytes.size
                try {
                    udp.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (!packet.address.equals(peer) || packet.port != CONTROL_PORT) continue

                val length = packet.length
                if (length >= 2 && packetBytes[0] == '{'.code.toByte()) {
                    var welcome = runCatching {
                        JSONObject(String(packetBytes, 0, length, StandardCharsets.UTF_8))
                    }.getOrNull() ?: continue
                    if (welcome.optString("protocol") != PROTOCOL) continue
                    if (welcome.optString("type") == "secure") {
                        val key = streamKey ?: continue
                        val plaintext = runCatching {
                            AirwaveCrypto.decryptControlMessage(
                                key,
                                welcome.optString("controlNonce"),
                                welcome.optString("ciphertext")
                            )
                        }.getOrNull() ?: continue
                        welcome = runCatching {
                            JSONObject(String(plaintext, StandardCharsets.UTF_8))
                        }.getOrNull() ?: continue
                    }
                    when (welcome.optString("type")) {
                        "error" -> throw IllegalStateException(
                            when (welcome.optString("reason")) {
                                "busy" -> "This PC is already connected to another phone."
                                "unauthorized" -> "The pairing link is invalid or expired."
                                "invalid_pairing" -> "The PC rejected the pairing details. Restart the PC stream and scan its current QR code."
                                else -> "The PC rejected the pairing request."
                            }
                        )
                        "paired" -> {
                            val serverPublicKey = welcome.optString("serverPublicKey")
                            val receivedSessionId = welcome.optString("sessionId")
                            if (!serverPublicKey.matches(Regex("[0-9a-fA-F]{130}")) ||
                                !receivedSessionId.matches(Regex("[0-9a-fA-F]{32}"))
                            ) {
                                throw IllegalStateException(
                                    "The PC sent invalid pairing details. Restart its stream and scan the current QR code."
                                )
                            }
                            val key = AirwaveCrypto.deriveStreamKey(
                                clientPairing.keyPair.private,
                                serverPublicKey,
                                receivedSessionId
                            )
                            val responseAuth = AirwaveCrypto.pairingResponseAuth(
                                key,
                                receivedSessionId,
                                clientPairing.nonce,
                                serverPublicKey
                            )
                            if (!MessageDigest.isEqual(
                                    responseAuth.toByteArray(StandardCharsets.US_ASCII),
                                    welcome.optString("auth").toByteArray(StandardCharsets.US_ASCII)
                                )
                            ) {
                                throw IllegalStateException(
                                    "The PC pairing response could not be verified. Restart its stream and reconnect."
                                )
                            }
                            if (token != null) {
                                val tokenAuth = AirwaveCrypto.tokenPairingResponseAuth(
                                    token,
                                    receivedSessionId,
                                    clientPairing.nonce,
                                    serverPublicKey
                                )
                                if (!MessageDigest.isEqual(
                                        tokenAuth.toByteArray(StandardCharsets.US_ASCII),
                                        welcome.optString("tokenAuth")
                                            .toByteArray(StandardCharsets.US_ASCII)
                                    )
                                ) {
                                    throw IllegalStateException(
                                        "The pairing code is invalid or expired. Restart the PC stream and scan its current QR code."
                                    )
                                }
                            }
                            streamKey = key
                            streamIdHex = receivedSessionId.lowercase()
                            streamId = decodeHex(receivedSessionId)
                            lastControlResponse = System.currentTimeMillis()
                            lastHandshake = 0L
                            continue
                        }
                    }
                    if (welcome.optString("type") != "welcome" ||
                        welcome.optString("protocol") != PROTOCOL ||
                        welcome.optString("codec") != "opus" ||
                        welcome.optInt("sampleRate") != SAMPLE_RATE ||
                        welcome.optInt("channels") != CHANNELS ||
                        welcome.optInt("frameDurationMs") != FRAME_DURATION_MS ||
                        welcome.optInt("streamPort") != CONTROL_PORT
                    ) {
                        throw IllegalStateException("The PC sent an unsupported audio stream format.")
                    }
                    val sessionHex = welcome.optString("sessionId")
                    val key = streamKey ?: continue
                    val activeSessionId = streamIdHex ?: continue
                    if (!sessionHex.matches(Regex("[0-9a-fA-F]{32}")) ||
                        !sessionHex.equals(activeSessionId, ignoreCase = true) ||
                        !AirwaveCrypto.verifyControlAuth(
                            key,
                            "welcome",
                            activeSessionId,
                            welcome.optString("auth")
                        )
                    ) {
                        throw IllegalStateException("The PC sent an invalid stream session.")
                    }
                    lastControlResponse = System.currentTimeMillis()
                    if (decoder == null) {
                        requestAudioFocus()
                        decoder = OpusDecoder(SAMPLE_RATE, CHANNELS)
                        openAudioTrack()
                        publish(STATE_CONNECTED, "Securely connected · encrypted audio")
                        onConnected()
                    }
                    continue
                }

                val key = streamKey ?: continue
                if (decoder == null) continue
                val frame = AirwaveProtocol.parseAudioPacket(packetBytes, length, streamId) ?: continue
                val opusPacket = runCatching { AirwaveCrypto.decryptAudioPacket(key, frame) }
                    .getOrNull()
                if (opusPacket == null) {
                    invalidFrames++
                    continue
                }
                val sequence = frame.sequence
                val missing = expectedSequence?.let { (sequence - it) and 0xffffffffL } ?: 0L
                if (missing > 0x7fffffffL) continue
                receivedFrames++
                lostFrames += missing
                if (missing > MAX_RECOVERABLE_GAP) {
                    playbackQueue.clear()
                    decoder.resetState()
                    expectedSequence = sequence
                }

                if (missing == 1L) {
                    val recoveredSamples = decoder.decode(
                        opusPacket, 0, opusPacket.size, output, 0, FRAME_SAMPLES, true
                    )
                    if (enqueuePcm(output, recoveredSamples * CHANNELS)) queueDrops++
                    recoveredFrames++
                }
                val sampleCount = decoder.decode(
                    opusPacket, 0, opusPacket.size, output, 0, FRAME_SAMPLES, false
                )
                if (enqueuePcm(output, sampleCount * CHANNELS)) queueDrops++
                expectedSequence = (sequence + 1) and 0xffffffffL

                if (now - lastStatsAt >= STATS_INTERVAL_MS) {
                    val trackStats = track
                    val bufferMs = trackStats?.bufferSizeInFrames
                        ?.times(1000)
                        ?.div(SAMPLE_RATE)
                        ?: 0
                    val underruns = trackStats?.underrunCount ?: 0
                    publish(
                        STATE_CONNECTED,
                        "Rx $receivedFrames · lost $lostFrames · FEC $recoveredFrames · " +
                            "queue drops $queueDrops · output buffer cap ${bufferMs}ms · " +
                            "underruns $underruns · invalid $invalidFrames",
                        updateNotification = false
                    )
                    lastStatsAt = now
                }
            }
        } finally {
            socket?.close()
            socket = null
            releasePlayer(decoder)
        }
    }

    private fun openAudioTrack() {
        val minBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBytes <= 0) throw IllegalStateException("This phone does not support 48 kHz stereo playback.")
        val bufferBytes = maxOf(minBytes, FRAME_SAMPLES * CHANNELS * PCM_BYTES * 2)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(audioAttributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
            audioTrack.release()
            throw IllegalStateException("Could not open the phone audio output.")
        }
        audioTrack.setVolume(currentVolume)
        audioTrack.play()
        track = audioTrack
        playbackRunning.set(true)
        playbackThread = Thread({ playbackLoop(audioTrack) }, "stream-app-audio-output").apply {
        isDaemon = true
        start()
        }
    }

    private fun enqueuePcm(samples: ShortArray, count: Int): Boolean {
        if (count <= 0) return false
        val frame = if (count == samples.size) samples.copyOf() else samples.copyOf(count)
        if (!playbackQueue.offer(frame)) {
            playbackQueue.poll()
            playbackQueue.offer(frame)
            return true
        }
        return false
    }

    private fun playbackLoop(audioTrack: AudioTrack) {
        while (running.get() && playbackRunning.get()) {
            if (!hasAudioFocus) {
                Thread.sleep(10)
                continue
            }
            val samples = playbackQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
            var offset = 0
            while (offset < samples.size && running.get() && playbackRunning.get() && hasAudioFocus) {
                val written = audioTrack.write(samples, offset, samples.size - offset, AudioTrack.WRITE_BLOCKING)
                if (written < 0) {
                    if (running.get() && playbackRunning.get()) {
                        publish(STATE_ERROR, "Phone audio playback stopped unexpectedly.")
                        running.set(false)
                    }
                    return
                }
                offset += written
            }
        }
    }

    private fun requestAudioFocus() {
        val manager = getSystemService(AUDIO_SERVICE) as AudioManager
        audioManager = manager
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    hasAudioFocus = true
                    track?.let {
                        it.setVolume(if (mutedByFocus) currentVolume * 0.2f else currentVolume)
                        if (it.playState != AudioTrack.PLAYSTATE_PLAYING) it.play()
                    }
                    mutedByFocus = false
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    mutedByFocus = true
                    track?.setVolume(currentVolume * 0.2f)
                }
                AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    hasAudioFocus = false
                    playbackQueue.clear()
                    track?.pause()
                    track?.flush()
                }
            }
        }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setOnAudioFocusChangeListener(listener)
            .setWillPauseWhenDucked(false)
            .build()
        focusRequest = request
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            throw IllegalStateException("Audio is in use by another app. Try connecting again.")
        }
        hasAudioFocus = true
    }

    private fun releasePlayer(decoder: OpusDecoder?) {
        playbackRunning.set(false)
        playbackQueue.clear()
        if (Thread.currentThread() !== playbackThread) {
            runCatching { playbackThread?.join(500) }
        }
        playbackThread = null
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.release() }
        track = null
        decoder?.resetState()
        focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        focusRequest = null
        hasAudioFocus = false
        audioManager = null
    }

    private fun stopStreaming() {
        running.set(false)
        socket?.close()
        track?.pause()
        track?.flush()
        publish(STATE_DISCONNECTED, null)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun publish(state: String, message: String?, updateNotification: Boolean = true) {
        currentStatus = state
        currentMessage = message
        if (running.get() && updateNotification) {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, buildNotification())
        }
        android.os.Handler(mainLooper).post { listener?.onStatus(state, message) }
    }

    private fun startAsForeground() {
        startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
    }

    private fun buildNotification(): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Simple Wave")
            .setContentText(
                if (currentStatus == STATE_CONNECTED) "Playing live audio from your PC"
                else if (currentStatus == STATE_RECONNECTING) "Reconnecting to your PC audio"
                else "Connecting to your PC audio"
            )
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 1, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .addAction(
                android.R.drawable.ic_media_pause,
                "Disconnect",
                PendingIntent.getService(
                    this, 2, Intent(this, AudioStreamService::class.java).setAction(ACTION_DISCONNECT),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Live PC audio", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Keeps the PC audio receiver active while you listen." }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        val manager = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SimpleWave:audio")
            .also { it.acquire() }
        val wifiManager = getSystemService(WIFI_SERVICE) as WifiManager
        wifiLock = wifiManager.createWifiLock(
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
            "SimpleWave:audio-wifi"
        ).also {
            it.setReferenceCounted(false)
            it.acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    override fun onDestroy() {
        running.set(false)
        socket?.close()
        socket = null
        releasePlayer(null)
        releaseWakeLock()
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val ACTION_CONNECT = "com.streamapp.receiver.CONNECT"
        const val ACTION_DISCOVER_CONNECT = "com.streamapp.receiver.DISCOVER_CONNECT"
        const val ACTION_DISCONNECT = "com.streamapp.receiver.DISCONNECT"
        const val EXTRA_HOST = "host"
        const val EXTRA_TOKEN = "token"
        const val STATE_DISCONNECTED = "disconnected"
        const val STATE_CONNECTING = "connecting"
        const val STATE_RECONNECTING = "reconnecting"
        const val STATE_CONNECTED = "connected"
        const val STATE_ERROR = "error"

        private const val CONTROL_PORT = 45820
        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        private const val FRAME_SAMPLES = 960
        private const val FRAME_DURATION_MS = 20
        private const val MAX_DATAGRAM_BYTES = 1500
        private const val RECEIVE_BUFFER_BYTES = 256 * 1024
        private const val SOCKET_POLL_MS = 500
        private const val HELLO_INTERVAL_MS = 2000L
        private const val HANDSHAKE_TIMEOUT_MS = 15_000L
        private const val SERVER_TIMEOUT_MS = 10_000L
        private const val BASE_RECONNECT_DELAY_MS = 500L
        private const val MAX_RECONNECT_DELAY_MS = 10_000L
        private const val STATS_INTERVAL_MS = 5_000L
        private const val MAX_RECOVERABLE_GAP = 4L
        private const val PCM_BYTES = 2
        private const val PLAYBACK_QUEUE_CAPACITY = 3
        private const val DEFAULT_VOLUME = 0.8f
        private const val PROTOCOL = "airwave/2"
        private const val CHANNEL_ID = "live_pc_audio"
        private const val NOTIFICATION_ID = 45820

        internal fun reconnectDelayMs(retryAttempt: Int): Long {
            val exponent = (retryAttempt - 1).coerceIn(0, 5)
            return minOf(MAX_RECONNECT_DELAY_MS, BASE_RECONNECT_DELAY_MS * (1L shl exponent))
        }

        internal fun isRetryableDisconnect(error: Exception, connectedOnce: Boolean): Boolean =
            connectedOnce && (error is SocketTimeoutException || error is SocketException)

        fun startService(context: Context, host: String, token: String) {
            val intent = Intent(context, AudioStreamService::class.java)
                .setAction(ACTION_CONNECT)
                .putExtra(EXTRA_HOST, host)
                .putExtra(EXTRA_TOKEN, token)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        }

        private fun decodeHex(value: String): ByteArray =
            ByteArray(value.length / 2) { index ->
                value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
    }
}
