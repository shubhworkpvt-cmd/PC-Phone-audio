package com.example.pcaudio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

class AudioService : Service() {

    companion object {
        const val DATA_PORT = 50002
        const val ACTION_STOP = "stop"
        @Volatile var state: String = "Not connected"
        @Volatile var ip: String? = null
    }

    @Volatile private var running = false
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopWorker()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val target = intent?.getStringExtra("ip") ?: return START_NOT_STICKY
        startInForeground()
        stopWorker()
        ip = target
        state = "Connecting..."
        acquireLocks()
        running = true
        worker = Thread { runWorker(target) }.also { it.start() }
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("pcaudio", "PC audio", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "pcaudio")
            .setContentTitle("PC Audio")
            .setContentText("Playing audio from your PC")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(1, n)
        }
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pcaudio:wake").apply { acquire() }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(
                if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "pcaudio:wifi"
            ).apply { acquire() }
        }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }; wifiLock = null
    }

    private fun stopWorker() {
        running = false
        worker?.join(1500)
        worker = null
    }

    private fun runWorker(target: String) {
        var track: AudioTrack? = null
        var curRate = 0
        var curCh = 0
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket()
            sock.soTimeout = 500
            // small receive buffer: old packets get dropped instead of piling up as delay
            sock.receiveBufferSize = 16 * 1024
            val addr = InetAddress.getByName(target)
            val hello = "HELLO".toByteArray()
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            var lastHello = 0L

            while (running) {
                val now = System.currentTimeMillis()
                if (now - lastHello > 2000) {
                    sock.send(DatagramPacket(hello, hello.size, addr, DATA_PORT))
                    lastHello = now
                }
                try {
                    pkt.length = buf.size
                    sock.receive(pkt)
                } catch (e: SocketTimeoutException) {
                    state = "Connected - waiting for audio (is something playing on the PC?)"
                    continue
                }
                if (pkt.length <= 10 || buf[0] != 'A'.code.toByte()) continue
                val ch = buf[1].toInt() and 0xFF
                val rate = ((buf[2].toInt() and 0xFF) shl 24) or ((buf[3].toInt() and 0xFF) shl 16) or
                        ((buf[4].toInt() and 0xFF) shl 8) or (buf[5].toInt() and 0xFF)

                if (track == null || rate != curRate || ch != curCh) {
                    track?.release()
                    track = buildTrack(rate, ch)
                    track.play()
                    curRate = rate; curCh = ch
                }
                state = "Playing ($rate Hz)"
                track.write(buf, 10, pkt.length - 10)
            }
            try {
                val bye = "BYE".toByteArray()
                sock.send(DatagramPacket(bye, bye.size, addr, DATA_PORT))
            } catch (_: Exception) {}
        } catch (e: Exception) {
            state = "Error: ${e.message}"
        } finally {
            track?.release()
            sock?.close()
            if (!running) { state = "Not connected"; ip = null }
            releaseLocks()
        }
    }

    private fun buildTrack(rate: Int, ch: Int): AudioTrack {
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(mask).build())
            .setBufferSizeInBytes(min * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
    }

    override fun onDestroy() {
        stopWorker()
        releaseLocks()
        super.onDestroy()
    }
}
