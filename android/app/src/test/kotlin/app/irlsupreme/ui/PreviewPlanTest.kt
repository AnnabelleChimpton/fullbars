package app.irlsupreme.ui

import app.irlsupreme.service.BrbPairing
import org.junit.Assert.*
import org.junit.Test

class PreviewPlanTest {
    private val paired = BrbPairing("example.org", 5000, "private-token", "pin", null)
    private fun plan(combine: Boolean, server: BrbPairing? = paired, obs: Boolean = false,
                     key: String = "secret", ingest: String = DEFAULT_INGEST) =
        PreviewPlan(server, combine, obs, false, true, key, ingest, true, 1280, 720, 3500000, 30)

    @Test fun directIgnoresStoredPairingAndObs() {
        val p = plan(false, obs = true)
        assertNull(p.server)
        assertEquals(GoLiveRoute.DIRECT_KEY, p.route)
        assertTrue(p.audience.test)
        assertNull(p.problem())
        assertFalse(p.toString().contains("secret"))
    }

    @Test fun noSilentFallbackToAnotherRoute() {
        assertNotNull(plan(true, server = null).problem())
        assertNotNull(plan(false, key = "").problem())
        for (combine in listOf(false, true)) assertNotNull(plan(combine, ingest = "rtmps://custom.example/app").problem())
    }

    @Test fun obsDoesNotClaimToBeAPrivateTwitchTest() {
        val p = plan(true, obs = true)
        assertEquals(GoLiveRoute.BONDED_OBS, p.route)
        assertFalse(p.audience.test)
        assertSame(paired, p.server)
    }
}
