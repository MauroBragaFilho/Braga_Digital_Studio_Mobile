package com.bragastudio.mobile.camera.usb.mjpeg

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import android.view.Surface
import com.bragastudio.mobile.camera.api.LiveViewFormat
import com.bragastudio.mobile.camera.api.LiveViewFrame
import com.bragastudio.mobile.camera.api.LiveViewSink
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Desenha quadros JPEG numa [Surface] (a entrada OES do GL), numa thread própria: o driver entrega e segue
 * lendo o USB; se a decodificação atrasar, fica só o quadro mais novo ([droppedFrames] conta os descartados).
 *
 * MVP: `BitmapFactory` com `inBitmap` reaproveitado e canvas de hardware (cai no canvas de software se o
 * aparelho recusar). A imagem entra inteira, sem esticar (barras pretas se o aspecto for outro). O canvas
 * não carimba o tempo do quadro na Surface (ela recebe o instante da entrega); o [LiveViewFrame.ptsNs]
 * segue para o [Listener], que mede a latência. Um caminho nativo (ANativeWindow / ImageWriter) pode
 * levar o carimbo até o encoder depois.
 *
 * Depois de [close], a Surface continua com este produtor conectado até ser liberada: quem trocar de fonte
 * precisa de uma Surface nova (ver `CaptureDevice.holdsInputSurfaceAfterStop`).
 */
class MjpegSurfaceWriter(
    private val surface: Surface,
    private val listener: Listener? = null,
) : LiveViewSink,
    AutoCloseable {

    fun interface Listener {
        /** Quadro desenhado: tamanho decodificado e o carimbo de captura do quadro. */
        fun onFrameDrawn(width: Int, height: Int, ptsNs: Long)
    }

    private val pending = AtomicReference<LiveViewFrame?>(null)
    private val signal = Semaphore(0)
    private val dropped = AtomicLong(0)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val destination = RectF()

    @Volatile private var running = true

    @Volatile private var useHardwareCanvas = true
    private var reusable: Bitmap? = null

    val droppedFrames: Long get() = dropped.get()

    private val worker = Thread(::loop, "BDSM-LiveView-MJPEG").apply {
        isDaemon = true
        start()
    }

    override fun onFrame(frame: LiveViewFrame) {
        if (!running || frame.format != LiveViewFormat.JPEG) return
        if (pending.getAndSet(frame) != null) dropped.incrementAndGet()
        signal.release()
    }

    private fun loop() {
        while (running) {
            try {
                signal.tryAcquire(WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            }
            signal.drainPermits()
            val frame = pending.getAndSet(null) ?: continue
            try {
                draw(frame)
            } catch (e: Exception) {
                Log.w(TAG, "Quadro do live view não desenhado", e)
            }
        }
        reusable?.recycle()
        reusable = null
    }

    private fun decode(frame: LiveViewFrame): Bitmap? {
        val options = BitmapFactory.Options().apply {
            inMutable = true
            inBitmap = reusable
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return try {
            BitmapFactory.decodeByteArray(frame.data, frame.offset, frame.length, options)
        } catch (e: IllegalArgumentException) {
            // inBitmap incompatível (o tamanho do quadro mudou): decodifica num bitmap novo
            reusable?.recycle()
            reusable = null
            BitmapFactory.decodeByteArray(frame.data, frame.offset, frame.length, BitmapFactory.Options().apply { inMutable = true })
        }
    }

    private fun draw(frame: LiveViewFrame) {
        val bitmap = decode(frame) ?: return
        reusable = bitmap
        if (!running || !surface.isValid) return
        val canvas = lockCanvas() ?: return
        try {
            canvas.drawColor(Color.BLACK)
            val box = FitCenter.box(bitmap.width, bitmap.height, canvas.width, canvas.height)
            destination.set(box.left, box.top, box.right, box.bottom)
            canvas.drawBitmap(bitmap, null, destination, paint)
        } finally {
            surface.unlockCanvasAndPost(canvas)
        }
        listener?.onFrameDrawn(bitmap.width, bitmap.height, frame.ptsNs)
    }

    private fun lockCanvas(): Canvas? {
        if (useHardwareCanvas) {
            try {
                return surface.lockHardwareCanvas()
            } catch (e: Exception) {
                useHardwareCanvas = false
                Log.w(TAG, "Canvas de hardware recusado; usando o de software", e)
            }
        }
        return try {
            surface.lockCanvas(null)
        } catch (e: Exception) {
            Log.w(TAG, "Surface recusou o canvas", e)
            null
        }
    }

    override fun close() {
        running = false
        signal.release()
        try {
            worker.join(JOIN_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private companion object {
        const val TAG = "MjpegSurfaceWriter"
        const val WAIT_MS = 250L
        const val JOIN_MS = 1_000L
    }
}
