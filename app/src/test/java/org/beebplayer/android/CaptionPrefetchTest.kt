package org.beebplayer.android

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CaptionPrefetchTest {
    @Test fun reusesSuppliedListingAndRunsOncePerVersion() {
        val calls = AtomicInteger(); val seen = mutableListOf<String?>()
        CaptionPrefetch { v, xml -> calls.incrementAndGet(); synchronized(seen) { seen += xml }; "file:$v" }.use {
            it.start("v1", "<xml/>"); it.start("v1", "<other/>")
            assertEquals("file:v1", it.result("v1"))
        }
        assertEquals(1, calls.get()); assertEquals(listOf<String?>("<xml/>"), seen)
    }

    @Test fun resultStartsMissingVersionWithoutListing() {
        val seen = mutableListOf<String?>()
        CaptionPrefetch { v, xml -> synchronized(seen) { seen += xml }; "file:$v" }.use {
            it.start("v1", "<xml/>")
            assertEquals("file:v2", it.result("v2"))
        }
        assertEquals(listOf<String?>(null), seen.filter { it == null })
    }

    @Test fun failuresBecomeNoCaptions() {
        CaptionPrefetch { _, _ -> error("caption service down") }.use { assertEquals("", it.result("v1")) }
    }

    @Test fun fetchRunsInBackgroundWhileCallerContinues() {
        val release = CountDownLatch(1); val started = CountDownLatch(1)
        CaptionPrefetch { _, _ -> started.countDown(); release.await(5, TimeUnit.SECONDS); "ok" }.use {
            it.start("v1")
            assertEquals(true, started.await(5, TimeUnit.SECONDS)) // start() returned before the fetch finished
            release.countDown()
            assertEquals("ok", it.result("v1"))
        }
    }

    @Test fun slowCaptionsAreGivenUpAndCancelled() {
        val cancelled = CountDownLatch(1)
        CaptionPrefetch(waitMs = 100) { _, _ ->
            try { Thread.sleep(30_000) } catch (e: InterruptedException) { cancelled.countDown() }
            "late"
        }.use {
            val began = System.nanoTime()
            assertEquals("", it.result("v1"))
            assertEquals(true, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) < 5_000)
            assertEquals(true, cancelled.await(5, TimeUnit.SECONDS))
        }
    }
}
