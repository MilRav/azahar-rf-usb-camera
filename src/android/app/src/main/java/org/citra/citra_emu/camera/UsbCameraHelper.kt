// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv2 or any later version
// Refer to the misc/licenses/gplv2.txt file included.

package org.citra.citra_emu.camera

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.widget.Toast
import androidx.annotation.Keep
import com.serenegiant.usb.Size
import com.serenegiant.usb.USBMonitor
import com.serenegiant.usb.UVCCamera
import com.serenegiant.usb.UVCParam
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.citra.citra_emu.CitraApplication
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.features.settings.model.CitraSettings
import org.citra.citra_emu.features.settings.model.IntSetting
import org.citra.citra_emu.utils.Log

/**
 * A USB (UVC) webcam, talked to directly over USB, for devices whose system does not list USB
 * cameras as cameras (most handhelds: the camera then never shows up as a "Device Camera").
 * It is what a camera setting of "usb" uses (jni/camera/usb_camera.cpp).
 *
 * One webcam serves every 3DS camera set to it: the first capture to start opens it (asking for
 * USB permission the first time, which the emulation thread waits for), and the last to stop
 * closes it. Frames come out of the webcam's preview into an ImageReader, and the newest one is
 * kept for the native side to take (frame()).
 */
// Used in native code.
object UsbCameraHelper {
    private enum class State { CLOSED, OPENING, OPEN }

    // How long a capture waits for the webcam to open, the permission dialog included
    private const val OPEN_TIMEOUT_MS = 60_000L

    // How long the webcam stays open after its last user stops, while the game runs: a game
    // can leave it unused for a while (Face Raiders, between the photo and the play), and the
    // webcam, opened again, may give no more frames. It is closed when emulation stops
    // (closeWhenUnused), and this is only for a game that leaves it be.
    private const val CLOSE_DELAY_MS = 10 * 60_000L

    // How long without a new frame counts as the webcam having stopped, for the log
    private const val STALL_MS = 2_000L

    private val lock = Object()
    private var state = State.CLOSED
    private var users = 0

    // Emulation stopped: close as soon as the last user stops (closeWhenUnused)
    private var closeOnLastStop = false

    // For the log: when the newest frame came, frames since the last report, and whether a
    // stall was told
    private var lastFrameAt = 0L
    private var framesSinceReport = 0
    private var totalFrames = 0L
    private var lastReportAt = 0L
    private var stallLogged = false
    private var lastToastAt = 0L

    // The newest frame: width and height (little-endian ints), then RGBA pixels, tightly packed
    private var latestFrame: ByteArray? = null

    // Everything below is only touched on the camera thread
    private val handler: Handler by lazy {
        val thread = HandlerThread("UsbCamera")
        thread.start()
        Handler(thread.looper)
    }
    private var monitor: USBMonitor? = null
    private var camera: UVCCamera? = null
    private var reader: ImageReader? = null

