package com.nikhil.lanshare

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class CastCoreTest {
    // ---- size ----

    @Test fun portraitPhoneFitsFullHd() {
        assertEquals(864 to 1920, CastMath.fit(1080, 2400, 1920)) // 20:9 phone, upright
        assertEquals(1920 to 864, CastMath.fit(2400, 1080, 1920)) // turned
    }

    @Test fun smallScreenIsNotEnlarged() {
        assertEquals(720 to 1280, CastMath.fit(720, 1280, 1920))
    }

    @Test fun shortSideLimitAlsoApplies() {
        assertEquals(1440 to 1080, CastMath.fit(2048, 1536, 1920)) // 4:3 tablet: 1080 tall, not 1440
    }

    @Test fun sidesAreAligned() {
        val (w, h) = CastMath.fit(1080, 2340, 1920, align = 16)
        assertEquals(0, w % 16); assertEquals(0, h % 16)
        assertTrue(h <= 1920 && w <= 1080)
        val (w2, h2) = CastMath.fit(1081, 2401, 1920)
        assertEquals(0, w2 % 2); assertEquals(0, h2 % 2)
    }

    @Test fun choosesBestSupported() {
        assertEquals(Triple(864, 1920, 60), CastMath.choose(1080, 2400, 2) { _, _, _ -> true })
        // An encoder limited to 1088 lines (common): portrait 1920 tall won't do, so the size drops until it fits.
        val limited = CastMath.choose(1080, 2400, 2) { w, h, fps -> maxOf(w, h) <= 1920 && minOf(w, h) <= 1088 && h <= 1088 * 2 && fps <= 60 && h <= 1280 }
        assertEquals(Triple(576, 1280, 60), limited)
        // 60 fps not possible at full size → 30 at full size beats 60 at a smaller one.
        assertEquals(Triple(864, 1920, 30), CastMath.choose(1080, 2400, 2) { _, _, fps -> fps == 30 })
        assertNull(CastMath.choose(1080, 2400, 2) { _, _, _ -> false })
    }

    @Test fun bitrateScalesWithPicture() {
        assertEquals(12_000_000, CastMath.bitrate(1920, 1080, 60))
        assertEquals(9_600_000, CastMath.bitrate(864, 1920, 60)) // 80% of the pixels
        assertEquals(2_000_000, CastMath.bitrate(320, 240, 30))
        assertTrue(CastMath.bitrate(4000, 4000, 60) <= 12_000_000)
    }

    // ---- packets ----

    @Test fun headerMatchesProtocol() {
        val h = CastPacket.header(CastPacket.VIDEO, CastPacket.KEY or CastPacket.CONFIG, 0x00010203, 0x1122334455667788)
        assertEquals(CastPacket.HEADER, h.size)
        val b = ByteBuffer.wrap(h)
        assertEquals(1, b.get().toInt()); assertEquals(3, b.get().toInt())
        assertEquals(0x00010203, b.int); assertEquals(0x1122334455667788, b.long)
        assertArrayEquals("{\"w\":864,\"h\":1920}".toByteArray(), CastPacket.size(864, 1920))
    }

    @Test(expected = IllegalArgumentException::class) fun tooLargeRefused() {
        CastPacket.header(CastPacket.VIDEO, 0, CastPacket.MAX_PAYLOAD + 1, 0)
    }

    // ---- rate ----

    @Test fun rateDropsOnCongestionAndRecovers() {
        val r = CastRate(10_000_000)
        assertEquals(7_000_000, r.congested(1_000))
        assertNull(r.congested(1_500)) // at most once a second
        assertEquals(4_900_000, r.congested(2_000))
        assertNull(r.tick(5_000)) // not calm for 10 s yet
        assertEquals(5_635_000, r.tick(12_000))
        assertNull(r.tick(14_000)) // 5 s between raises
        var now = 17_000L
        while (r.rate < r.max) { r.tick(now); now += 5_000 }
        assertEquals(10_000_000, r.rate)
        assertNull(r.tick(now + 60_000))
        repeat(20) { r.congested(100_000L + it * 1_000) }
        assertEquals(2_000_000, r.rate) // never below the floor
    }

    // ---- queue ----

    private fun v(flags: Int, t: Long = 0) = CastQueue.Item(CastPacket.VIDEO, flags, t, ByteArray(10))
    private fun a(t: Long = 0) = CastQueue.Item(CastPacket.AUDIO, 0, t, ByteArray(10))

    @Test fun queueKeepsOrder() {
        val q = CastQueue(5)
        assertTrue(q.offer(v(CastPacket.CONFIG, 0))); assertTrue(q.offer(v(CastPacket.KEY, 1))); assertTrue(q.offer(a(2)))
        assertEquals(0L, q.take(0)!!.time); assertEquals(1L, q.take(0)!!.time); assertEquals(2L, q.take(0)!!.time)
        assertNull(q.take(10))
    }

    @Test fun behindDropsVideoUntilKeyFrame() {
        val q = CastQueue(3)
        q.offer(v(CastPacket.CONFIG)); q.offer(v(CastPacket.KEY, 1)); q.offer(a(2)); q.offer(v(0, 3)); q.offer(v(0, 4))
        assertFalse(q.offer(v(0, 5))) // 3 pictures waiting: behind
        assertEquals(2, q.size()) // the config and the sound stay
        assertFalse(q.offer(v(0, 6))) // still skipping until a key frame
        assertTrue(q.offer(a(7)))
        assertTrue(q.offer(v(CastPacket.KEY, 8)))
        assertTrue(q.offer(v(0, 9)))
        val kinds = generateSequence { q.take(0) }.map { it.time }.toList()
        assertEquals(listOf(0L, 2L, 7L, 8L, 9L), kinds)
        assertEquals(5, q.dropped)
    }

    @Test fun keyFrameWhenFullStillGoesIn() {
        val q = CastQueue(2)
        q.offer(v(CastPacket.KEY, 1)); q.offer(v(0, 2))
        assertFalse(q.offer(v(CastPacket.KEY, 3))) // reports behind, but the key frame itself is kept
        assertEquals(listOf(3L), generateSequence { q.take(0) }.map { it.time }.toList())
        assertTrue(q.offer(v(0, 4)))
    }

    @Test fun soundIsBoundedToo() {
        val q = CastQueue(2)
        repeat(20) { q.offer(a(it.toLong())) }
        assertEquals(8, q.size())
        assertEquals(12L, q.take(0)!!.time) // the oldest went
    }

    @Test fun closeWakesTheSender() {
        val q = CastQueue()
        val t = Thread { Thread.sleep(100); q.close() }.apply { start() }
        val start = System.currentTimeMillis()
        assertNull(q.take(5_000))
        assertTrue(System.currentTimeMillis() - start < 2_000)
        t.join()
        assertTrue(q.offer(v(0))); assertEquals(0, q.size()) // ignored once closed
    }
}
