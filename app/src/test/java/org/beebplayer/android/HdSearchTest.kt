package org.beebplayer.android

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HdSearchTest {
    private val confirmed = HdProbe(confirmed = true)
    private fun low(url: String, height: Int, bandwidth: Long = 1) = HdProbe(no1080 = true, fallback = Variant(url, height, bandwidth))
    private fun master(task: HdPlan.Task?) = task as HdPlan.Master
    private fun listing(task: HdPlan.Task?) = task as HdPlan.Listing

    // ---- Order (pure) ----
    @Test fun asksOnlyThePreferredListingAndOneCdnFirst() {
        val plan = HdPlan(4)
        val first = listing(plan.next(0)); assertEquals(0, first.index); assertNull(plan.next(0))
        plan.listed(first, listOf("https://a/x.m3u8?t=1", "https://b/x.m3u8?t=2", "https://a/y.m3u8"), 100)
        val x = master(plan.next(100)); val y = master(plan.next(100))
        assertEquals("https://a/x.m3u8?t=1", x.url); assertEquals("https://a/y.m3u8", y.url)
        assertNull(plan.next(100)) // neither the other CDN nor the other listings
        plan.probed(x, confirmed, 200)
        assertEquals(x.url, plan.outcome(200)!!.url)
    }

    @Test fun otherCdnsAreSkippedOnceTheRenditionIsKnownToLack1080() {
        val plan = HdPlan(2)
        plan.listed(listing(plan.next(0)), listOf("https://a/x.m3u8", "https://b/x.m3u8"), 0)
        val x = master(plan.next(0)); plan.probed(x, low(x.url, 720), 10)
        val other = listing(plan.next(10)); assertEquals(1, other.index)
        plan.listed(other, listOf("https://a/x.m3u8", "https://c/x.m3u8?z"), 20)
        assertNull(plan.next(20))
        assertEquals(x.url, plan.outcome(20)!!.url)
    }

    @Test fun otherCdnIsTriedWhenTheFirstFailsOrIsSlow() {
        val failed = HdPlan(1)
        failed.listed(listing(failed.next(0)), listOf("https://a/x", "https://b/x"), 0)
        failed.probed(master(failed.next(0)), HdProbe(), 10)
        assertEquals("https://b/x", master(failed.next(10)).url)
        val slow = HdPlan(1)
        slow.listed(listing(slow.next(0)), listOf("https://a/x", "https://b/x"), 0)
        slow.next(0); assertNull(slow.next(HdPlan.HEDGE_MS - 1))
        val b = master(slow.next(HdPlan.HEDGE_MS)); assertEquals("https://b/x", b.url)
        slow.probed(b, confirmed, 1_600)
        assertNull("a preferred master gets a moment", slow.outcome(1_600))
        assertEquals(b.url, slow.outcome(1_600 + HdPlan.GRACE_MS)!!.url)
    }

    @Test fun preferredMasterWinsWhenBothAreConfirmed() {
        val plan = HdPlan(1)
        plan.listed(listing(plan.next(0)), listOf("https://a/x", "https://a/y"), 0)
        val x = master(plan.next(0)); val y = master(plan.next(0))
        plan.probed(y, confirmed, 10); assertNull(plan.outcome(10))
        plan.probed(x, confirmed, 50); assertEquals(x.url, plan.outcome(50)!!.url)
    }

    @Test fun fallbackIsTallestThenFastestThenFirstAndShakyComesLast() {
        val plan = HdPlan(1)
        plan.listed(listing(plan.next(0)), listOf("https://a/1", "https://a/2", "https://a/3", "https://a/4"), 0)
        val m = List(4) { master(plan.next(0)) }
        plan.probed(m[0], HdProbe(fallback = Variant("shaky", 1080, 9), shaky = true), 1)
        plan.probed(m[1], low("m2", 720, 3), 1); plan.probed(m[2], low("m3", 720, 5), 1)
        assertNull(plan.outcome(1)) // the last may still have 1080p
        assertEquals("m3", plan.outcome(1 + HdPlan.STRAGGLER_MS)!!.url)
        plan.probed(m[3], low("m4", 720, 5), 2)
        assertEquals("m3", plan.outcome(2)!!.url)
    }

    @Test fun nothingAnywhereEndsTheSearch() {
        val plan = HdPlan(2)
        plan.listed(listing(plan.next(0)), emptyList(), 0); plan.listed(listing(plan.next(0)), emptyList(), 0)
        assertNull(plan.next(0)); val end = plan.outcome(0); assertNotNull(end); assertNull(end!!.url)
    }

    // ---- Probe ----
    private val ladder = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=5,RESOLUTION=1920x1080\nhd.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2,RESOLUTION=960x540\nsd.m3u8\n"
    @Test fun probeReadsMasters() {
        val url = "https://a/m.m3u8"
        assertTrue(BbcApi.probeHd(url) { if (it == url) ladder else "#EXTM3U\n#EXTINF:4,\n1.ts" }.confirmed)
        val broken = BbcApi.probeHd(url) { if (it == url) ladder else error("HTTP 404") }
        assertTrue(broken.shaky && !broken.confirmed && !broken.no1080); assertEquals(url, broken.fallback!!.url)
        val sd = BbcApi.probeHd(url) { ladder.replace("1920x1080", "1280x720") }
        assertTrue(sd.no1080 && !sd.confirmed); assertEquals(720, sd.fallback!!.height)
        assertTrue(BbcApi.probeHd(url) { "#EXTM3U\n#EXTINF:4,\n1.ts" }.confirmed)
        assertEquals(HdProbe(), BbcApi.probeHd(url) { "<html>" })
    }

    // ---- Runner ----
    @Test fun boundsParallelismAndFindsLate1080() {
        val running = AtomicInteger(); val peak = AtomicInteger(); val listings = CopyOnWriteArrayList<Int>()
        val search = HdSearch(4, { i -> if (i == 0) error("HTTP 503") else List(5) { "https://h$i/$i-$it" } }, { url ->
            peak.accumulateAndGet(running.incrementAndGet(), ::maxOf); Thread.sleep(15); running.decrementAndGet()
            if (url.endsWith("/3-4")) confirmed else low(url, 720)
        }, { listings += it })
        assertEquals("https://h3/3-4", search.run())
        assertTrue("peak=${peak.get()}", peak.get() in 2..4)
        assertEquals("the best listing that loaded, once", listOf(1), listings)
    }

    @Test fun hangingServerDoesNotHoldUpAnotherCdnAndThreadsEnd() {
        val interrupted = CountDownLatch(1)
        val search = HdSearch(1, { listOf("https://slow/x", "https://fast/x") }, { url ->
            if (url.contains("slow")) try { Thread.sleep(30_000) } catch (e: InterruptedException) { interrupted.countDown(); throw e }
            confirmed
        })
        val began = System.nanoTime()
        assertEquals("https://fast/x", search.run())
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - began) < 10)
        assertTrue(interrupted.await(5, TimeUnit.SECONDS))
    }

    @Test fun interruptingTheCallerCancelsWork() {
        val started = CountDownLatch(1); val interrupted = CountDownLatch(1); val ended = CountDownLatch(1)
        val caller = Thread {
            try { HdSearch(1, { started.countDown(); try { Thread.sleep(30_000) } finally { interrupted.countDown() }; emptyList() }, { HdProbe() }).run() }
            catch (_: InterruptedException) { ended.countDown() }
        }
        caller.start(); assertTrue(started.await(5, TimeUnit.SECONDS)); caller.interrupt()
        assertTrue(ended.await(5, TimeUnit.SECONDS)); assertTrue(interrupted.await(5, TimeUnit.SECONDS))
    }

    @Test fun reportsWhyNothingWasFound() {
        val search = HdSearch(2, { error("HTTP 403") }, { HdProbe() })
        assertNull(search.run()); assertEquals("HTTP 403", search.lastError?.message)
    }
}
