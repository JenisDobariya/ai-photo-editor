package com.photo_editor.my_photo_editor.ui.scan

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.photo_editor.my_photo_editor.utils.accentColor

/** Live page outline drawn over the camera preview. */
class ScanOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val accent = context.accentColor
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3f * density; color = accent; strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(50, Color.red(accent), Color.green(accent), Color.blue(accent))
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val path = Path()

    /** Where the camera picture sits inside this view. */
    private val content = RectF()
    private val shown = FloatArray(8)
    private var target: FloatArray? = null
    private var hasShown = false
    private var animator: ValueAnimator? = null

    fun setContentRect(r: RectF) {
        content.set(r)
        invalidate()
    }

    /** [quad] as fractions of the picture (clockwise from top-left), or null to hide. */
    fun setQuad(quad: FloatArray?) {
        if (quad == null) {
            target = null
            hasShown = false
            animator?.cancel()
            invalidate()
            return
        }
        if (!hasShown) {
            quad.copyInto(shown)
            hasShown = true
            target = quad
            invalidate()
            return
        }
        val from = shown.copyOf()
        target = quad
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 160
            addUpdateListener {
                val t = it.animatedValue as Float
                for (i in 0 until 8) shown[i] = from[i] + (quad[i] - from[i]) * t
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (target == null || !hasShown || content.isEmpty) return
        path.reset()
        for (i in 0..3) {
            val x = content.left + shown[i * 2] * content.width()
            val y = content.top + shown[i * 2 + 1] * content.height()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        canvas.drawPath(path, fill)
        canvas.drawPath(path, line)
        for (i in 0..3) {
            canvas.drawCircle(
                content.left + shown[i * 2] * content.width(),
                content.top + shown[i * 2 + 1] * content.height(),
                5f * density, dot
            )
        }
    }
}
