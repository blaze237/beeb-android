package org.beebplayer.android

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ParallelChannelsTest {
    @Test fun preservesOrderAndFallsBackPerItem() {
        val items = (1..12).toList()
        val result = BbcApi.parallelOrdered(items, 5, 5_000, { -it }) { n ->
            Thread.sleep((13 - n) * 5L) // later items finish first
            if (n == 7) error("schedule unavailable")
            n * 10
        }
        assertEquals(items.map { if (it == 7) -7 else it * 10 }, result)
    }

    @Test fun runsConcurrentlyWithinBound() {
        val running = AtomicInteger(); val peak = AtomicInteger()
        val start = CountDownLatch(3)
        BbcApi.parallelOrdered((1..10).toList(), 3, 5_000, { 0 }) {
            start.countDown(); start.await(2, TimeUnit.SECONDS)
            val now = running.incrementAndGet(); peak.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            Thread.sleep(20); running.decrementAndGet(); it
        }
        assertTrue("peak=${peak.get()}", peak.get() in 2..3)
    }

    @Test fun overallTimeoutFallsBackAndDoesNotHang() {
        val started = System.nanoTime()
        val result = BbcApi.parallelOrdered(listOf(1, 2, 3), 3, 200, { -1 }) { n -> if (n == 2) Thread.sleep(10_000); n }
        assertEquals(listOf(1, -1, 3), result)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 3_000)
    }

    @Test fun emptyInputMakesNoPool() {
        assertEquals(emptyList<Int>(), BbcApi.parallelOrdered(emptyList<Int>(), 4, 1_000, { 0 }) { it })
    }
}
