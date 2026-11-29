package io.github.franc417.mesh

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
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

    fun attach(buffer: FrameBuffer?) {
        frameBuffer = buffer
        bitmap = null
        invalidate()
    }

    /** From any thread: the picture changed, draw it at the next frame. */
    fun pictureChanged() = postInvalidateOnAnimation()

    override fun onDraw(canvas: Canvas) {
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
    }
}
