package org.beebplayer.android

import org.junit.Assert.*
import org.junit.Test

class AdaptiveStreamingTest {
    private val master = "https://cdn.example/path/master.m3u8?token=demo"

    @Test fun hdTopKeepsMasterUrlAndIgnoresUhd() {
        val text = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=25000000,RESOLUTION=3840x2160\nuhd.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=7000000,RESOLUTION=1920x1080\nhigh.m3u8\n"
        val top = AdaptiveStreaming.hdTop(text, master)!!
        assertEquals(master, top.url)
        assertEquals(1080, top.height)
        assertEquals(7_000_000L, top.bandwidth)
    }

    @Test fun hdTopIsNullForMediaPlaylists() {
        assertNull(AdaptiveStreaming.hdTop("#EXTM3U\n#EXTINF:3.84,\nseg1.ts\n", master))
    }

    @Test fun initialEstimateStartsNearTopOfHdLadder() {
        // AdaptiveTrackSelection uses ~70% of the estimate: start at >= 5 Mbps renditions.
        assertTrue(AdaptiveStreaming.INITIAL_BITRATE_ESTIMATE * 7 / 10 >= 5_000_000)
        assertEquals(1080, AdaptiveStreaming.HD_MAX_HEIGHT)
    }
}
