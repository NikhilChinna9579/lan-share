package com.nikhil.lanshare

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.service.quicksettings.TileService
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.widget.Toast
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

private const val TAG = "LanShare"
private const val SOUND_RATE = 48_000
private const val SOUND_CHANNELS = 2

/**
 * "Cast to laptop": shows this phone's screen, with its sound, in a window on a paired
 * laptop. Started from the Quick Settings tile, the cast button on a laptop's row, or
 * the laptop asking ("Show phone screen" → a notification here → Start).
 *
 * This small see-through screen picks the laptop (if there are several), asks for the
 * sound permission once, then shows Android's own "Start casting?" confirmation, which
 * Android requires every time. Yes → [CastService] does the rest.
 */
class CastActivity : Activity() {
    private var device: Device? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) { device = savedInstanceState.getString("device")?.let { DeviceStore.get(this, it) }; return }
        val wanted = intent.getStringExtra(EXTRA_DEVICE)
        val laptops = DeviceStore.all(this).filter { !it.isPhone }
        when {
            wanted != null -> DeviceStore.get(this, wanted)?.let { pick(it) } ?: done("That laptop isn't paired any more.")
            laptops.isEmpty() -> done("Pair a laptop first (open LAN Share).")
            laptops.size == 1 -> pick(laptops[0])
            else -> android.app.AlertDialog.Builder(this)
                .setTitle("Cast this screen to…")
                .setItems(laptops.map { it.name }.toTypedArray()) { _, i -> pick(laptops[i]) }
                .setOnCancelListener { finish() }
                .show()
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        device?.let { out.putString("device", it.id) }
    }

    private fun pick(d: Device) {
        device = d
        Log.i(TAG, "cast: chose ${d.name}")
        val prefs = getSharedPreferences("cast", MODE_PRIVATE)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED || prefs.getBoolean("asked_sound", false)) {
            confirm()
            return
        }
        // Android only lets an app capture other apps' sound with the microphone
        // permission, so say why before its prompt (asked once; Settings can change it).
        prefs.edit().putBoolean("asked_sound", true).apply()
        android.app.AlertDialog.Builder(this)
            .setTitle("Cast with sound?")
            .setMessage("To send the sound playing on this phone (like Wren's workout beeps), Android needs LAN Share to have the microphone permission. " +
                "It only captures sound that apps play, never the microphone.")
            .setPositiveButton("Continue") { _, _ -> requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_SOUND) }
            .setNegativeButton("Without sound") { _, _ -> confirm() }
            .setOnCancelListener { finish() }
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_SOUND) confirm()
    }

    private fun confirm() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        val d = device
        if (resultCode != RESULT_OK || data == null || d == null) {
            Log.i(TAG, "cast: not started (cancelled)")
            finish()
            return
        }
        startForegroundService(Intent(this, CastService::class.java)
            .putExtra(EXTRA_DEVICE, d.id).putExtra("code", resultCode).putExtra("data", data))
        finish()
    }

    private fun done(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    companion object {
        const val EXTRA_DEVICE = "device"
        private const val REQ_SOUND = 1
        private const val REQ_CAPTURE = 2

        fun start(ctx: Context, d: Device? = null) {
            ctx.startActivity(Intent(ctx, CastActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .apply { d?.let { putExtra(EXTRA_DEVICE, it.id) } })
        }
    }
}

/**
 * Runs the cast while it lasts (Android requires a "media projection" foreground
 * service, with a notification; ours has Stop).
 */
class CastService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var session: CastSession? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            session?.stop("Stopped") ?: stopSelf()
            return START_NOT_STICKY
        }
        val d = DeviceStore.get(this, intent.getStringExtra(CastActivity.EXTRA_DEVICE) ?: "")
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("data", Intent::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra("data")
        // Foreground first: Android 10+ won't hand over the screen otherwise.
        startForeground(NOTE, notification(d?.name ?: "your laptop", connecting = true), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        if (d == null || data == null) { stopSelf(); return START_NOT_STICKY }
        session?.stop(null)
        val projection = runCatching {
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(intent.getIntExtra("code", 0), data)
        }.getOrNull()
        if (projection == null) {
            Hub.add("error", "Couldn't cast to ${d.name}", "Android didn't allow capturing the screen. Try again.")
            stopSelf()
            return START_NOT_STICKY
        }
        val sound = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val s = CastSession(this, d, projection, sound,
            started = { main.post { castingTo = d; refresh(); notifyStarted(d) } },
            ended = { why -> main.post { ended(d, why) } })
        session = s
        s.start()
        return START_NOT_STICKY
    }

    private fun notifyStarted(d: Device) {
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTE, notification(d.name, connecting = false)) }
    }

    private fun ended(d: Device, why: String?) {
        session = null
        castingTo = null
        refresh()
        if (why != null && why != "Stopped") Hub.add("error", "Casting to ${d.name} stopped", why)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        session?.stop(null)
        castingTo = null
        refresh()
        super.onDestroy()
    }

    private fun refresh() {
        Hub.changed()
        runCatching { TileService.requestListeningState(this, ComponentName(this, CastTile::class.java)) }
    }

    private fun notification(name: String, connecting: Boolean): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Casting your screen", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, CastService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, NOTE, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle(if (connecting) "Connecting to $name…" else "Showing your screen on $name")
            .setContentText("Tap Stop to end casting.")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    companion object {
        private const val CH = "cast"
        private const val NOTE = 4100
        private const val ACTION_STOP = "stop"

        /** The laptop we're casting to right now, or null. */
        @Volatile var castingTo: Device? = null
            private set

        /** Set while casting: asks for a key frame (the laptop opened another viewer). */
        @Volatile internal var keyFrame: (() -> Unit)? = null

        fun stop(ctx: Context) {
            if (castingTo == null) return
            ctx.startService(Intent(ctx, CastService::class.java).setAction(ACTION_STOP))
        }

        /** A laptop asked to see this screen ("Show phone screen"): ask the person here. */
        fun asked(ctx: Context, d: Device) {
            if (castingTo?.id == d.id) { keyFrame?.invoke(); return } // already showing there
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_ASK, "Laptop asks to see the screen", NotificationManager.IMPORTANCE_HIGH))
            val start = PendingIntent.getActivity(ctx, ASK_NOTE,
                Intent(ctx, CastActivity::class.java).putExtra(CastActivity.EXTRA_DEVICE, d.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = Notification.Builder(ctx, CH_ASK)
                .setSmallIcon(R.drawable.ic_cast)
                .setContentTitle("${d.name} wants to show this phone's screen")
                .setContentText("Tap Start, then Start now.")
                .setContentIntent(start)
                .setAutoCancel(true)
                .setTimeoutAfter(60_000)
                .addAction(Notification.Action.Builder(null, "Start", start).build())
                .build()
            runCatching { nm.notify(ASK_NOTE, n) }
            Log.i(TAG, "cast: ${d.name} asked to see the screen")
        }

        private const val CH_ASK = "cast_ask"
        private const val ASK_NOTE = 4101
    }
}