    /**
     * Starts the webcam for one more user, and waits until it runs. False where there is no USB
     * webcam, the user refused permission, or it could not be opened; the caller then does not
     * count as a user, and does not call stop().
     */
    @Suppress("unused")
    @Keep
    @JvmStatic
    fun start(): Boolean {
        synchronized(lock) {
            users++
            closeOnLastStop = false
            if (state == State.CLOSED) {
                state = State.OPENING
                handler.post { openCamera() }
            }
            val deadline = System.currentTimeMillis() + OPEN_TIMEOUT_MS
            while (state == State.OPENING) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) {
                    Log.error("[UsbCamera] Timed out waiting for the USB camera")
                    break
                }
                try {
                    lock.wait(left)
                } catch (ignored: InterruptedException) {
                }
            }
            if (state == State.OPEN) {
                return true
            }
            // Failed: this user is gone again (the native side only stops what started)
            users--
            if (users == 0 && state == State.OPENING) {
                // (timed out: give up on it)
                state = State.CLOSED
                handler.post { closeCamera() }
            }
            return false
        }
    }

    /**
     * One user less. The last one closes the webcam, a moment later: a game that switches from
     * one camera to another (inner to outer) stops one capture and starts the next right away,
     * and the webcam stays open for it.
     */
    @Suppress("unused")
    @Keep
    @JvmStatic
    fun stop() {
        val delay: Long
        synchronized(lock) {
            if (users == 0) {
                return
            }
            users--
            if (users > 0) {
                return
            }
            delay = if (closeOnLastStop) 0L else CLOSE_DELAY_MS
            closeOnLastStop = false
        }
        handler.removeCallbacks(closeIfUnused)
        handler.postDelayed(closeIfUnused, delay)
    }

    /**
     * Emulation stopped: close the webcam now, or as soon as its last user stops (the cameras
     * of the game are destroyed a moment after emulation stops).
     */
    @JvmStatic
    fun closeWhenUnused() {
        synchronized(lock) {
            if (state == State.CLOSED) {
                return
            }
            if (users > 0) {
                closeOnLastStop = true
                return
            }
        }
        handler.removeCallbacks(closeIfUnused)
        handler.post(closeIfUnused)
    }

    // Camera thread
    private val closeIfUnused = Runnable {
        synchronized(lock) {
            if (users > 0 || state != State.OPEN) {
                return@Runnable
            }
            state = State.CLOSED
            latestFrame = null
            lock.notifyAll()
        }
        Log.info("[UsbCamera] Closing the USB camera")
        releaseCamera()
    }

    /**
     * The newest frame (see latestFrame), or null where there is none yet. A copy: the camera
     * thread goes on writing into its own.
     */
    @Suppress("unused")
    @Keep
    @JvmStatic
    fun frame(): ByteArray? {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            if (state == State.OPEN && now - lastFrameAt > STALL_MS && !stallLogged) {
                stallLogged = true
                Log.warning(
                    "[UsbCamera] No new frame from the USB camera for ${now - lastFrameAt} ms"
                )
            }
            return latestFrame?.clone()
        }
    }

    private fun finishOpening(success: Boolean, message: String? = null) {
        if (message != null) {
            Log.warning("[UsbCamera] $message")
            // (a game may try again many times a second: one message is enough)
            val now = System.currentTimeMillis()
            if (now - lastToastAt > 10_000L) {
                lastToastAt = now
                showToast(message)
            }
        }
        synchronized(lock) {
            if (state != State.OPENING) {
                // (given up on while it was opening: closeCamera is already on its way)
                return
            }
            state = if (success) State.OPEN else State.CLOSED
            lock.notifyAll()
        }
        if (!success) {
            releaseCamera()
        }
    }

    private fun showToast(message: String) {
        val activity = NativeLibrary.sEmulationActivity.get() ?: return
        activity.runOnUiThread {
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
        }
    }

    // Whether a USB device is a webcam: one with a video interface
    private fun isUvcDevice(device: UsbDevice): Boolean {
        if (device.deviceClass == UsbConstants.USB_CLASS_VIDEO) {
            return true
        }
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_VIDEO) {
                return true
            }
        }
        return false
    }

    // Camera thread
    private fun openCamera() {
        // (what a close that came too late left behind)
        releaseCamera()
        val context = CitraApplication.appContext
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager?
        val device = usbManager?.deviceList?.values?.firstOrNull { isUvcDevice(it) }
        if (device == null) {
            finishOpening(false, "No USB camera found. Plug it in and start the camera again.")
            return
        }
        Log.info(
            "[UsbCamera] Using ${device.productName ?: device.deviceName} " +
                String.format("(%04x:%04x)", device.vendorId, device.productId)
        )

        val listener = object : USBMonitor.OnDeviceConnectListener {
            override fun onAttach(device: UsbDevice) {}
            override fun onDetach(device: UsbDevice) {
                synchronized(lock) {
                    latestFrame = null
                }
            }

            override fun onDeviceOpen(
                device: UsbDevice,
                ctrlBlock: USBMonitor.UsbControlBlock,
                createNew: Boolean
            ) {
                startPreview(ctrlBlock)
            }

            override fun onDeviceClose(device: UsbDevice, ctrlBlock: USBMonitor.UsbControlBlock) {}

            override fun onCancel(device: UsbDevice) {
                finishOpening(false, "USB camera permission was not given")
            }

            override fun onError(device: UsbDevice, e: USBMonitor.USBException) {
                finishOpening(false, "Could not open the USB camera: ${e.message}")
            }
        }
        try {
            val usbMonitor = USBMonitor(context, listener, handler)
            monitor = usbMonitor
            usbMonitor.register()
            // Opens the device right away if permission was given before, or asks the user
            // first (the answer comes to the listener)
            usbMonitor.requestPermission(device)
        } catch (e: Throwable) {
            Log.error("[UsbCamera] Could not ask for the USB camera: $e")
            finishOpening(false, "Could not open the USB camera: ${e.message}")
        }
    }

    // The size to ask the webcam for: the one chosen in the settings (USB_CAMERA_SIZE), or the
    // nearest the webcam has; or with none chosen, the smallest one of at least 640x480 (the
    // 3DS's biggest), MJPEG first where both kinds have it, or else the biggest it has
    private fun pickSize(sizes: List<Size>, wanted: Int): Size? {
        if (sizes.isEmpty()) {
            return null
        }
        if (wanted > 0) {
            val wantedWidth = wanted / 10000
            val wantedHeight = wanted % 10000
            val mjpegFirst = compareBy<Size> {
                if (it.type ==
                    UVCCamera.UVC_VS_FRAME_MJPEG
                ) {
                    0
                } else {
                    1
                }
            }
            val exact = sizes.filter { it.width == wantedWidth && it.height == wantedHeight }
            if (exact.isNotEmpty()) {
                return exact.minWith(mjpegFirst)
            }
            val wantedArea = wantedWidth.toLong() * wantedHeight
            val nearest = sizes.minWith(
                compareBy<Size> { abs(it.width.toLong() * it.height - wantedArea) }
                    .thenBy { abs(it.width * wantedHeight - it.height * wantedWidth) }
                    .then(mjpegFirst)
            )
            showToast(
                "The USB camera has no ${wantedWidth}x$wantedHeight: using " +
                    "${nearest.width}x${nearest.height}"
            )
            return nearest
        }
        val bigEnough = sizes.filter { it.width >= 640 && it.height >= 480 }
        if (bigEnough.isNotEmpty()) {
            return bigEnough.minWith(
                compareBy<Size>({ it.width * it.height })
                    .thenBy { if (it.type == UVCCamera.UVC_VS_FRAME_MJPEG) 0 else 1 }
            )
        }
        return sizes.maxByOrNull { it.width * it.height }
    }

    // The frame rate to ask for: the one chosen in the settings (USB_CAMERA_FPS), or the nearest
    // the webcam has at that size; or with none chosen, the size's own
    private fun pickFps(size: Size, wanted: Int): Int {
        val rates = size.fpsList?.filter { it > 0 }.orEmpty()
        if (wanted <= 0 || rates.isEmpty()) {
            return size.fps
        }
        val nearest = rates.minBy { abs(it - wanted) }
        if (nearest != wanted) {
            showToast("The USB camera has no $wanted FPS at this size: using $nearest FPS")
        }
        return nearest
    }

    // Camera thread
    private fun startPreview(ctrlBlock: USBMonitor.UsbControlBlock) {
        synchronized(lock) {
            if (state != State.OPENING) {
                return
            }
        }
        try {
            val uvcCamera = UVCCamera(UVCParam())
            camera = uvcCamera
            val result = uvcCamera.open(ctrlBlock)
            if (result != 0) {
                finishOpening(false, "Could not open the USB camera (error $result)")
                return
            }

            val sizes = uvcCamera.supportedSizeList
            Log.info("[UsbCamera] Supported sizes: $sizes")
            val settings = CitraSettings.activeSettings
            val wantedSize = settings.get(IntSetting.USB_CAMERA_SIZE)
            val wantedFps = settings.get(IntSetting.USB_CAMERA_FPS)
            val size = pickSize(sizes, wantedSize)
            if (size != null) {
                val fps = pickFps(size, wantedFps)
                Log.info(
                    "[UsbCamera] Asking for ${size.width}x${size.height} at $fps FPS " +
                        "(settings: size $wantedSize, $wantedFps FPS)"
                )
                uvcCamera.setPreviewSize(size.width, size.height, size.type, fps)
            }
            val previewSize = uvcCamera.previewSize
            val width = previewSize?.width ?: 640
            val height = previewSize?.height ?: 480
            Log.info("[UsbCamera] Preview size ${width}x$height")

            val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
            reader = imageReader
            imageReader.setOnImageAvailableListener({ r -> takeImage(r) }, handler)

            uvcCamera.setPreviewDisplay(imageReader.surface)
            synchronized(lock) {
                val now = System.currentTimeMillis()
                lastFrameAt = now
                lastReportAt = now
                framesSinceReport = 0
                totalFrames = 0L
                stallLogged = false
            }
            uvcCamera.startPreview()
            finishOpening(true)
        } catch (e: Throwable) {
            // (Throwable: a native library of the UVC library that cannot be loaded throws an
            // Error, which left alone stops the app)
            Log.error("[UsbCamera] Failed to start: $e")
            finishOpening(false, "Could not start the USB camera: ${e.message}")
        }
    }

    // Camera thread
    private fun takeImage(imageReader: ImageReader) {
        val image = try {
            imageReader.acquireLatestImage()
        } catch (e: Throwable) {
            Log.error("[UsbCamera] Could not read a frame: $e")
            null
        } ?: return
        image.use {
            val width = it.width
            val height = it.height
            val plane = it.planes[0]
            val src = plane.buffer
            val rowStride = plane.rowStride
            val rowBytes = width * 4
            val size = 8 + rowBytes * height

            synchronized(lock) {
                if (state != State.OPEN) {
                    return
                }
                var dst = latestFrame
                if (dst == null || dst.size != size) {
                    dst = ByteArray(size)
                    latestFrame = dst
                }
                ByteBuffer.wrap(dst, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(width).putInt(height)
                for (y in 0 until height) {
                    src.position(y * rowStride)
                    src.get(dst, 8 + y * rowBytes, rowBytes)
                }
                val now = System.currentTimeMillis()
                if (stallLogged) {
                    stallLogged = false
                    Log.info("[UsbCamera] Frames come again after ${now - lastFrameAt} ms")
                }
                lastFrameAt = now
                framesSinceReport++
                if (framesSinceReport == 1 && totalFrames == 0L) {
                    Log.info("[UsbCamera] First frame from the USB camera")
                }
                totalFrames++
                if (now - lastReportAt >= 10_000L) {
                    Log.info(
                        "[UsbCamera] $framesSinceReport frames in the last ${(now - lastReportAt) / 1000} s"
                    )
                    framesSinceReport = 0
                    lastReportAt = now
                }
            }
        }
    }

    // Camera thread
    private fun closeCamera() {
        synchronized(lock) {
            if (state != State.CLOSED) {
                // (started again before this ran: openCamera releases the old one)
                return
            }
        }
        releaseCamera()
    }

    // Camera thread
    private fun releaseCamera() {
        try {
            camera?.stopPreview()
        } catch (e: Throwable) {
            Log.warning("[UsbCamera] stopPreview: $e")
        }
        try {
            camera?.destroy()
        } catch (e: Throwable) {
            Log.warning("[UsbCamera] destroy: $e")
        }
        camera = null
        reader?.close()
        reader = null
        monitor?.destroy()
        monitor = null
    }
}
