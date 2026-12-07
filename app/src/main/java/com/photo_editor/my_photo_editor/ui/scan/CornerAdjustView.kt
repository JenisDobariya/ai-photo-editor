package com.photo_editor.my_photo_editor.ui.scan

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.photo_editor.my_photo_editor.utils.accentColor
import kotlin.math.hypot
import kotlin.math.min

/**
 * Shows a photo with the page outline on top. The four corner handles can be dragged; while
 * dragging, a magnifier shows the area under the finger so corners can be placed exactly.
 */
class CornerAdjustView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val handleRadius = 11f * density
    private val touchRadius = 36f * density
    private val loupeRadius = 52f * density
    private val loupeZoom = 2.2f
    private val inset = 20f * density

    private var bitmap: Bitmap? = null
    private val imageRect = RectF()
    private val corners = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
    private var active = -1
    private var shader: BitmapShader? = null

    var onChanged: (() -> Unit)? = null

    private val accent = context.accentColor
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shadePaint = Paint().apply { color = Color.argb(140, 0, 0, 0) }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.5f * density; color = accent
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(40, Color.red(accent), Color.green(accent), Color.blue(accent)) }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val handleRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3f * density; color = accent
    }
    private val loupePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val loupeBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3f * density; color = Color.WHITE
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.5f * density; color = accent }
    private val path = Path()
    private val shade = Path()

    fun setImage(bmp: Bitmap?, quad: FloatArray?) {
        bitmap = bmp
        shader = bmp?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        val q = quad ?: floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        q.copyInto(corners)
        layoutImage()
        invalidate()
    }

    /** Current corners as fractions of the image, clockwise from top-left. */
    fun corners(): FloatArray = corners.copyOf()

    fun setCorners(q: FloatArray) {
        q.copyInto(corners)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        layoutImage()
    }

    private fun layoutImage() {
        val b = bitmap ?: return
        if (width == 0 || height == 0) return
        val aw = width - inset * 2
        val ah = height - inset * 2
        val s = min(aw / b.width, ah / b.height)
        val dw = b.width * s
        val dh = b.height * s
        imageRect.set((width - dw) / 2, (height - dh) / 2, (width + dw) / 2, (height + dh) / 2)
    }

    private fun px(i: Int) = imageRect.left + corners[i * 2] * imageRect.width()
    private fun py(i: Int) = imageRect.top + corners[i * 2 + 1] * imageRect.height()

    override fun onDraw(canvas: Canvas) {
        val b = bitmap ?: return
        canvas.drawBitmap(b, null, imageRect, bitmapPaint)

        path.reset()
        path.moveTo(px(0), py(0))
        for (i in 1..3) path.lineTo(px(i), py(i))
        path.close()

        // Dim everything outside the page.
        shade.reset()
        shade.fillType = Path.FillType.EVEN_ODD
        shade.addRect(imageRect, Path.Direction.CW)
        shade.addPath(path)
        canvas.drawPath(shade, shadePaint)
        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, linePaint)

        for (i in 0..3) {
            val r = if (i == active) handleRadius * 1.25f else handleRadius
            canvas.drawCircle(px(i), py(i), r, handlePaint)
            canvas.drawCircle(px(i), py(i), r, handleRing)
        }

        if (active >= 0) drawLoupe(canvas, b)
    }

    private fun drawLoupe(canvas: Canvas, b: Bitmap) {
        val sh = shader ?: return
        val fx = px(active)
        val fy = py(active)
        // Put the magnifier in the top corner away from the finger.
        val cx = if (fx < width / 2f) width - loupeRadius - inset else loupeRadius + inset
        val cy = loupeRadius + inset
        val bmpScale = imageRect.width() / b.width
        val m = Matrix()
        m.setScale(bmpScale * loupeZoom, bmpScale * loupeZoom)
        // Point (fx,fy) in view → bitmap coords → centred in the loupe.
        val bx = (fx - imageRect.left) / bmpScale
        val by = (fy - imageRect.top) / bmpScale
        m.postTranslate(cx - bx * bmpScale * loupeZoom, cy - by * bmpScale * loupeZoom)
        sh.setLocalMatrix(m)
        loupePaint.shader = sh
        canvas.drawCircle(cx, cy, loupeRadius, Paint().apply { color = Color.BLACK })
        canvas.drawCircle(cx, cy, loupeRadius, loupePaint)
        // Outline of the page inside the loupe.
        canvas.save()
        val clip = Path().apply { addCircle(cx, cy, loupeRadius, Path.Direction.CW) }
        canvas.clipPath(clip)
        canvas.translate(cx - fx * loupeZoom, cy - fy * loupeZoom)
        canvas.scale(loupeZoom, loupeZoom)
        val p = Paint(linePaint).apply { strokeWidth = linePaint.strokeWidth / loupeZoom }
        canvas.drawPath(path, p)
        canvas.restore()
        val c = 9f * density
        canvas.drawLine(cx - c, cy, cx + c, cy, crossPaint)
        canvas.drawLine(cx, cy - c, cx, cy + c, crossPaint)
        canvas.drawCircle(cx, cy, loupeRadius, loupeBorder)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                var best = -1
                var bestD = touchRadius
                for (i in 0..3) {
                    val d = hypot(event.x - px(i), event.y - py(i))
                    if (d < bestD) { bestD = d; best = i }
                }
                active = best
                if (active < 0) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (active < 0) return false
                corners[active * 2] = ((event.x - imageRect.left) / imageRect.width()).coerceIn(0f, 1f)
                corners[active * 2 + 1] = ((event.y - imageRect.top) / imageRect.height()).coerceIn(0f, 1f)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (active >= 0) {
                    active = -1
                    invalidate()
                    onChanged?.invoke()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** True when the four corners make a usable (convex, not tiny) page. */
    fun isValid(): Boolean {
        var sign = 0
        for (k in 0 until 4) {
            val ax = corners[(k + 1) % 4 * 2] - corners[k * 2]
            val ay = corners[(k + 1) % 4 * 2 + 1] - corners[k * 2 + 1]
            val bx = corners[(k + 2) % 4 * 2] - corners[(k + 1) % 4 * 2]
            val by = corners[(k + 2) % 4 * 2 + 1] - corners[(k + 1) % 4 * 2 + 1]
            val s = if (ax * by - ay * bx > 0) 1 else -1
            if (sign == 0) sign = s else if (s != sign) return false
        }
        return DocumentDetector.polyArea(corners) > 0.01f
    }
}
