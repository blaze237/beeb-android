package org.beebplayer.android

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/** Needs a device: Media3 normalises languages with platform classes. */
@RunWith(AndroidJUnit4::class)
class SubtitleChoiceDeviceTest {
    private val base = TrackSelectionParameters.Builder().build()
    private val on = SubtitleChoice.set(base, true, "en")
    private val off = SubtitleChoice.set(base, false, "en")
    // What Media3's subtitle menu does for "None".
    private fun none(p: TrackSelectionParameters) = p.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
        .setIgnoredTextSelectionFlags(C.SELECTION_FLAG_FORCED.inv()).setPreferredTextLanguage(null).build()

    @Test fun recognisesOnOffAndMedia3None() {
        assertTrue(SubtitleChoice.isOn(on))
        assertFalse(SubtitleChoice.isOn(off))
        assertFalse(SubtitleChoice.isOn(none(on)))
        assertNotEquals(SubtitleChoice.key(on), SubtitleChoice.key(none(on)))
        assertEquals(SubtitleChoice.key(on), SubtitleChoice.key(SubtitleChoice.set(none(on), true, "en")))
    }

    @Test fun audioAndVideoChangesAreNotSubtitleChoices() {
        val changed = on.buildUpon().setPreferredAudioLanguage("cy").setMaxVideoSize(1280, 720).build()
        assertEquals(SubtitleChoice.key(on), SubtitleChoice.key(changed))
    }

    @Test fun restoreBringsBackSubtitlesOnly() {
        val current = on.buildUpon().setPreferredAudioLanguage("cy").build()
        val restored = SubtitleChoice.restore(current, off)
        assertEquals(SubtitleChoice.key(off), SubtitleChoice.key(restored))
        assertEquals(listOf("cy"), restored.preferredAudioLanguages.toList())
    }

    @Test fun pickedTrackCountsAsOn() {
        val group = TrackGroup(Format.Builder().setSampleMimeType("text/vtt").build())
        val picked = off.buildUpon().setOverrideForType(TrackSelectionOverride(group, 0)).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        assertTrue(SubtitleChoice.isOn(picked))
        assertNotEquals(SubtitleChoice.key(off), SubtitleChoice.key(picked))
    }
}
