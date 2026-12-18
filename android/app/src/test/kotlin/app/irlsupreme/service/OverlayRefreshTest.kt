package app.irlsupreme.service

import org.junit.Assert.*
import org.junit.Test

class OverlayRefreshTest {
    @Test fun logoAndHiddenChatIgnoreEmotes() {
        assertFalse(OverlayRefresh.chatVisible(false, false, false))
        assertFalse(OverlayRefresh.chatVisible(true, true, false))
        assertTrue(OverlayRefresh.chatVisible(false, true, true))
        assertTrue(OverlayRefresh.chatVisible(true, false, false))
        assertEquals(300L, OverlayRefresh.interval(1, 300))
        assertEquals(5000L, OverlayRefresh.interval(2, 300))
    }
}
