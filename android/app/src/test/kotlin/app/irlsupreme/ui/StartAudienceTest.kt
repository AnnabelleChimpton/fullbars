package app.irlsupreme.ui

import org.junit.Assert.*
import org.junit.Test

class StartAudienceTest {
    @Test fun privateTestRejectsCustomForwarders() {
        assertTrue(StartAudience.twitchIngest(DEFAULT_INGEST))
        assertTrue(StartAudience.twitchIngest("rtmps://live.twitch.tv/app"))
        assertFalse(StartAudience.twitchIngest("rtmps://live.twitch.tv.other.invalid/app"))
        assertFalse(StartAudience.twitchIngest("rtmps://other.invalid/app"))
    }

    @Test fun lateToggleCannotChangeUrlOrLabel() {
        for (initial in listOf(true, false)) {
            var selected = initial
            val start = StartAudience(selected)
            val publicUrl = "rtmps://example.invalid/app/key"
            val prepared = publicUrl + if (selected) "?bandwidthtest=true" else ""
            selected = !selected
            assertNotEquals(selected, start.test)
            assertEquals(start.checked(prepared), start.keyUrl("rtmps://example.invalid/app", "key"))
            assertTrue(runCatching { StartAudience(selected).checked(prepared) }.isFailure)
            assertTrue(runCatching { start.keyUrl("rtmps://example.invalid/app", "key#fragment") }.isFailure)
        }
    }
}
