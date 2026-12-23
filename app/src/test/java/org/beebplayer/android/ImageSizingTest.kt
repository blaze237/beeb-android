package org.beebplayer.android

import org.junit.Assert.*
import org.junit.Test

class ImageSizingTest {
    @Test fun sampleSizeKeepsAtLeastRequestedSize() {
        assertEquals(1, ImageSizing.sampleSize(1920, 1080, 1920, 1080))
        assertEquals(1, ImageSizing.sampleSize(1920, 1080, 1200, 675))
        assertEquals(2, ImageSizing.sampleSize(1920, 1080, 960, 540))
        assertEquals(2, ImageSizing.sampleSize(1920, 1080, 600, 338))
        assertEquals(4, ImageSizing.sampleSize(1920, 1080, 480, 270))
        assertEquals(1, ImageSizing.sampleSize(640, 360, 400, 225))
    }

    @Test fun sampleSizeRespectsBothDimensions() {
        // A tall, narrow target still needs the full source height.
        assertEquals(1, ImageSizing.sampleSize(1920, 1080, 200, 1080))
        assertEquals(2, ImageSizing.sampleSize(1920, 1080, 200, 540))
    }

    @Test fun sampleSizeUnknownDimensionsDecodeFull() {
        assertEquals(1, ImageSizing.sampleSize(0, 0, 100, 100))
        assertEquals(1, ImageSizing.sampleSize(1920, 1080, 0, 0))
        assertEquals(1, ImageSizing.sampleSize(1920, 1080, -1, 540))
    }

    @Test fun nearViewportIncludesPrefetchMargin() {
        assertTrue(ImageSizing.nearViewport(100, 100, 300, 170, 1920, 1080, 0, 0))
        assertFalse(ImageSizing.nearViewport(2000, 100, 300, 170, 1920, 1080, 0, 0))
        assertTrue(ImageSizing.nearViewport(2000, 100, 300, 170, 1920, 1080, 960, 540))
        assertFalse(ImageSizing.nearViewport(3000, 100, 300, 170, 1920, 1080, 960, 540))
        assertTrue(ImageSizing.nearViewport(100, -600, 300, 170, 1920, 1080, 960, 540))
        assertFalse(ImageSizing.nearViewport(100, -800, 300, 170, 1920, 1080, 960, 540))
    }

    @Test fun nearViewportRejectsUnlaidOutViews() {
        assertFalse(ImageSizing.nearViewport(0, 0, 0, 0, 1920, 1080, 960, 540))
        assertFalse(ImageSizing.nearViewport(0, 0, 300, 170, 0, 0, 960, 540))
    }

    @Test fun cacheBudgetIsAnEighthOfHeapClamped() {
        assertEquals(24 * 1024, ImageSizing.cacheKiB(192))
        assertEquals(32 * 1024, ImageSizing.cacheKiB(256))
        assertEquals(8 * 1024, ImageSizing.cacheKiB(32))
        assertEquals(64 * 1024, ImageSizing.cacheKiB(1024))
    }

    @Test fun memoryPressureTrimsInSteps() {
        assertEquals(1000, ImageSizing.keepKiB(5, 1000)) // RUNNING_MODERATE
        assertEquals(500, ImageSizing.keepKiB(10, 1000)) // RUNNING_LOW
        assertEquals(0, ImageSizing.keepKiB(15, 1000)) // RUNNING_CRITICAL
        assertEquals(250, ImageSizing.keepKiB(20, 1000)) // UI_HIDDEN
        for (level in listOf(40, 60, 80)) assertEquals(0, ImageSizing.keepKiB(level, 1000))
    }

    @Test fun failuresExpire() {
        var now = 0L; val failed = FailedUrls(60) { now }
        failed.add("a"); now = 59; assertEquals(true, failed.contains("a"))
        failed.add("b"); now = 60; assertEquals(false, failed.contains("a")); assertEquals(true, failed.contains("b"))
        assertEquals(true, failed.remove("b")); assertEquals(false, failed.remove("b"))
        failed.add("c"); failed.clear(); assertEquals(false, failed.contains("c"))
    }
}
