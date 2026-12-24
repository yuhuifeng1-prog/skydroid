package com.skyphone.overlay.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Binder
import android.os.Handler
import android.os.SystemClock
import android.view.Surface
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.input.LocalInput
import org.webrtc.CapturerObserver
import org.webrtc.ThreadUtils
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.YuvHelper
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

interface CaptureDisplay {
    fun open(surface: Surface, width: Int, height: Int, densityDpi: Int, handler: Handler)
    fun resize(width: Int, height: Int, densityDpi: Int)
    fun close()
}

class MediaProjectionDisplay(private val mediaProjection: MediaProjection) : CaptureDisplay {
    private var virtualDisplay: VirtualDisplay? = null

    override fun open(surface: Surface, width: Int, height: Int, densityDpi: Int, handler: Handler) {
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "skyphone-overlay",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            handler,
        ) ?: error("MediaProjection virtualDisplay creation returned null")
    }

    override fun resize(width: Int, height: Int, densityDpi: Int) {
        val vd = virtualDisplay ?: error("VirtualDisplay not active")
        vd.resize(width, height, densityDpi)
    }

    override fun close() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
    }
}

class ShellCaptureDisplay(private val localInput: LocalInput) : CaptureDisplay {
    private val client = Binder()

    override fun open(surface: Surface, width: Int, height: Int, densityDpi: Int, handler: Handler) {
        check(localInput.startMirror(client, surface, width, height, densityDpi)) {
            "ADB / Shizuku 采屏启动失败"
        }
    }

    override fun resize(width: Int, height: Int, densityDpi: Int) {
        check(localInput.resizeMirror(width, height, densityDpi)) {
            "ADB / Shizuku 采屏调整尺寸失败"
        }
    }

    override fun close() {
        localInput.stopMirror()
    }
}

