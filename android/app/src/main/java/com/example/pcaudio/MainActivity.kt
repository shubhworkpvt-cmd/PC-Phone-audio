package com.example.pcaudio

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var listBox: LinearLayout
    private val found = LinkedHashMap<String, Pair<String, Long>>() // ip -> (name, lastSeen)
    @Volatile private var listening = false
    private var mcLock: WifiManager.MulticastLock? = null
    private val ui = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            refreshUi()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        root.addView(TextView(this).apply { text = "PC Audio"; textSize = 28f })
        statusView = TextView(this).apply { textSize = 16f; setPadding(0, pad / 2, 0, pad / 2) }
        root.addView(statusView)
        root.addView(TextView(this).apply {
            text = "PCs found on this WiFi (open the PC app and press Start sharing):"
            setPadding(0, pad / 2, 0, pad / 2)
        })
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(listBox)
        root.addView(TextView(this).apply {
            text = "Sound mode (if audio breaks, choose Smooth):"
            setPadding(0, pad / 2, 0, 0)
        })
        val modes = listOf("Low delay" to 40, "Balanced" to 120, "Smooth" to 300)
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val modeBtns = ArrayList<Button>()
        fun markModes() {
            for ((i, b) in modeBtns.withIndex()) {
                val sel = AudioService.bufferMs == modes[i].second
                b.text = (if (sel) "[x] " else "") + modes[i].first
            }
        }
        for ((label, ms) in modes) {
            val b = Button(this).apply {
                text = label
                setOnClickListener { AudioService.bufferMs = ms; markModes() }
            }
            modeBtns.add(b)
            modeRow.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        markModes()
        root.addView(modeRow)
        root.addView(Button(this).apply {
            text = "Disconnect"
            gravity = Gravity.CENTER
            setOnClickListener {
                startService(Intent(this@MainActivity, AudioService::class.java)
                    .setAction(AudioService.ACTION_STOP))
            }
        })
        setContentView(root)

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onResume() {
        super.onResume()
        startListening()
        ui.post(tick)
    }

    override fun onPause() {
        super.onPause()
        listening = false
        ui.removeCallbacks(tick)
        mcLock?.let { if (it.isHeld) it.release() }
    }

    private fun startListening() {
        if (listening) return
        listening = true
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        mcLock = wm.createMulticastLock("pcaudio-discovery").apply {
            setReferenceCounted(false); acquire()
        }
        Thread {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket(null)
                sock.reuseAddress = true
                sock.bind(InetSocketAddress(50001))
                sock.soTimeout = 1000
                val buf = ByteArray(512)
                val pkt = DatagramPacket(buf, buf.size)
                while (listening) {
                    try {
                        pkt.length = buf.size
                        sock.receive(pkt)
                        val msg = String(buf, 0, pkt.length)
                        if (msg.startsWith("PCAUDIO1|")) {
                            val ip = pkt.address.hostAddress ?: continue
                            synchronized(found) {
                                found[ip] = Pair(msg.substringAfter("|"), System.currentTimeMillis())
                            }
                        }
                    } catch (_: SocketTimeoutException) {}
                }
            } catch (_: Exception) {
            } finally {
                sock?.close()
                listening = false
            }
        }.start()
    }

    private fun refreshUi() {
        statusView.text = "Status: " + AudioService.state
        val now = System.currentTimeMillis()
        listBox.removeAllViews()
        val items = synchronized(found) {
            found.entries.removeAll { now - it.value.second > 5000 }
            found.entries.map { Triple(it.key, it.value.first, it.value.second) }
        }
        if (items.isEmpty()) {
            listBox.addView(TextView(this).apply { text = "Searching..." })
        }
        for ((ip, name, _) in items) {
            val connected = AudioService.ip == ip
            listBox.addView(Button(this).apply {
                text = if (connected) "Connected: $name ($ip)" else "Connect to $name ($ip)"
                setOnClickListener {
                    val i = Intent(this@MainActivity, AudioService::class.java).putExtra("ip", ip)
                    startForegroundService(i)
                }
            })
        }
    }
}
