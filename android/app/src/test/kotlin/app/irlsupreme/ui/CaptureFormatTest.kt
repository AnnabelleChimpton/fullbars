package app.irlsupreme.ui

import app.irlsupreme.engine.Facing
import app.irlsupreme.service.ExternalCamera
import org.junit.Assert.*
import org.junit.Test

class CaptureFormatTest {
    private val back = CaptureFormat(ExternalCamera.Kind.PHONE, Facing.BACK, 1920, 1080)

    @Test fun staleProbeCannotEnable60ForAnotherFormat() {
        val result = back to true
        assertEquals(true, back.supportFrom(result))
        assertNull(back.copy(facing = Facing.FRONT).supportFrom(result))
        assertNull(back.copy(width = 1080, height = 1920).supportFrom(result))
        assertNull(back.copy(width = 1280, height = 720).supportFrom(result))
    }

    @Test fun externalCameraAlwaysRequests30EvenAfterSuccessfulPhoneProbe() {
        for (kind in listOf(ExternalCamera.Kind.RTMP, ExternalCamera.Kind.POCKET)) {
            val external = back.copy(kind = kind)
            assertEquals(false, external.supportFrom(back to true))
            assertEquals(30, external.requestedFps(60))
        }
        assertEquals(60, back.requestedFps(60))
        assertEquals(30, back.requestedFps(30))
    }
}
