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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AudioService : Service() {

    companion object {
        const val DATA_PORT = 50002
        const val ACTION_STOP = "stop"
        @Volatile var state: String = "Not connected"
        @Volatile var ip: String? = null
        @Volatile var bufferMs: Int = 120   // jitter buffer: bigger = smoother, more delay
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
        var sock: DatagramSocket? = null
        val queue = LinkedBlockingQueue<ByteArray>()
        val queuedBytes = AtomicInteger(0)
        val fmtRate = AtomicInteger(0)
        val fmtCh = AtomicInteger(0)
        var rx: Thread? = null
        try {
            val s = DatagramSocket()
            sock = s
            s.soTimeout = 300
            s.receiveBufferSize = 512 * 1024
            val addr = InetAddress.getByName(target)

            // Receiver thread: only reads packets and queues them (never blocks on audio)
            rx = Thread {
                val hello = "HELLO".toByteArray()
                val buf = ByteArray(4096)
                val pkt = DatagramPacket(buf, buf.size)
                var lastHello = 0L
                while (running) {
                    val now = System.currentTimeMillis()
                    if (now - lastHello > 2000) {
                        try { s.send(DatagramPacket(hello, hello.size, addr, DATA_PORT)) } catch (e: Exception) {}
                        lastHello = now
                    }
                    try {
                        pkt.length = buf.size
                        s.receive(pkt)
                    } catch (e: SocketTimeoutException) {
                        continue
                    } catch (e: Exception) {
                        break
                    }
                    if (pkt.length <= 10 || buf[0] != 'A'.code.toByte()) continue
                    val ch = buf[1].toInt() and 0xFF
                    val rate = ((buf[2].toInt() and 0xFF) shl 24) or ((buf[3].toInt() and 0xFF) shl 16) or
                            ((buf[4].toInt() and 0xFF) shl 8) or (buf[5].toInt() and 0xFF)
                    fmtRate.set(rate); fmtCh.set(ch)
                    val chunk = buf.copyOfRange(10, pkt.length)
                    queue.offer(chunk)
                    queuedBytes.addAndGet(chunk.size)
                }
            }
            rx.start()

            // Player loop: prebuffer, then play steadily
            var curRate = 0
            var curCh = 0
            var buffering = true
            var starveSince = 0L
            while (running) {
                val rate = fmtRate.get()
                val ch = fmtCh.get()
                if (rate == 0) {
                    state = "Connected - waiting for audio (is something playing on the PC?)"
                    Thread.sleep(50); continue
                }
                if (track == null || rate != curRate || ch != curCh) {
                    track?.release()
                    track = buildTrack(rate, ch)
                    curRate = rate; curCh = ch
                    queue.clear(); queuedBytes.set(0)
                    buffering = true
                }
                val t = track
                val bytesPerMs = rate * ch * 2 / 1000

                if (buffering) {
                    if (queuedBytes.get() >= bufferMs * bytesPerMs) {
                        t.play()
                        buffering = false
                        starveSince = 0L
                    } else {
                        state = "Buffering..."
                        Thread.sleep(5); continue
                    }
                }

                // keep delay under control: drop oldest audio if we fell far behind
                val maxBytes = (bufferMs * 2 + 150) * bytesPerMs
                while (queuedBytes.get() > maxBytes) {
                    val old = queue.poll() ?: break
                    queuedBytes.addAndGet(-old.size)
                }

                val chunk = queue.poll(20, TimeUnit.MILLISECONDS)
                if (chunk == null) {
                    val now = System.currentTimeMillis()
                    if (starveSince == 0L) starveSince = now
                    if (now - starveSince > 150) {      // real gap: pause and refill
                        t.pause(); t.flush()
                        buffering = true
                        state = "Buffering..."
                    }
                    continue
                }
                starveSince = 0L
                queuedBytes.addAndGet(-chunk.size)
                state = "Playing ($rate Hz, buffer ${bufferMs} ms)"
                t.write(chunk, 0, chunk.size)
            }
            try {
                val bye = "BYE".toByteArray()
                s.send(DatagramPacket(bye, bye.size, addr, DATA_PORT))
            } catch (e: Exception) {}
        } catch (e: Exception) {
            state = "Error: ${e.message}"
        } finally {
            running = false
            rx?.join(800)
            track?.release()
            sock?.close()
            state = "Not connected"; ip = null
            releaseLocks()
        }
    }

    private fun buildTrack(rate: Int, ch: Int): AudioTrack {
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val size = maxOf(min * 2, rate * ch * 2 / 1000 * 250)   // ~250 ms safety buffer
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
            .setBufferSizeInBytes(size)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
            .build()
    }

    override fun onDestroy() {
        stopWorker()
        releaseLocks()
        super.onDestroy()
    }
}
