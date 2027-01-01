package com.streamapp.receiver

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.io.File
import java.io.FileOutputStream
import javax.net.ssl.HttpsURLConnection
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity(), AudioStreamService.Listener {
    private lateinit var status: TextView
    private lateinit var pairingInput: EditText
    private lateinit var volumeValue: TextView
    private lateinit var volumeSlider: SeekBar
    private lateinit var connectButton: Button
    private lateinit var nearbyPcs: LinearLayout
    private lateinit var discoveryHint: TextView
    private lateinit var manualPairingPanel: LinearLayout
    private lateinit var manualPairingToggle: Button
    private lateinit var volumeCard: LinearLayout
    private lateinit var updateButton: Button
    private var service: AudioStreamService? = null
    private var bound = false
    private var pendingPair: Pair<String, String?>? = null
    private val discoveryRunning = AtomicBoolean(false)
    @Volatile private var discoverySocket: DatagramSocket? = null
    private var discoveryThread: Thread? = null
    private var pendingUpdateApk: File? = null
    private var installerReturnedFile: File? = null
    private var awaitingInstallPermission = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as AudioStreamService.LocalBinder).service
            service?.listener = this@MainActivity
            service?.let {
                onStatus(it.currentStatus, it.currentMessage)
                volumeSlider.progress = (it.currentVolume * 100).toInt()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service?.listener = null
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(11, 16, 24)
        window.navigationBarColor = Color.rgb(11, 16, 24)
        buildScreen()
        consumePairingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumePairingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        bound = bindService(
            Intent(this, AudioStreamService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )
        startDiscovery()
    }

    override fun onStop() {
        if (bound) {
            service?.listener = null
            unbindService(serviceConnection)
            bound = false
        }
        stopDiscovery()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (awaitingInstallPermission) {
            awaitingInstallPermission = false
            val apk = pendingUpdateApk
            if (apk != null && packageManager.canRequestPackageInstalls()) {
                launchInstaller(apk)
            } else {
                pendingUpdateApk?.delete()
                pendingUpdateApk = null
                Toast.makeText(this, "Allow Simple Wave to install the downloaded update, then try again.", Toast.LENGTH_LONG).show()
            }
        } else {
            installerReturnedFile?.delete()
            installerReturnedFile = null
        }
    }

    private fun buildScreen() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.rgb(11, 16, 24))
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }
        scroll.addView(page)

        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        brand.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_simple_wave_foreground)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = rounded(0xff11221f.toInt(), 0xff2f5d50.toInt(), 14)
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        val brandText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        brandText.addView(label("Simple Wave", 19, WHITE, true))
        brandText.addView(label("PRIVATE PC AUDIO", 10, MINT, true).apply {
            letterSpacing = .12f
        }, marginParams(top = 2))
        brand.addView(brandText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(12) })
        page.addView(brand, matchWrap())
        page.addView(label("Your PC sound,\nin one tap.", 30, WHITE, true).apply {
            setLineSpacing(dp(1).toFloat(), 1f)
        }, marginParams(top = 18))
        page.addView(label("Stay on the same Wi-Fi. No account needed.", 14, MUTED), marginParams(top = 7))

        val statusCard = card()
        status = label("Not connected", 16, WHITE, true)
        statusCard.addView(label("LISTENING STATUS", 11, MINT, true))
        statusCard.addView(status, marginParams(top = 9))
        statusCard.addView(label("Audio stays on your local network.", 13, MUTED), marginParams(top = 5))
        page.addView(statusCard, marginParams(top = 20))

        val pairCard = card()
        pairCard.addView(label("CONNECT TO A PC", 12, MINT, true))
        pairCard.addView(
            label("Start a stream on the PC, then tap it below.", 14, MUTED),
            marginParams(top = 8)
        )
        discoveryHint = label("Looking for Simple Wave on this Wi-Fi…", 13, MUTED)
        pairCard.addView(discoveryHint, marginParams(top = 12))
        nearbyPcs = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pairCard.addView(nearbyPcs, marginParams(top = 4))
        manualPairingToggle = secondaryButton("Use a pairing code instead")
        manualPairingToggle.setOnClickListener {
            val show = manualPairingPanel.visibility != android.view.View.VISIBLE
            manualPairingPanel.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
            manualPairingToggle.text = if (show) "Hide pairing code" else "Use a pairing code instead"
        }
        pairCard.addView(manualPairingToggle, marginParams(top = 10))
        manualPairingPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
        }
        pairingInput = EditText(this).apply {
            hint = "airwave://pair?host=…&token=…"
            setHintTextColor(0xff8290a2.toInt())
            setTextColor(WHITE)
            textSize = 13f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setPadding(dp(12), 0, dp(12), 0)
            background = rounded(0xff151f2b.toInt(), 0xff334256.toInt(), 9)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    connectButton.isEnabled = !s.isNullOrBlank()
                }
                override fun afterTextChanged(s: android.text.Editable?) = Unit
            })
        }
        manualPairingPanel.addView(pairingInput, marginParams(top = 10, height = 52))
        val manualActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val scanButton = secondaryButton("Scan code")
        scanButton.setOnClickListener { scanPairingCode() }
        val pasteButton = secondaryButton("Paste link")
        pasteButton.setOnClickListener { pastePairingLink() }
        manualActions.addView(scanButton, LinearLayout.LayoutParams(0, dp(46), 1f))
        manualActions.addView(pasteButton, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
            leftMargin = dp(8)
        })
        manualPairingPanel.addView(manualActions, marginParams(top = 8))
        connectButton = primaryButton("Connect")
        connectButton.isEnabled = false
        connectButton.setOnClickListener { connect() }
        manualPairingPanel.addView(connectButton, marginParams(top = 8))
        pairCard.addView(manualPairingPanel, matchWrap())
        page.addView(pairCard, marginParams(top = 16))

        volumeCard = card().apply { visibility = android.view.View.GONE }
        val volumeHeader = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
        }
        volumeHeader.addView(label("PHONE VOLUME", 12, MINT, true), LinearLayout.LayoutParams(0, dp(28), 1f))
        volumeValue = label("80%", 14, WHITE, true)
        volumeHeader.addView(volumeValue)
        volumeCard.addView(volumeHeader)
        volumeSlider = SeekBar(this).apply {
            max = 100
            progress = 80
            progressTintList = android.content.res.ColorStateList.valueOf(MINT)
            thumbTintList = android.content.res.ColorStateList.valueOf(MINT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    volumeValue.text = "$progress%"
                    service?.setVolume(progress / 100f)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        volumeCard.addView(volumeSlider, marginParams(top = 4))
        page.addView(volumeCard, marginParams(top = 16))

        page.addView(label("Audio keeps playing with the screen off. Disconnect from the playback notification.", 12, MUTED), marginParams(top = 16))
        updateButton = secondaryButton("Check for updates")
        updateButton.setOnClickListener { checkForUpdates() }
        page.addView(updateButton, marginParams(top = 18))

        setContentView(scroll)
    }

    private fun pastePairingLink() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val copied = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        if (copied.isNullOrBlank()) {
            Toast.makeText(this, "Copy the pairing link from the PC first.", Toast.LENGTH_SHORT).show()
            return
        }
        pairingInput.setText(copied.trim())
        Toast.makeText(this, "Pairing link pasted.", Toast.LENGTH_SHORT).show()
    }

    private fun scanPairingCode() {
        GmsBarcodeScanning.getClient(this)
            .startScan()
            .addOnSuccessListener(this) { barcode ->
                val value = barcode.rawValue
                if (value.isNullOrBlank()) {
                    Toast.makeText(this, "That code did not contain pairing details.", Toast.LENGTH_SHORT).show()
                } else {
                    pairingInput.setText(value)
                    connect()
                }
            }
            .addOnCanceledListener(this) { }
            .addOnFailureListener(this) {
                Toast.makeText(this, "Scanner unavailable. Paste the pairing link instead.", Toast.LENGTH_LONG).show()
            }
    }

    private fun connect() {
        val pair = parsePairingLink(pairingInput.text.toString())
        if (pair == null) {
            pairingInput.error = "Paste the pairing link copied from the PC."
            return
        }
        pairingInput.error = null
        connectToPc(pair.first, pair.second)
    }

    private fun connectToPc(host: String, token: String?) {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(pairingInput.windowToken, 0)
        pendingPair = host to token
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } else {
            startConnection(host to token)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) {
            pendingPair?.let(::startConnection)
            pendingPair = null
        }
    }

    private fun startConnection(pair: Pair<String, String?>) {
        val intent = Intent(this, AudioStreamService::class.java)
            .setAction(
                if (pair.second == null) AudioStreamService.ACTION_DISCOVER_CONNECT
                else AudioStreamService.ACTION_CONNECT
            )
            .putExtra(AudioStreamService.EXTRA_HOST, pair.first)
            .putExtra(AudioStreamService.EXTRA_TOKEN, pair.second)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        connectButton.text = "Connecting…"
        connectButton.isEnabled = false
    }

    private fun checkForUpdates() {
        val manifestUrl = BuildConfig.UPDATE_MANIFEST_URL.trim()
        if (manifestUrl.isEmpty()) {
            if (BuildConfig.DEBUG) {
                AlertDialog.Builder(this)
                    .setTitle("Online update test")
                    .setMessage("This offline test simulates an online check finding an update. No server is contacted and no app is downloaded.")
                    .setNegativeButton("Not now", null)
                    .setPositiveButton("Yes, simulate update") { _, _ ->
                        Toast.makeText(this, "Simulation accepted. No update was installed.", Toast.LENGTH_LONG).show()
                    }
                    .show()
            } else {
                AlertDialog.Builder(this)
                    .setTitle("Updates unavailable")
                    .setMessage("Updates are not configured for this build yet.")
                    .setPositiveButton("OK", null)
                    .show()
            }
            return
        }
        if (!manifestUrl.startsWith("https://", ignoreCase = true)) {
            Toast.makeText(this, "Update checks require a configured HTTPS feed.", Toast.LENGTH_LONG).show()
            return
        }

        updateButton.isEnabled = false
        updateButton.text = "Checking…"
        Thread({
            try {
                val connection = URL(manifestUrl).openConnection() as? HttpsURLConnection
                    ?: error("The update manifest must use HTTPS.")
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                connection.instanceFollowRedirects = true
                val manifestText = try {
                    if (connection.responseCode != HttpsURLConnection.HTTP_OK) {
                        error("Update service returned HTTP ${connection.responseCode}.")
                    }
                    if (!connection.url.protocol.equals("https", ignoreCase = true)) {
                        error("The update manifest redirect must use HTTPS.")
                    }
                    connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                        reader.readText()
                    }
                } finally {
                    connection.disconnect()
                }
                val installedVersion = packageManager.getPackageInfo(packageName, 0).longVersionCode
                val update = SimpleWaveUpdateManifest.parse(manifestText, packageName, installedVersion)
                runOnUiThread {
                    AlertDialog.Builder(this)
                        .setTitle("Simple Wave ${update.versionName} is ready")
                        .setMessage("Download and open Android's installer? Android will ask you to confirm the installation.")
                        .setNegativeButton("No, later", null)
                        .setPositiveButton("Yes, download") { _, _ -> downloadUpdate(update) }
                        .show()
                }
            } catch (error: Exception) {
                val message = if (error.message == "No update is available.") {
                    "Simple Wave is up to date."
                } else {
                    "Update check failed: ${error.message ?: error.javaClass.simpleName}"
                }
                runOnUiThread {
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
            } finally {
                runOnUiThread {
                    updateButton.isEnabled = true
                    updateButton.text = "Check for updates"
                }
            }
        }, "simple-wave-update-check").apply { isDaemon = true }.start()
    }

    private fun downloadUpdate(update: SimpleWaveUpdate) {
        updateButton.isEnabled = false
        updateButton.text = "Downloading…"
        Thread({
            var apk: File? = null
            try {
                val connection = URL(update.downloadUrl).openConnection() as? HttpsURLConnection
                    ?: error("The update download must use HTTPS.")
                connection.connectTimeout = 10_000
                connection.readTimeout = 30_000
                connection.instanceFollowRedirects = true
                val folder = File(cacheDir, "updates").apply { mkdirs() }
                val outputFile = File(folder, "simple-wave-${update.versionCode}.apk")
                apk = outputFile
                val digest = MessageDigest.getInstance("SHA-256")
                var totalBytes = 0L
                try {
                    val https = connection
                    if (https.responseCode != HttpsURLConnection.HTTP_OK) {
                        error("Update download returned HTTP ${https.responseCode}.")
                    }
                    if (!https.url.protocol.equals("https", ignoreCase = true)) {
                        error("The update download redirect must use HTTPS.")
                    }
                    if (https.contentLengthLong > MAX_UPDATE_BYTES) {
                        error("The update package is larger than the 100 MiB limit.")
                    }
                    https.inputStream.use { input ->
                        FileOutputStream(outputFile).use { output ->
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                totalBytes += count
                                if (totalBytes > MAX_UPDATE_BYTES) {
                                    error("The update package is larger than the 100 MiB limit.")
                                }
                                digest.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                } finally {
                    connection.disconnect()
                }
                val actualHash = digest.digest().joinToString("") {
                    "%02x".format(it.toInt() and 0xff)
                }
                if (!actualHash.equals(update.sha256, ignoreCase = true)) {
                    error("The downloaded update did not match its SHA-256 checksum.")
                }
                runOnUiThread {
                    pendingUpdateApk = outputFile
                    requestInstallPermissionOrLaunch(outputFile)
                }
            } catch (error: Exception) {
                apk?.delete()
                runOnUiThread {
                    Toast.makeText(this, "Update download failed: ${error.message ?: error.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                }
            } finally {
                runOnUiThread {
                    updateButton.isEnabled = true
                    updateButton.text = "Check for updates"
                }
            }
        }, "simple-wave-update-download").apply { isDaemon = true }.start()
    }

    private fun requestInstallPermissionOrLaunch(apk: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle("Allow app updates")
                .setMessage("Android requires your approval before Simple Wave can open its package installer.")
                .setNegativeButton("Cancel") { _, _ ->
                    pendingUpdateApk?.delete()
                    pendingUpdateApk = null
                }
                .setPositiveButton("Open settings") { _, _ ->
                    awaitingInstallPermission = true
                    startActivity(
                        Intent(
                            android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")
                        )
                    )
                }
                .show()
        } else {
            launchInstaller(apk)
        }
    }

    private fun launchInstaller(apk: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.updates", apk)
            val installIntent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(installIntent)
            installerReturnedFile = apk
            pendingUpdateApk = null
        } catch (error: Exception) {
            apk.delete()
            pendingUpdateApk = null
            Toast.makeText(this, "Could not open Android's installer: ${error.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun parsePairingLink(value: String): Pair<String, String>? {
        val pairing = AirwaveProtocol.parsePairingLink(value) ?: return null
        return pairing.host to pairing.token
    }

    private fun consumePairingIntent(intent: Intent?) {
        val link = intent?.data?.takeIf { it.scheme == "airwave" && it.host == "pair" } ?: return
        pairingInput.setText(link.toString())
        pairingInput.post {
            parsePairingLink(link.toString())?.let { connectToPc(it.first, it.second) }
        }
    }

    private fun startDiscovery() {
        if (!discoveryRunning.compareAndSet(false, true)) return
        discoveryThread = Thread({
            try {
                DatagramSocket(null).use { socket ->
                    socket.broadcast = true
                    socket.soTimeout = DISCOVERY_TIMEOUT_MS
                    socket.receiveBufferSize = DISCOVERY_BUFFER_BYTES
                    socket.bind(InetSocketAddress(0))
                    discoverySocket = socket
                    val request = JSONObject()
                        .put("type", "discover")
                        .put("protocol", PROTOCOL)
                        .toString()
                        .toByteArray(StandardCharsets.UTF_8)
                    val broadcast = InetAddress.getByName("255.255.255.255")
                    val response = ByteArray(DISCOVERY_BUFFER_BYTES)
                    val packet = DatagramPacket(response, response.size)
                    while (discoveryRunning.get()) {
                        socket.send(DatagramPacket(request, request.size, broadcast, CONTROL_PORT))
                        val receiveUntil = System.currentTimeMillis() + DISCOVERY_INTERVAL_MS
                        while (discoveryRunning.get() && System.currentTimeMillis() < receiveUntil) {
                            packet.length = response.size
                            try {
                                socket.receive(packet)
                            } catch (_: SocketTimeoutException) {
                                continue
                            }
                            if (packet.port != CONTROL_PORT) continue
                            val host = packet.address.hostAddress ?: continue
                            if (!packet.address.isSiteLocalAddress && !packet.address.isLinkLocalAddress) continue
                            val json = runCatching {
                                JSONObject(String(response, 0, packet.length, StandardCharsets.UTF_8))
                            }.getOrNull() ?: continue
                            if (json.optString("type") != "server" ||
                                json.optString("protocol") != PROTOCOL
                            ) continue
                            val name = json.optString("name").ifBlank { "Simple Wave PC" }
                            val compatible = AirwaveProtocol.supportsPairingVersion(
                                json.optInt("pairingVersion", -1)
                            )
                            Handler(Looper.getMainLooper()).post {
                                showDiscoveredPc(host, name, compatible)
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                if (discoveryRunning.get()) {
                    Log.w(TAG, "Local PC discovery stopped", error)
                    Handler(Looper.getMainLooper()).post {
                        discoveryHint.text = "Local discovery unavailable. Scan the PC pairing code instead."
                    }
                }
            } finally {
                discoverySocket = null
            }
        }, "stream-app-discovery").apply { isDaemon = true }
        discoveryThread?.start()
    }

    private fun stopDiscovery() {
        discoveryRunning.set(false)
        discoverySocket?.close()
        discoverySocket = null
        discoveryThread?.interrupt()
        discoveryThread = null
    }

    private fun showDiscoveredPc(host: String, name: String, compatible: Boolean) {
        val existingHosts = (0 until nearbyPcs.childCount)
            .mapNotNull { nearbyPcs.getChildAt(it).tag as? String }
        if (host in existingHosts) return
        discoveryHint.text = if (compatible) {
            "Tap a PC to request a private stream."
        } else {
            "Update Simple Wave on $name before connecting."
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
            tag = host
        }
        row.addView(
            label(
                if (compatible) "$name\n$host" else "$name · Update required\n$host",
                13,
                WHITE,
                true
            ),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val connect = secondaryButton(if (compatible) "Connect" else "Update PC").apply {
            tag = compatible
            isEnabled = compatible
        }
        if (compatible) {
            connect.setOnClickListener {
                connect.isEnabled = false
                connect.text = "Connecting…"
                connectToPc(host, null)
            }
        }
        row.addView(connect)
        nearbyPcs.addView(row)
    }

    override fun onStatus(state: String, message: String?) {
        runOnUiThread {
            status.text = when (state) {
                AudioStreamService.STATE_CONNECTING -> "Connecting to PC…"
                AudioStreamService.STATE_RECONNECTING ->
                    if (message.isNullOrBlank()) "Reconnecting to PC…" else "Reconnecting to PC…\n$message"
                AudioStreamService.STATE_CONNECTED ->
                    if (message.isNullOrBlank()) "Connected · Playing PC audio"
                    else "Connected · Playing PC audio\n$message"
                AudioStreamService.STATE_ERROR -> message ?: "Could not connect"
                else -> "Not connected"
            }
            val connected = state == AudioStreamService.STATE_CONNECTED
            val reconnecting = state == AudioStreamService.STATE_RECONNECTING
            volumeCard.visibility = if (connected) android.view.View.VISIBLE else android.view.View.GONE
            if (connected) {
                stopDiscovery()
                discoveryHint.text = "Connected to this PC. Audio is playing."
            } else if (state == AudioStreamService.STATE_ERROR) {
                discoveryHint.text = "Check the PC version and Windows Firewall, then retry."
                for (index in 0 until nearbyPcs.childCount) {
                    val button = (nearbyPcs.getChildAt(index) as? LinearLayout)?.getChildAt(1) as? Button
                    val compatible = button?.tag as? Boolean ?: true
                    button?.isEnabled = compatible
                    button?.text = if (compatible) "Connect" else "Update PC"
                }
                startDiscovery()
            } else if (reconnecting) {
                discoveryHint.text = "Connection lost. Simple Wave is retrying automatically."
            } else if (state == AudioStreamService.STATE_DISCONNECTED) {
                startDiscovery()
            }
            connectButton.text = if (connected || reconnecting) "Disconnect"
                else if (state == AudioStreamService.STATE_CONNECTING) "Connecting…"
                else "Connect"
            connectButton.isEnabled = state != AudioStreamService.STATE_CONNECTING &&
                (connected || reconnecting || !pairingInput.text.isNullOrBlank())
            connectButton.setOnClickListener {
                if (connected || reconnecting) {
                    startService(Intent(this, AudioStreamService::class.java).setAction(AudioStreamService.ACTION_DISCONNECT))
                    connectButton.isEnabled = false
                    connectButton.text = "Disconnecting…"
                } else {
                    connect()
                }
            }
        }
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(17), dp(18), dp(17))
        background = rounded(0xff121a25.toInt(), 0xff29384a.toInt(), 14)
    }

    private fun label(text: String, size: Int, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun primaryButton(text: String) = Button(this).apply {
        this.text = text
        textSize = 15f
        setTextColor(0xff11241e.toInt())
        setBackgroundColor(MINT)
        isAllCaps = false
        minHeight = dp(50)
    }

    private fun secondaryButton(text: String) = Button(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(WHITE)
        background = rounded(0xff202c3b.toInt(), 0xff3b4c61.toInt(), 9)
        isAllCaps = false
        minHeight = dp(46)
    }

    private fun rounded(fill: Int, stroke: Int, radius: Int) = GradientDrawable().apply {
        setColor(fill)
        setCornerRadius(dp(radius).toFloat())
        setStroke(dp(1), stroke)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun marginParams(top: Int = 0, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            if (height > 0) dp(height) else height
        ).apply {
            topMargin = dp(top)
        }

    companion object {
        private const val TAG = "SimpleWave"
        private const val MAX_UPDATE_BYTES = 100L * 1024 * 1024
        private const val PROTOCOL = "airwave/2"
        private const val CONTROL_PORT = 45820
        private const val DISCOVERY_TIMEOUT_MS = 300
        private const val DISCOVERY_INTERVAL_MS = 2000L
        private const val DISCOVERY_BUFFER_BYTES = 1500
        private const val REQUEST_NOTIFICATIONS = 17
        private const val WHITE = Color.WHITE
        private const val MUTED = 0xffa6b1c0.toInt()
        private const val MINT = 0xff92e8c8.toInt()
    }
}
