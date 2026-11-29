package io.github.davidleemartins.crtprobe

import android.content.Context
import android.view.TextureView

/** A TextureView that keeps a 16:9 shape inside whatever space it is given. */
class AspectTextureView(context: Context) : TextureView(context) {
    private val ratioW = 16
    private val ratioH = 9

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        if (width == 0 || height == 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        if (width.toLong() * ratioH > height.toLong() * ratioW) {
            setMeasuredDimension(height * ratioW / ratioH, height)
        } else {
            setMeasuredDimension(width, width * ratioH / ratioW)
        }
    }
}