class ProjectionCapturer(
    private val displayBackend: CaptureDisplay,
    private val densityDpi: Int,
) : VideoCapturer {

    constructor(mediaProjection: MediaProjection, densityDpi: Int) :
        this(MediaProjectionDisplay(mediaProjection), densityDpi)

    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var appContext: Context? = null
    private var observer: CapturerObserver? = null
    private var displayActive = false
    private var surface: Surface? = null

    @Volatile
    private var width = 0

    @Volatile
    private var height = 0

    @Volatile
    private var targetFps = 15

    @Volatile
    private var capturing = false

    val isCapturing: Boolean get() = capturing

    private val throttle = FrameThrottle { (1_000_000_000L / targetFps) - 4_000_000L }
    // Confined to the texture handler. Re-read the latest texture once the budget
    // opens, without retaining a VideoFrame and blocking the next surface update.
    private var flushScheduled = false
    private val flushLatest = Runnable {
        flushScheduled = false
        if (capturing && throttle.pending) surfaceTextureHelper?.forceFrame()
    }

    private fun resetDelivery() {
        surfaceTextureHelper?.handler?.removeCallbacks(flushLatest)
        flushScheduled = false
        throttle.reset()
    }
    private var lastFrameAtMs = 0L
    private val framesCaptured = AtomicLong(0)
    private val framesDelivered = AtomicLong(0)
    private val framesDuplicated = AtomicLong(0)
    private var fpsWindowStart = SystemClock.elapsedRealtime()
    private var fpsWindowCount = 0

    @Volatile
    private var pendingSnapshot: File? = null

    @Volatile
    var lastFrameMeanLuma: Double = -1.0
        private set

    private val sink = VideoSink { frame ->
        onNewFrame(frame)
    }

    override fun initialize(
        helper: SurfaceTextureHelper?,
        context: Context?,
        capturerObserver: CapturerObserver?,
    ) {
        surfaceTextureHelper = helper
        appContext = context?.applicationContext
        observer = capturerObserver
    }

    override fun startCapture(w: Int, h: Int, fps: Int) {
        val helper = surfaceTextureHelper ?: error("SurfaceTextureHelper not initialized")
        // Serialize allocation and disposal with frames. Propagate projection failures to the service.
        ThreadUtils.invokeAtFrontUninterruptibly(helper.handler, Runnable {
            if (capturing) {
                changeCaptureFormat(w, h, fps)
                return@Runnable
            }
            width = w
            height = h
            targetFps = fps.coerceIn(1, 30)
            resetDelivery()
            helper.setTextureSize(w, h)
            helper.startListening(sink)
            try {
                createDisplay(helper, w, h)
            } catch (error: Exception) {
                helper.stopListening()
                releaseDisplay()
                throw error
            }
            capturing = true
            observer?.onCapturerStarted(true)
            OverlayLog.i("VirtualDisplay started: ${w}x${h} @${targetFps}fps density=$densityDpi")
        })
    }

    private fun createDisplay(helper: SurfaceTextureHelper, w: Int, h: Int) {
        val surf = Surface(helper.surfaceTexture)
        surface = surf
        displayBackend.open(surf, w, h, densityDpi, helper.handler)
        displayActive = true
    }

    override fun changeCaptureFormat(w: Int, h: Int, fps: Int) {
        val helper = surfaceTextureHelper ?: return
        if (w < 16 || h < 16) {
            OverlayLog.w("Ignoring capture resize to ${w}x${h}")
            return
        }
        helper.handler.post {
            targetFps = fps.coerceIn(1, 30)
            if (!capturing) return@post
            if (w == width && h == height && displayActive) return@post
            if (!displayActive) return@post
            OverlayLog.i("changeCaptureFormat ${width}x${height} -> ${w}x${h} (VirtualDisplay.resize)")
            runCatching {
                helper.setTextureSize(w, h)
                displayBackend.resize(w, h, densityDpi)
                width = w
                height = h
                resetDelivery()
            }.onFailure {
                OverlayLog.e("VirtualDisplay resize failed", it)
                if (width > 0 && height > 0) runCatching { helper.setTextureSize(width, height) }
            }
        }
    }

    override fun stopCapture() {
        val helper = surfaceTextureHelper
        val run = Runnable {
            if (!capturing) return@Runnable
            capturing = false
            resetDelivery()
            helper?.stopListening()
            releaseDisplay()
            observer?.onCapturerStopped()
            OverlayLog.i("VirtualDisplay stopped (total frames=${framesCaptured.get()})")
        }
        if (helper != null) {
            ThreadUtils.invokeAtFrontUninterruptibly(helper.handler, run)
        } else {
            run.run()
        }
    }

    override fun dispose() {
        stopCapture()
    }

    override fun isScreencast(): Boolean = true

    fun statsSnapshot(): String {
        val ageMs = if (lastFrameAtMs > 0) SystemClock.elapsedRealtime() - lastFrameAtMs else -1L
        return "captured=${framesCaptured.get()} delivered=${framesDelivered.get()} dup=${framesDuplicated.get()} " +
            "size=${width}x${height} frameAge=${ageMs}ms luma=${"%.1f".format(lastFrameMeanLuma)}"
    }

    fun requestSnapshot(file: File) {
        pendingSnapshot = file
        surfaceTextureHelper?.forceFrame()
    }

    fun nudgeFrame() {
        surfaceTextureHelper?.forceFrame()
    }

    private fun releaseDisplay() {
        displayActive = false
        runCatching { displayBackend.close() }
        runCatching { surface?.release() }
        surface = null
    }

    private fun onNewFrame(frame: VideoFrame) {
        if (!capturing) return
        val nowMs = SystemClock.elapsedRealtime()
        val snap = pendingSnapshot
        if (snap != null) {
            pendingSnapshot = null
            saveFramePng(frame, snap)
        }
        if (throttle.acceptFresh(frame.timestampNs)) {
            framesCaptured.incrementAndGet()
            lastFrameAtMs = nowMs
            fpsWindowCount++
        } else if (!throttle.canRetry(frame.timestampNs)) {
            framesDuplicated.incrementAndGet()
            return
        }
        if (nowMs - fpsWindowStart >= 5000) {
            val fps = fpsWindowCount * 1000.0 / (nowMs - fpsWindowStart)
            OverlayLog.i("Capture FPS=${"%.1f".format(fps)} (${statsSnapshot()})")
            fpsWindowStart = nowMs
            fpsWindowCount = 0
        }
        val nowNs = System.nanoTime()
        if (!throttle.tryAcquireDelivery(nowNs)) {
            if (!flushScheduled) {
                flushScheduled = surfaceTextureHelper?.handler?.postDelayed(
                    flushLatest, throttle.remainingMs(nowNs)
                ) == true
            }
            return
        }
        framesDelivered.incrementAndGet()
        frame.retain()
        try {
            observer?.onFrameCaptured(frame)
        } finally {
            frame.release()
        }
    }

    private fun saveFramePng(frame: VideoFrame, outFile: File) {
        val buffer = frame.buffer
        val i420 = buffer.toI420() ?: return
        try {
            val w = i420.width
            val h = i420.height
            val ySize = w * h
            val nv12 = ByteBuffer.allocateDirect(ySize + ySize / 2)
            YuvHelper.I420ToNV12(
                i420.dataY, i420.strideY,
                i420.dataU, i420.strideU,
                i420.dataV, i420.strideV,
                nv12, w, h,
            )
            i420.release()
            val yuv = ByteArray(nv12.capacity())
            nv12.position(0)
            nv12.get(yuv)
            var lumaSum = 0L
            for (i in 0 until ySize step 7) {
                lumaSum += (yuv[i].toInt() and 0xFF)
            }
            val mean = lumaSum.toDouble() / (ySize / 7)
            lastFrameMeanLuma = mean

            val pixels = IntArray(ySize)
            val uvStart = ySize
            for (row in 0 until h) {
                val yRow = row * w
                val uvRow = uvStart + (row / 2) * w
                for (col in 0 until w) {
                    val y = (yuv[yRow + col].toInt() and 0xFF) - 16
                    val uvIdx = uvRow + (col and -2)
                    val u = (yuv[uvIdx].toInt() and 0xFF) - 128
                    val v = (yuv[uvIdx + 1].toInt() and 0xFF) - 128
                    val y1192 = 1192 * y.coerceAtLeast(0)
                    val r = (y1192 + 1634 * v).coerceIn(0, 262143) shr 10
                    val g = (y1192 - 833 * v - 400 * u).coerceIn(0, 262143) shr 10
                    val b = (y1192 + 2066 * u).coerceIn(0, 262143) shr 10
                    pixels[yRow + col] = Color.rgb(r, g, b)
                }
            }
            val bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
            outFile.parentFile?.mkdirs()
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            bmp.recycle()
            OverlayLog.i("Saved MediaProjection frame ${w}x${h} meanLuma=${"%.1f".format(mean)} -> ${outFile.name}")
        } catch (t: Throwable) {
            OverlayLog.e("Failed to save capture frame", t)
        }
    }
}

internal class FrameThrottle(
    private val minIntervalNs: () -> Long,
) {
    var lastTimestampNs = 0L
        private set
    private var lastDeliveredNs = 0L
    var pending = false
        private set

    fun reset() {
        lastTimestampNs = 0L
        lastDeliveredNs = 0L
        pending = false
    }

    fun acceptFresh(timestampNs: Long): Boolean {
        if (timestampNs <= lastTimestampNs) return false
        lastTimestampNs = timestampNs
        return true
    }

    fun tryAcquireDelivery(nowNs: Long): Boolean {
        pending = remainingMs(nowNs) > 0L
        if (pending) return false
        lastDeliveredNs = nowNs
        return true
    }

    fun canRetry(timestampNs: Long) = pending && timestampNs == lastTimestampNs

    fun remainingMs(nowNs: Long): Long {
        if (lastDeliveredNs == 0L) return 0L
        val remaining = (minIntervalNs() - (nowNs - lastDeliveredNs)).coerceAtLeast(0L)
        return (remaining + 999_999L) / 1_000_000L
    }
}
