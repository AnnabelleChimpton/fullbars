package app.irlsupreme.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalEndpointTest {
    @Test fun localServersRequestNearbyAccess() {
        for (host in listOf("192.168.4.1", "10.0.0.1", "172.31.0.2", "[fd12::1]", "fe80::1%wlan0", "brb", "BRB.local.")) {
            assertTrue(host, localEndpoint(host))
        }
    }

    @Test fun publicServersDoNotRequireNearbyAccess() {
        for (host in listOf("ingest.global-contribute.live-video.net", "brb.example.net", "172.32.0.1", "2001:db8::1")) {
            assertFalse(host, localEndpoint(host))
        }
    }
}