/**
 * One cast: the screen → H.264 encoder → packets, the sound → AAC encoder → packets,
 * all over one connection to the laptop. Everything here ends in [stop].
 */
class CastSession(
    private val ctx: Context,
    private val device: Device,
    private val projection: MediaProjection,
    private val wantSound: Boolean,
    private val started: () -> Unit,
    private val ended: (String?) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val queue = CastQueue()
    @Volatile private var alive = true
    @Volatile private var conn: PeerConnection? = null
    @Volatile private var display: VirtualDisplay? = null
    @Volatile private var video: MediaCodec? = null
    @Volatile private var turned = false
    private var endedOnce = false
    private val since = System.currentTimeMillis()
    private var rate = CastRate(12_000_000)
    private var lastKeyAsk = 0L
    private var screenW = 0
    private var screenH = 0
    private var dpi = 0
    private var fps = 60

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() = stop("Stopped") // the status-bar chip, or another app took the screen
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (id != Display.DEFAULT_DISPLAY) return
            val (w, h) = screen()
            if ((w > h) != (screenW > screenH)) turned = true // the video thread re-creates the encoder
        }
    }

    fun start() {
        projection.registerCallback(projectionCallback, main) // (before the virtual display, Android 14+)
        ctx.getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main)
        thread(name = "cast") { run() }
    }

    private fun run() {
        var first: Triple<MediaCodec, Pair<Int, Int>, Surface>? = null
        var sound: Sound? = null
        var running = false // once true, the threads below own (and free) the encoders
        try {
            val (w, h) = screen().also { screenW = it.first; screenH = it.second }
            first = newEncoder(w, h)
            sound = if (wantSound) runCatching { Sound() }.onFailure { Log.w(TAG, "cast: no sound: $it") }.getOrNull() else null
            val c = PeerConnection.open(device.host, device.port, device.id, deviceName(ctx))
            conn = c
            if (!alive) { c.abort(); return } // stopped while connecting
            Hub.reached(device.id, true)
            val (vw, vh) = first.second
            c.send(JSONObject().put("type", "cast_start").put("w", vw).put("h", vh).put("fps", fps)
                .put("audio", if (sound != null) "aac" else "").put("rate", if (sound != null) SOUND_RATE else 0)
                .put("channels", if (sound != null) SOUND_CHANNELS else 0))
            c.readTimeout(20_000)
            c.expect("cast_ok")
            c.readTimeout(0) // from now on the laptop only sends "cast_key" now and then
            Log.i(TAG, "cast: started to ${device.name} (${vw}x$vh, $fps fps, sound ${if (sound != null) "aac" else "none"}, ${rate.rate / 1000} kbit/s)")
            Hub.add("sent", "Casting to ${device.name}", "Your screen is showing there")
            started()
            CastService.keyFrame = { askKey() }

            display = projection.createVirtualDisplay("LanShare cast", vw, vh, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, first.third, null, null)
            running = true
            thread(name = "cast-send") { send(c) }
            thread(name = "cast-read") { read(c) }
            sound?.let { s -> thread(name = "cast-sound") { s.run() } }
            videoLoop(first.first)
        } catch (e: Throwable) {
            Log.w(TAG, "cast: failed: $e")
            if (e is IOException && conn == null) Hub.reached(device.id, false)
            stop(explain(e))
        } finally {
            if (!running) {
                first?.let { runCatching { it.first.stop() }; runCatching { it.first.release() }; runCatching { it.third.release() } }
                sound?.release()
                video = null
            }
        }
    }

    // ---- Video ----

    /** Encoder + its input surface + the size it encodes, for a [w]×[h] screen. */
    private fun newEncoder(w: Int, h: Int): Triple<MediaCodec, Pair<Int, Int>, Surface> {
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            val caps = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val vc = caps.videoCapabilities
            val align = maxOf(vc.widthAlignment, vc.heightAlignment, 2)
            val (vw, vh, f) = CastMath.choose(w, h, align) { a, b, r -> runCatching { vc.areSizeAndRateSupported(a, b, r.toDouble()) }.getOrDefault(false) }
                ?: Triple(CastMath.fit(w, h, 1280, align = 16).first, CastMath.fit(w, h, 1280, align = 16).second, 30)
            fps = f
            if (rate.max != CastMath.bitrate(vw, vh, f)) rate = CastRate(CastMath.bitrate(vw, vh, f))
            val high = caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
            fun format(fancy: Boolean) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, vw, vh).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, rate.rate)
                setInteger(MediaFormat.KEY_FRAME_RATE, f)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000) // a still screen still sends ~10 pictures a second
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, f.toFloat())
                setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
                if (fancy) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    if (high) {
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                        setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
                    }
                    if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LATENCY, 1)
                }
            }
            try {
                codec.configure(format(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) { // some encoders refuse the extras: plain settings work everywhere
                Log.w(TAG, "cast: encoder refused extras ($e), using plain settings")
                codec.reset()
                codec.configure(format(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val surface = codec.createInputSurface()
            codec.start()
            video = codec
            return Triple(codec, vw to vh, surface)
        } catch (e: Throwable) {
            runCatching { codec.release() }
            throw e
        }
    }

    private fun videoLoop(firstCodec: MediaCodec) {
        var codec = firstCodec
        val info = MediaCodec.BufferInfo()
        try {
            while (alive) {
                if (turned) {
                    turned = false
                    val (w, h) = screen().also { screenW = it.first; screenH = it.second }
                    val (next, size, surface) = newEncoder(w, h)
                    queue.offer(CastQueue.Item(CastPacket.SIZE, 0, System.nanoTime() / 1000, CastPacket.size(size.first, size.second)))
                    display?.resize(size.first, size.second, dpi)
                    display?.surface = surface
                    runCatching { codec.stop() }
                    runCatching { codec.release() }
                    codec = next
                    Log.i(TAG, "cast: turned, now ${size.first}x${size.second}")
                }
                val i = codec.dequeueOutputBuffer(info, 50_000)
                if (i < 0) { maybeRaise(); continue }
                val buf = codec.getOutputBuffer(i)
                if (buf != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.get(bytes)
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    val flags = (if (config) CastPacket.CONFIG else 0) or (if (key && !config) CastPacket.KEY else 0)
                    if (!queue.offer(CastQueue.Item(CastPacket.VIDEO, flags, info.presentationTimeUs, bytes))) behind()
                }
                codec.releaseOutputBuffer(i, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } catch (e: Throwable) {
            if (alive) { Log.w(TAG, "cast: video failed: $e"); stop("The phone's video encoder stopped (${e.javaClass.simpleName}).") }
        } finally {
            video = null
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    /** The Wi-Fi is behind: ask for a key frame (the queue skips to it) and send less. */
    private fun behind() {
        askKey()
        rate.congested(System.currentTimeMillis())?.let { setRate(it) }
    }

    private fun maybeRaise() = rate.tick(System.currentTimeMillis())?.let { setRate(it) }

    private fun setRate(r: Int) {
        Log.i(TAG, "cast: bitrate ${r / 1000} kbit/s (dropped ${queue.dropped})")
        runCatching { video?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, r) }) }
    }

    private fun askKey() {
        val now = System.currentTimeMillis()
        if (now - lastKeyAsk < 500) return
        lastKeyAsk = now
        runCatching { video?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    // ---- Sound ----

    /** What apps are playing (media, games): captured, then AAC-LC, 48 kHz stereo. */
    private inner class Sound {
        private val record: AudioRecord
        private val codec: MediaCodec

        init {
            if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) throw SecurityException("no permission")
            val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SOUND_RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
            val min = AudioRecord.getMinBufferSize(SOUND_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            record = AudioRecord.Builder().setAudioPlaybackCaptureConfig(capture).setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(min * 2, 16 * 1024)).build()
            if (record.state != AudioRecord.STATE_INITIALIZED) { record.release(); throw IllegalStateException("capture unavailable") }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            try {
                codec.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SOUND_RATE, SOUND_CHANNELS).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
                }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
            } catch (e: Throwable) {
                record.release(); codec.release(); throw e
            }
        }

        /** Frees it without running (the cast never got going). */
        fun release() {
            runCatching { record.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }

        fun run() {
            val info = MediaCodec.BufferInfo()
            try {
                record.startRecording()
                while (alive) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!
                        buf.clear()
                        val n = record.read(buf, minOf(buf.remaining(), 4096)) // ~21 ms at a time
                        val now = System.nanoTime() / 1000 // the same clock as the screen's pictures
                        val pts = now - maxOf(n, 0).toLong() / (2 * SOUND_CHANNELS) * 1_000_000 / SOUND_RATE
                        codec.queueInputBuffer(i, 0, maxOf(n, 0), pts, 0)
                    }
                    while (alive) {
                        val o = codec.dequeueOutputBuffer(info, 0)
                        if (o < 0) break
                        val out = codec.getOutputBuffer(o)
                        if (out != null && info.size > 0) {
                            val bytes = ByteArray(info.size)
                            out.position(info.offset)
                            out.get(bytes)
                            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            queue.offer(CastQueue.Item(CastPacket.AUDIO, if (config) CastPacket.CONFIG else 0, info.presentationTimeUs, bytes))
                        }
                        codec.releaseOutputBuffer(o, false)
                    }
                }
            } catch (e: Throwable) {
                if (alive) Log.w(TAG, "cast: sound stopped: $e") // the picture carries on without it
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }
        }
    }

    // ---- Connection ----

    private fun send(c: PeerConnection) {
        try {
            val out = c.output
            while (alive) {
                val p = queue.take(1_500) ?: CastQueue.Item(CastPacket.ALIVE, 0, System.nanoTime() / 1000, ByteArray(0))
                if (!alive) break
                out.write(CastPacket.header(p.kind, p.flags, p.data.size, p.time))
                out.write(p.data)
                if (queue.isEmpty()) out.flush()
            }
        } catch (e: Throwable) {
            if (alive) { Log.w(TAG, "cast: send failed: $e"); stop("Lost the connection to ${device.name}.") }
        }
    }

    private fun read(c: PeerConnection) {
        try {
            while (alive) {
                val m = c.receive()
                when (m.optString("type")) {
                    "cast_key" -> askKey()
                    "error" -> { stop("${device.name} ended it."); return }
                }
            }
        } catch (e: Throwable) {
            if (alive) stop("Stopped on ${device.name}.") // the laptop closed the window or pressed Stop
        }
    }

    // ---- Ending ----

    /** Ends the cast (any thread, any number of times). [why] is null or "Stopped" for a normal end. */
    fun stop(why: String?) {
        synchronized(this) {
            if (endedOnce) return
            endedOnce = true
        }
        alive = false
        CastService.keyFrame = null
        queue.close()
        conn?.abort()
        main.post {
            runCatching { ctx.getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener) }
            runCatching { display?.release() }
            runCatching { projection.unregisterCallback(projectionCallback) }
            runCatching { projection.stop() }
        }
        val secs = (System.currentTimeMillis() - since) / 1000
        Log.i(TAG, "cast: ended after ${secs}s: ${why ?: "stopped"}")
        if (conn != null) Hub.add("info", "Stopped casting to ${device.name}", "After ${secs / 60} min ${secs % 60} s")
        ended(why)
    }

    // ---- Helpers ----

    @Suppress("DEPRECATION")
    private fun screen(): Pair<Int, Int> {
        val d = ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val m = DisplayMetrics()
        d.getRealMetrics(m)
        dpi = m.densityDpi
        return m.widthPixels to m.heightPixels
    }

    private fun explain(e: Throwable): String = when (e) {
        is ConnectException, is SocketTimeoutException -> "Couldn't reach ${device.name}. Is LAN Share open on it, on the same Wi-Fi?"
        is ProtocolException -> if (e.message?.contains("not_allowed") == true) "${device.name} said no (its LAN Share may be too old: update it)."
            else "${device.name} didn't understand (update LAN Share on it)."
        is IOException -> "Lost the connection to ${device.name}."
        else -> "Couldn't start casting (${e.javaClass.simpleName}: ${e.message})."
    }
}
