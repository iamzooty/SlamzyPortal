package com.slamzy.portal.host.display

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import com.slamzy.portal.core.display.DisplayScalerMath
import com.slamzy.portal.core.display.ViewportRect
import kotlin.math.roundToInt

/**
 * SurfaceView that measures itself strictly to the aspect-fitted [ViewportRect] computed by
 * [DisplayScalerMath.computeAspectFitViewport], preventing stretching or double-shrinking.
 */
class AspectRatioSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr) {

    @Volatile
    private var streamWidth: Int = 1920

    @Volatile
    private var streamHeight: Int = 1080

    fun updateStreamDimensions(widthPx: Int, heightPx: Int) {
        val safeW = widthPx.coerceAtLeast(1)
        val safeH = heightPx.coerceAtLeast(1)
        if (streamWidth == safeW && streamHeight == safeH) return
        streamWidth = safeW
        streamHeight = safeH
        post {
            requestLayout()
            invalidate()
        }
    }

    fun currentStreamDimensions(): Pair<Int, Int> = streamWidth to streamHeight

    fun computeTargetViewport(containerWidthPx: Int, containerHeightPx: Int): ViewportRect {
        return computeViewport(containerWidthPx, containerHeightPx, streamWidth, streamHeight)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val heightMode = MeasureSpec.getMode(heightMeasureSpec)
        val containerW = MeasureSpec.getSize(widthMeasureSpec)
        val containerH = MeasureSpec.getSize(heightMeasureSpec)

        if (widthMode == MeasureSpec.UNSPECIFIED ||
            heightMode == MeasureSpec.UNSPECIFIED ||
            containerW <= 0 ||
            containerH <= 0
        ) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }

        val (measuredW, measuredH) = computeMeasuredDimensions(
            containerW,
            containerH,
            streamWidth,
            streamHeight
        )
        setMeasuredDimension(measuredW, measuredH)
    }

    companion object {
        fun computeViewport(
            containerWidthPx: Int,
            containerHeightPx: Int,
            streamWidth: Int,
            streamHeight: Int
        ): ViewportRect {
            return DisplayScalerMath.computeAspectFitViewport(
                viewWidth = containerWidthPx.toFloat(),
                viewHeight = containerHeightPx.toFloat(),
                streamWidth = streamWidth,
                streamHeight = streamHeight
            )
        }

        fun computeMeasuredDimensions(
            containerWidthPx: Int,
            containerHeightPx: Int,
            streamWidth: Int,
            streamHeight: Int
        ): Pair<Int, Int> {
            val viewport = computeViewport(containerWidthPx, containerHeightPx, streamWidth, streamHeight)
            val w = viewport.widthPx.roundToInt().coerceIn(1, containerWidthPx.coerceAtLeast(1))
            val h = viewport.heightPx.roundToInt().coerceIn(1, containerHeightPx.coerceAtLeast(1))
            return w to h
        }
    }
}
