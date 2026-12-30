package com.streamapp.receiver

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

class MainActivity : Activity(), AudioStreamService.Listener {
    private lateinit var status: TextView
    private lateinit var pairingInput: EditText
    private lateinit var volumeValue: TextView
    private lateinit var volumeSlider: SeekBar
    private lateinit var connectButton: Button
    private var service: AudioStreamService? = null
    private var bound = false
    private var pendingPair: Pair<String, String>? = null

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
    }

    override fun onStop() {
        if (bound) {
            service?.listener = null
            unbindService(serviceConnection)
            bound = false
        }
        super.onStop()
    }

    private fun buildScreen() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.rgb(11, 16, 24))
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(28))
        }
        scroll.addView(page)

        page.addView(label("STREAM APP", 12, MINT, true).apply {
            letterSpacing = .15f
        }, matchWrap())
        page.addView(label("Your PC audio,\non your phone.", 31, WHITE, true).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
        }, marginParams(top = 20))
        page.addView(label("Connect on the same Wi-Fi and listen live.", 15, MUTED), marginParams(top = 9))

        val statusCard = card()
        status = label("Not connected", 16, WHITE, true)
        statusCard.addView(label("STREAM STATUS", 11, MINT, true))
        statusCard.addView(status, marginParams(top = 9))
        statusCard.addView(label("Audio stays on this local network.", 13, MUTED), marginParams(top = 5))
        page.addView(statusCard, marginParams(top = 26))

        val pairCard = card()
        pairCard.addView(label("PAIR WITH YOUR PC", 12, MINT, true))
        pairCard.addView(label("On the PC, start streaming and copy its pairing link.", 14, MUTED), marginParams(top = 8))
        pairingInput = EditText(this).apply {
            hint = "airwave://pair?host=…&token=…"
            setHintTextColor(0xff8290a2.toInt())
            setTextColor(WHITE)
            textSize = 13f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setPadding(dp(12), 0, dp(12), 0)
            background = rounded(0xff151f2b.toInt(), 0xff334256.toInt(), 9)
        }
        pairCard.addView(pairingInput, marginParams(top = 15, height = 52))
        val scanButton = secondaryButton("Scan PC pairing code")
        scanButton.setOnClickListener { scanPairingCode() }
        pairCard.addView(scanButton, marginParams(top = 10))
        val pasteButton = secondaryButton("Paste pairing link")
        pasteButton.setOnClickListener { pastePairingLink() }
        pairCard.addView(pasteButton, marginParams(top = 10))
        connectButton = primaryButton("Connect and listen")
        connectButton.setOnClickListener { connect() }
        pairCard.addView(connectButton, marginParams(top = 10))
        page.addView(pairCard, marginParams(top = 16))

        val volumeCard = card()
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

        page.addView(label("Keep this app running in the background with the ongoing playback notification. Disconnect any time from the app or notification.", 12, MUTED), marginParams(top = 18))
        page.addView(label("LOW-LATENCY OPUS · 48 kHz · LOCAL WI-FI", 10, 0xff8190a2.toInt(), true), marginParams(top = 22))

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
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(pairingInput.windowToken, 0)
        pendingPair = pair
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } else {
            startConnection(pair)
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

    private fun startConnection(pair: Pair<String, String>) {
        val intent = Intent(this, AudioStreamService::class.java)
            .setAction(AudioStreamService.ACTION_CONNECT)
            .putExtra(AudioStreamService.EXTRA_HOST, pair.first)
            .putExtra(AudioStreamService.EXTRA_TOKEN, pair.second)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        connectButton.text = "Connecting…"
        connectButton.isEnabled = false
    }

    private fun parsePairingLink(value: String): Pair<String, String>? {
        val pairing = AirwaveProtocol.parsePairingLink(value) ?: return null
        return pairing.host to pairing.token
    }

    private fun consumePairingIntent(intent: Intent?) {
        val link = intent?.data?.takeIf { it.scheme == "airwave" && it.host == "pair" } ?: return
        pairingInput.setText(link.toString())
        pairingInput.post { connect() }
    }

    override fun onStatus(state: String, message: String?) {
        runOnUiThread {
            status.text = when (state) {
                AudioStreamService.STATE_CONNECTING -> "Connecting to PC…"
                AudioStreamService.STATE_CONNECTED -> "Connected · Playing PC audio"
                AudioStreamService.STATE_ERROR -> message ?: "Could not connect"
                else -> "Not connected"
            }
            val connected = state == AudioStreamService.STATE_CONNECTED
            connectButton.text = if (connected) "Disconnect" else if (state == AudioStreamService.STATE_CONNECTING) "Connecting…" else "Connect and listen"
            connectButton.isEnabled = state != AudioStreamService.STATE_CONNECTING
            connectButton.setOnClickListener {
                if (connected) {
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
        private const val REQUEST_NOTIFICATIONS = 17
        private const val WHITE = Color.WHITE
        private const val MUTED = 0xffa6b1c0.toInt()
        private const val MINT = 0xff92e8c8.toInt()
    }
}
