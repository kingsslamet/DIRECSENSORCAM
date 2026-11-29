package com.indra.directsensor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs

class FocusPeakingOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var peakingBitmap: Bitmap? = null
    private val destRect = Rect()

    // Sensitivitas garis merah: 45 cukup ideal (makin kecil makin banyak merah, makin besar makin ketat)
    var threshold: Int = 45
    var isPeakingEnabled: Boolean = true

    fun updateFrame(sourceBitmap: Bitmap) {
        if (!isPeakingEnabled) {
            if (peakingBitmap != null) {
                peakingBitmap = null
                postInvalidate()
            }
            return
        }

        val w = sourceBitmap.width
        val h = sourceBitmap.height
        val pixels = IntArray(w * h)
        sourceBitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val outPixels = IntArray(w * h)
        val peakColor = 0xFFFF1744.toInt() // Merah menyala ala Olympus OM-D

        for (y in 1 until h - 1) {
            val row = y * w
            val prevRow = (y - 1) * w
            val nextRow = (y + 1) * w

            for (x in 1 until w - 1) {
                val c = (pixels[row + x] shr 8) and 0xFF
                val t = (pixels[prevRow + x] shr 8) and 0xFF
                val b = (pixels[nextRow + x] shr 8) and 0xFF
                val l = (pixels[row + x - 1] shr 8) and 0xFF
                val r = (pixels[row + x + 1] shr 8) and 0xFF

                val edge = abs(4 * c - t - b - l - r)
                if (edge > threshold) {
                    outPixels[row + x] = peakColor
                }
            }
        }

        if (peakingBitmap == null || peakingBitmap?.width != w || peakingBitmap?.height != h) {
            peakingBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }
        peakingBitmap?.setPixels(outPixels, 0, w, 0, 0, w, h)

        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        peakingBitmap?.let { bmp ->
            destRect.set(0, 0, width, height)
            canvas.drawBitmap(bmp, null, destRect, null)
        }
    }
}
