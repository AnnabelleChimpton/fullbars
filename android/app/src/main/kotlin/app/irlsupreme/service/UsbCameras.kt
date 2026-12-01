package app.irlsupreme.service

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper

/**
 * USB cameras (webcams, HDMI capture adapters) through Android's own external camera support, for Settings › Camera.
 * The engine opens them like any other camera ([app.irlsupreme.engine.Facing.USB]); this only says whether the phone
 * offers them and whether one is plugged in now.
 */
object UsbCameras {
    /** The phone says it supports USB cameras. Some may work without saying so, so a plugged-in one counts too. */
    fun supported(ctx: Context): Boolean =
        ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_EXTERNAL) || pluggedIn(ctx)

    /** A USB camera is plugged in and Android lists it. */
    fun pluggedIn(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(CameraManager::class.java)
        cm.cameraIdList.any { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL }
    }.getOrDefault(false)

    /** Calls [onChange] with [pluggedIn] now and whenever cameras come or go, on the main thread; returns the undo. */
    fun watch(ctx: Context, onChange: (Boolean) -> Unit): () -> Unit {
        val cm = ctx.getSystemService(CameraManager::class.java) ?: return {}
        val cb = object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) = onChange(pluggedIn(ctx))
            override fun onCameraUnavailable(cameraId: String) = onChange(pluggedIn(ctx))
        }
        onChange(pluggedIn(ctx))
        runCatching { cm.registerAvailabilityCallback(cb, Handler(Looper.getMainLooper())) }
        return { runCatching { cm.unregisterAvailabilityCallback(cb) } }
    }
}
