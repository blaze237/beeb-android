// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi

/** The subtitle part of Media3's track selection, kept apart from audio and video choices. */
@OptIn(UnstableApi::class)
internal object SubtitleChoice {
    /** Equal keys mean nothing about subtitles changed. */
    data class Key(val disabled: Boolean, val tracks: List<TrackSelectionOverride>, val languages: List<String>, val ignored: Int) {
        /** Media3's "None" leaves the track type enabled and merely clears the language and the chosen track. */
        val isOn get() = !disabled && (tracks.isNotEmpty() || languages.isNotEmpty())
    }

    fun key(p: TrackSelectionParameters) =
        Key(C.TRACK_TYPE_TEXT in p.disabledTrackTypes, textOverrides(p), p.preferredTextLanguages, p.ignoredTextSelectionFlags)

    fun isOn(p: TrackSelectionParameters): Boolean = key(p).isOn

    fun set(p: TrackSelectionParameters, on: Boolean, language: String): TrackSelectionParameters = p.buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        .setIgnoredTextSelectionFlags(0)
        .setPreferredTextLanguage(if (on) language else null)
        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !on)
        .build()

    /** [current] with the subtitle settings of [original]; audio and video choices made since are kept. */
    fun restore(current: TrackSelectionParameters, original: TrackSelectionParameters): TrackSelectionParameters = current.buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        .apply { textOverrides(original).forEach { addOverride(it) } }
        .setIgnoredTextSelectionFlags(original.ignoredTextSelectionFlags)
        .setPreferredTextLanguages(*original.preferredTextLanguages.toTypedArray())
        .setSelectUndeterminedTextLanguage(original.selectUndeterminedTextLanguage)
        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, C.TRACK_TYPE_TEXT in original.disabledTrackTypes)
        .build()

    private fun textOverrides(p: TrackSelectionParameters) = p.overrides.values.filter { it.type == C.TRACK_TYPE_TEXT }
}
