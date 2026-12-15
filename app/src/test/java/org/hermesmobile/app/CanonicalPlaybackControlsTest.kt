package org.hermesmobile.app

import org.hermesmobile.app.ui.CanonicalPlaybackStatus
import org.junit.Assert.*
import org.junit.Test

class CanonicalPlaybackControlsTest {
    @Test fun onlyPreparedOrPausedAudioAllowsMediaControls() {
        val prepared = setOf(CanonicalPlaybackStatus.Playing, CanonicalPlaybackStatus.Paused)
        for (state in CanonicalPlaybackStatus.entries) {
            assertEquals(state in prepared, state.canControl)
            assertEquals(state in prepared || state == CanonicalPlaybackStatus.Preparing, state.hasPreview)
        }
    }
}
