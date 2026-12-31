package com.usbscreen

import android.content.Context
import android.view.SurfaceView

enum class AspectMode(val label: String) {
    FIT("Ajustar (Barras negras)"),
    FILL("Llenar (Recortar)"),
    STRETCH("Estirar (Pantalla completa)"),
    RATIO_16_9("Forzar 16:9"),
    RATIO_16_10("Forzar 16:10"),
    RATIO_4_3("Forzar 4:3")
}

class AspectSurfaceView(context: Context) : SurfaceView(context) {
    private var videoWidth = 16
    private var videoHeight = 9
    private var mode = AspectMode.FIT

    fun setVideoSize(width: Int, height: Int) {
        if (width > 0 && height > 0 && (videoWidth != width || videoHeight != height)) {
            videoWidth = width
            videoHeight = height
            requestLayout()
        }
    }

    fun setAspectMode(newMode: AspectMode) {
        if (mode != newMode) {
            mode = newMode
            requestLayout()
        }
    }

    fun getAspectMode(): AspectMode = mode

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        val maxH = MeasureSpec.getSize(heightMeasureSpec)
        if (maxW <= 0 || maxH <= 0) {
            setMeasuredDimension(maxW, maxH)
            return
        }

        if (mode == AspectMode.STRETCH) {
            setMeasuredDimension(maxW, maxH)
            return
        }

        val targetRatio = when (mode) {
            AspectMode.RATIO_16_9 -> 16f / 9f
            AspectMode.RATIO_16_10 -> 16f / 10f
            AspectMode.RATIO_4_3 -> 4f / 3f
            AspectMode.FIT, AspectMode.FILL -> videoWidth.toFloat() / videoHeight.toFloat()
            AspectMode.STRETCH -> maxW.toFloat() / maxH.toFloat()
        }

        val screenRatio = maxW.toFloat() / maxH.toFloat()
        val outW: Int
        val outH: Int

        if (mode == AspectMode.FILL) {
            if (screenRatio > targetRatio) {
                outW = maxW
                outH = (maxW / targetRatio).toInt()
            } else {
                outH = maxH
                outW = (maxH * targetRatio).toInt()
            }
        } else {
            if (screenRatio > targetRatio) {
                outH = maxH
                outW = (maxH * targetRatio).toInt()
            } else {
                outW = maxW
                outH = (maxW / targetRatio).toInt()
            }
        }

        setMeasuredDimension(outW, outH)
    }
}
