package com.nikhil.lanshare

import java.nio.ByteBuffer

/*
 * The parts of screen casting that are plain logic (no Android), so they're tested on
 * the JVM: picking the video size, the packet header, the send queue that drops video
 * when the Wi-Fi falls behind, and the bitrate that follows it.
 */

/** Packet kinds and flags (PROTOCOL.md, "Screen casting"). */
object CastPacket {
    const val VIDEO = 1
    const val AUDIO = 2
    const val SIZE = 3
    const val ALIVE = 4
    const val KEY = 1
    const val CONFIG = 2
    const val HEADER = 14
    const val MAX_PAYLOAD = 8 shl 20

    /** kind u8 | flags u8 | length u32 BE | time i64 BE (µs). */
    fun header(kind: Int, flags: Int, length: Int, timeUs: Long): ByteArray {
        require(length in 0..MAX_PAYLOAD) { "payload too large" }
        return ByteBuffer.allocate(HEADER).put(kind.toByte()).put(flags.toByte()).putInt(length).putLong(timeUs).array()
    }

    fun size(w: Int, h: Int): ByteArray = "{\"w\":$w,\"h\":$h}".toByteArray()
}

object CastMath {
    /** Long sides to try, best first; the short side is at most 9/16 of it (1920 → 1080). */
    val LONG_SIDES = intArrayOf(1920, 1600, 1280, 960, 720)
    val RATES = intArrayOf(60, 30)

    /** The screen's shape scaled to fit maxLong × maxShort (either way round), sides a multiple of [align]. */
    fun fit(w: Int, h: Int, maxLong: Int, maxShort: Int = maxLong * 9 / 16, align: Int = 2): Pair<Int, Int> {
        require(w > 0 && h > 0)
        val a = maxOf(2, align)
        val scale = minOf(1.0, maxLong.toDouble() / maxOf(w, h), maxShort.toDouble() / minOf(w, h))
        fun side(x: Int) = maxOf(a, (Math.round(x * scale).toInt() / a) * a)
        return side(w) to side(h)
    }

    /**
     * The sharpest video the encoder can do for a [w]×[h] screen: biggest size first,
     * 60 fps before 30 at each size. null if it can't do any of them.
     */
    fun choose(w: Int, h: Int, align: Int, supported: (Int, Int, Int) -> Boolean): Triple<Int, Int, Int>? {
        for (long in LONG_SIDES) {
            val (fw, fh) = fit(w, h, long, align = align)
            for (fps in RATES) if (supported(fw, fh, fps)) return Triple(fw, fh, fps)
        }
        return null
    }

    /** Bits per second for a size and rate: 12 Mbit/s at 1080p60, less for smaller, never under 2. */
    fun bitrate(w: Int, h: Int, fps: Int): Int {
        val full = 1920.0 * 1080 * 60
        return maxOf(2_000_000, (12_000_000 * (w.toDouble() * h * fps / full)).toInt().coerceAtMost(12_000_000))
    }
}

/**
 * The video bitrate, following the Wi-Fi: down by 30% (at most once a second) when the
 * send queue backs up, back up by 15% every 5 s once it's been calm for 10 s.
 */
class CastRate(val max: Int, val min: Int = minOf(2_000_000, max)) {
    var rate = max
        private set
    private var lastDrop = Long.MIN_VALUE / 2
    private var lastRaise = Long.MIN_VALUE / 2

    /** The queue backed up: the new rate, or null if unchanged. */
    fun congested(now: Long): Int? {
        if (now - lastDrop < 1_000) return null
        lastDrop = now
        return change(maxOf(min, rate * 7 / 10))
    }

    /** Called now and then: the new rate if it's time to go back up, else null. */
    fun tick(now: Long): Int? {
        if (rate >= max || now - lastDrop < 10_000 || now - lastRaise < 5_000) return null
        lastRaise = now
        return change(minOf(max, (rate.toLong() * 115 / 100).toInt()))
    }

    private fun change(r: Int): Int? = if (r == rate) null else { rate = r; r }
}

/**
 * Packets waiting to go to the laptop. When the Wi-Fi can't keep up, queued video is
 * thrown away and new video is skipped until the next key frame (a picture that doesn't
 * need the ones before it), so the laptop jumps to now instead of lagging further.
 * Codec configs, size changes and sound are kept.
 */
class CastQueue(private val limit: Int = 45) {
    class Item(val kind: Int, val flags: Int, val time: Long, val data: ByteArray)

    private val q = ArrayDeque<Item>()
    private val lock = Object()
    private var waitKey = false
    private var closed = false
    var dropped = 0
        private set

    private fun Item.isPicture() = kind == CastPacket.VIDEO && flags and CastPacket.CONFIG == 0

    /** Adds [p]. false means we're behind: ask the encoder for a key frame and lower the rate. */
    fun offer(p: Item): Boolean = synchronized(lock) {
        if (closed) return true
        var fine = true
        if (p.isPicture()) {
            val key = p.flags and CastPacket.KEY != 0
            if (q.count { it.isPicture() } >= limit) {
                val before = q.size
                q.removeAll { it.isPicture() }
                dropped += before - q.size
                waitKey = true
                fine = false
            }
            if (waitKey && !key) { dropped++; return false }
            if (key) waitKey = false
        } else if (p.kind == CastPacket.AUDIO && p.flags and CastPacket.CONFIG == 0 && q.size >= limit * 4) {
            q.firstOrNull { it.kind == CastPacket.AUDIO && it.flags and CastPacket.CONFIG == 0 }?.let { q.remove(it); dropped++ }
        }
        q.addLast(p)
        lock.notifyAll()
        fine
    }

    /** The next packet, waiting up to [ms]; null if none came (time for a "still here") or closed. */
    fun take(ms: Long): Item? = synchronized(lock) {
        val until = System.currentTimeMillis() + ms
        while (q.isEmpty() && !closed) {
            val left = until - System.currentTimeMillis()
            if (left <= 0) return null
            lock.wait(left)
        }
        q.removeFirstOrNull()
    }

    fun isEmpty() = synchronized(lock) { q.isEmpty() }
    fun size() = synchronized(lock) { q.size }

    fun close() = synchronized(lock) { closed = true; q.clear(); lock.notifyAll() }
}
