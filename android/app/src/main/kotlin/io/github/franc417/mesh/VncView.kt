package io.github.franc417.mesh

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import io.github.franc417.mesh.core.vnc.CursorImage
import io.github.franc417.mesh.core.vnc.FrameBuffer

/**
 * Draws a VNC desktop: the picture is a bitmap that is kept up to date with only the parts that changed, stretched over the whole
 * view. The screen sets the view's size and place (fit, fill, zoom, pan), exactly as it does for the video of a computer.
 */
class VncView(context: Context) : View(context) {
    private var frameBuffer: FrameBuffer? = null
    private var bitmap: Bitmap? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val target = Rect()
    private val cursorTarget = Rect()
    private var cursorBitmap: Bitmap? = null
    private var cursorSeen: CursorImage? = null

    /** The pointer's picture (null = none) and where it is on the desktop: Mesh draws it itself so it follows the finger without waiting for the server. */
    var cursorSource: (() -> CursorImage?)? = null
    var pointerSource: (() -> Pair<Int, Int>)? = null

    /** How long the last drawing took, in milliseconds (shown next to the frame rate: it tells whether the phone or the desktop is the slow part). */
    @Volatile var lastDrawMs: Float = 0f
        private set

    fun attach(buffer: FrameBuffer?) {
        frameBuffer = buffer
        bitmap = null
        invalidate()
    }

    /** From any thread: the picture changed, draw it at the next frame. */
    fun pictureChanged() = postInvalidateOnAnimation()

    override fun onDraw(canvas: Canvas) {
        val started = System.nanoTime()
        drawPicture(canvas)
        val ms = (System.nanoTime() - started) / 1_000_000f
        lastDrawMs = lastDrawMs * 0.8f + ms * 0.2f
    }

    private fun drawPicture(canvas: Canvas) {
        val fb = frameBuffer ?: return
        val w = fb.width
        val h = fb.height
        if (w <= 0 || h <= 0) return
        var bmp = bitmap
        if (bmp == null || bmp.width != w || bmp.height != h) {
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmap = bmp
            val fresh = bmp
            fb.readAll { pixels, width, height -> fresh.setPixels(pixels, 0, width, 0, 0, width, height) }
        } else {
            val current = bmp
            fb.drain { pixels, stride, x, y, rw, rh -> current.setPixels(pixels, y * stride + x, stride, x, y, rw, rh) }
        }
        target.set(0, 0, width, height)
        canvas.drawBitmap(bmp, null, target, paint)
        drawPointer(canvas, w, h)
    }

    private fun drawPointer(canvas: Canvas, fbWidth: Int, fbHeight: Int) {
        val image = cursorSource?.invoke() ?: return
        val (px, py) = pointerSource?.invoke() ?: return
        if (image !== cursorSeen) {
            cursorSeen = image
            cursorBitmap = Bitmap.createBitmap(image.argb, image.width, image.height, Bitmap.Config.ARGB_8888)
        }
        val bmp = cursorBitmap ?: return
        val sx = width.toFloat() / fbWidth
        val sy = height.toFloat() / fbHeight
        cursorTarget.set(
            Math.round((px - image.hotX) * sx),
            Math.round((py - image.hotY) * sy),
            Math.round((px - image.hotX + image.width) * sx),
            Math.round((py - image.hotY + image.height) * sy),
        )
        canvas.drawBitmap(bmp, null, cursorTarget, paint)
    }
}
