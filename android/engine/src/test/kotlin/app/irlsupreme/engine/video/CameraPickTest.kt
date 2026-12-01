package app.irlsupreme.engine.video

import app.irlsupreme.engine.Facing
import app.irlsupreme.engine.video.CameraPolicy.LENS_BACK
import app.irlsupreme.engine.video.CameraPolicy.LENS_EXTERNAL
import app.irlsupreme.engine.video.CameraPolicy.LENS_FRONT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraPickTest {
    private val phone = listOf("0" to LENS_BACK, "1" to LENS_FRONT)
    private val withUsb = phone + ("20" to LENS_EXTERNAL)

    @Test fun `back and front pick their own camera`() {
        assertEquals("0", CameraPolicy.pickCamera(Facing.BACK, withUsb))
        assertEquals("1", CameraPolicy.pickCamera(Facing.FRONT, withUsb))
    }

    @Test fun `USB picks the plugged-in camera`() {
        assertEquals("20", CameraPolicy.pickCamera(Facing.USB, withUsb))
    }

    @Test fun `USB with nothing plugged in, or one that keeps failing, is the back camera`() {
        assertEquals("0", CameraPolicy.pickCamera(Facing.USB, phone))
        assertEquals("0", CameraPolicy.pickCamera(Facing.USB, withUsb, usbUsable = false))
    }

    @Test fun `a missing front camera falls back to the back one, never to a USB camera`() {
        val backOnly = listOf("20" to LENS_EXTERNAL, "0" to LENS_BACK)
        assertEquals("0", CameraPolicy.pickCamera(Facing.FRONT, backOnly))
        // No back camera either: any built-in one, still not the USB camera.
        val frontOnly = listOf("20" to LENS_EXTERNAL, "1" to LENS_FRONT)
        assertEquals("1", CameraPolicy.pickCamera(Facing.BACK, frontOnly))
    }

    @Test fun `a phone with only a USB camera opens nothing for back or front`() {
        assertNull(CameraPolicy.pickCamera(Facing.BACK, listOf("20" to LENS_EXTERNAL)))
        assertEquals("20", CameraPolicy.pickCamera(Facing.USB, listOf("20" to LENS_EXTERNAL)))
    }

    @Test fun `lens facing maps to the app's cameras`() {
        assertEquals(Facing.BACK, CameraPolicy.facingOf(LENS_BACK))
        assertEquals(Facing.FRONT, CameraPolicy.facingOf(LENS_FRONT))
        assertEquals(Facing.USB, CameraPolicy.facingOf(LENS_EXTERNAL))
        assertEquals(Facing.BACK, CameraPolicy.facingOf(null))
    }
}
