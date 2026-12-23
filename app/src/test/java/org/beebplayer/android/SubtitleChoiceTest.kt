package org.beebplayer.android

import org.junit.Assert.*
import org.junit.Test

class SubtitleChoiceTest {
    @Test fun media3NoneCountsAsOffAlthoughTheTrackTypeStaysEnabled() {
        assertTrue(SubtitleChoice.Key(disabled = false, tracks = emptyList(), languages = listOf("en"), ignored = 0).isOn)
        assertFalse(SubtitleChoice.Key(disabled = true, tracks = emptyList(), languages = listOf("en"), ignored = 0).isOn)
        assertFalse(SubtitleChoice.Key(disabled = false, tracks = emptyList(), languages = emptyList(), ignored = -3).isOn)
    }
}
