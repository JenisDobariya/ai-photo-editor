package com.photo_editor.my_photo_editor.ui.scan

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Look of a scanned page. */
enum class ScanFilter(val label: String) {
    ORIGINAL("Original"),
    AUTO("Auto"),
    GRAYSCALE("Greyscale"),
    BW("Black & white")
}

/** Straightens a page from its four corners and cleans it up like a flatbed scan. */
object ScanProcessor {

    private const val MAX_OUTPUT_EDGE = 2800

    /** How much of the page's colour the Auto look keeps (1 = all of it). */
    private const val AUTO_COLOUR_STRENGTH = 0.7f

    /**
     * Cuts the quadrilateral [quad] (fractions of [src], clockwise from top-left) out of [src]
     * and maps it onto an upright rectangle, then turns it by [rotation] degrees.
     */
    fun warp(src: Bitmap, quad: FloatArray, rotation: Int): Bitmap {
        val p = FloatArray(8) { k -> if (k % 2 == 0) quad[k] * src.width else quad[k] * src.height }
        val top = hypot(p[2] - p[0], p[3] - p[1])
        val bottom = hypot(p[4] - p[6], p[5] - p[7])
        val left = hypot(p[6] - p[0], p[7] - p[1])
        val right = hypot(p[4] - p[2], p[5] - p[3])
        var outH = max(left, right)
        // Plain guess: average edge lengths.
        val plain = ((top + bottom) / 2f) / max(1f, (left + right) / 2f)
        // Real page shape from the perspective (the near edge looks longer than it is). If it
        // disagrees wildly with the plain guess (cropped or edited photo), trust the plain one.
        val solved = trueAspect(p, src.width / 2f, src.height / 2f)
        val ratio = if (solved != null && solved / plain in 0.78f..1.28f) solved else plain
        var outW = outH * ratio
        val scale = min(1f, MAX_OUTPUT_EDGE / max(outW, outH))
        outW = max(16f, outW * scale)
        outH = max(16f, outH * scale)
        val w = outW.roundToInt()
        val h = outH.roundToInt()
        val dst = floatArrayOf(0f, 0f, w.toFloat(), 0f, w.toFloat(), h.toFloat(), 0f, h.toFloat())
        val m = Matrix()
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        if (m.setPolyToPoly(p, 0, dst, 0, 4)) {
            canvas.drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        } else {
            canvas.drawBitmap(src, null, android.graphics.Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        return rotate(out, rotation)
    }

    /**
     * Width/height of the real rectangle seen as quad [p] (tl,tr,br,bl in pixels), using the
     * camera's perspective (Zhang & He, "Whiteboard scanning and image enhancement").
     * Principal point is taken as the image centre ([u0],[v0]). Null when it can't be solved.
     */
    private fun trueAspect(p: FloatArray, u0: Float, v0: Float): Float? {
        val u = u0.toDouble(); val v = v0.toDouble()
        val m1 = doubleArrayOf(p[0].toDouble(), p[1].toDouble(), 1.0) // tl
        val m2 = doubleArrayOf(p[2].toDouble(), p[3].toDouble(), 1.0) // tr
        val m3 = doubleArrayOf(p[6].toDouble(), p[7].toDouble(), 1.0) // bl
        val m4 = doubleArrayOf(p[4].toDouble(), p[5].toDouble(), 1.0) // br
        val d2 = dot(cross(m2, m4), m3)
        val d3 = dot(cross(m3, m4), m2)
        if (kotlin.math.abs(d2) < 1e-9 || kotlin.math.abs(d3) < 1e-9) return null
        val k2 = dot(cross(m1, m4), m3) / d2
        val k3 = dot(cross(m1, m4), m2) / d3
        val n2 = DoubleArray(3) { k2 * m2[it] - m1[it] }
        val n3 = DoubleArray(3) { k3 * m3[it] - m1[it] }
        val ratio: Double
        val nz = n2[2] * n3[2]
        val f2 = if (kotlin.math.abs(nz) < 1e-9) -1.0 else -(
            (n2[0] * n3[0] - (n2[0] * n3[2] + n2[2] * n3[0]) * u + nz * u * u) +
                (n2[1] * n3[1] - (n2[1] * n3[2] + n2[2] * n3[1]) * v + nz * v * v)
            ) / nz
        val maxDim = 2.0 * kotlin.math.max(u, v)
        // A focal length far outside what phone cameras have means the guess isn't reliable.
        val plausible = f2 > 0 && kotlin.math.sqrt(f2) in (0.35 * maxDim)..(6.0 * maxDim)
        ratio = if (plausible) {
            fun q(n: DoubleArray): Double {
                val x = n[0] - u * n[2]
                val y = n[1] - v * n[2]
                return (x * x + y * y) / f2 + n[2] * n[2]
            }
            kotlin.math.sqrt(q(n2) / q(n3))
        } else {
            // Nearly flat-on: plain lengths are right.
            kotlin.math.sqrt((n2[0] * n2[0] + n2[1] * n2[1]) / (n3[0] * n3[0] + n3[1] * n3[1]))
        }
        return if (ratio.isFinite() && ratio > 0) ratio.toFloat() else null
    }

    private fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
        a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]
    )

    private fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    fun rotate(src: Bitmap, rotation: Int): Bitmap {
        val r = ((rotation % 360) + 360) % 360
        if (r == 0) return src
        val m = Matrix().apply { postRotate(r.toFloat()) }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (out !== src) src.recycle()
        return out
    }

    /** Returns a new bitmap with [filter] applied ([src] is left as it is). */
    fun applyFilter(src: Bitmap, filter: ScanFilter): Bitmap {
        if (filter == ScanFilter.ORIGINAL) return src.copy(Bitmap.Config.ARGB_8888, true)
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val bg = background(src)
        for (i in px.indices) {
            val c = px[i]
            val b = bg[i]
            // Divide by the local paper colour: shadows and uneven light go, paper turns white.
            var r = ((c shr 16) and 0xFF) * 255f / max(1, (b shr 16) and 0xFF)
            var g = ((c shr 8) and 0xFF) * 255f / max(1, (b shr 8) and 0xFF)
            var bl = (c and 0xFF) * 255f / max(1, b and 0xFF)
            when (filter) {
                ScanFilter.AUTO -> {
                    // Contrast curve on brightness only, so ink gets deeper and paper stays
                    // clean while printed colours keep their natural strength (a little softer).
                    val y = 0.299f * r + 0.587f * g + 0.114f * bl
                    val yc = curve(y)
                    val k = AUTO_COLOUR_STRENGTH
                    px[i] = Color.rgb(clamp(yc + (r - y) * k), clamp(yc + (g - y) * k), clamp(yc + (bl - y) * k))
                }
                ScanFilter.GRAYSCALE -> {
                    val y = curve(0.299f * r + 0.587f * g + 0.114f * bl)
                    val v = clamp(y)
                    px[i] = Color.rgb(v, v, v)
                }
                ScanFilter.BW -> {
                    val y = 0.299f * r + 0.587f * g + 0.114f * bl
                    // Soft threshold keeps letter edges smooth.
                    val v = when {
                        y < 150f -> 0
                        y > 205f -> 255
                        else -> ((y - 150f) / 55f * 255f).roundToInt()
                    }
                    px[i] = Color.rgb(v, v, v)
                }
                ScanFilter.ORIGINAL -> Unit
            }
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    private fun curve(v: Float): Float {
        // Lift near-white to white, push darks down a little.
        val x = (v / 255f).coerceIn(0f, 1.2f)
        val y = if (x >= 0.88f) 1f else (x / 0.88f).let { it * it * (3 - 2 * it) * 0.35f + it * 0.65f }
        return y * 255f
    }

    private fun clamp(v: Float) = v.roundToInt().coerceIn(0, 255)

    /**
     * Estimate of the paper colour at every pixel: the brightest values in a coarse grid
     * (ink is dark, so a local maximum is the paper), smoothed and scaled back up.
     */
    private fun background(src: Bitmap): IntArray {
        val w = src.width
        val h = src.height
        val cells = 28
        val cw = max(1, (w + cells - 1) / cells)
        val ch = max(1, (h + cells - 1) / cells)
        val gx = (w + cw - 1) / cw
        val gy = (h + ch - 1) / ch
        val small = Bitmap.createScaledBitmap(src, max(1, w / 4), max(1, h / 4), true)
        val sw = small.width
        val sh = small.height
        val sp = IntArray(sw * sh)
        small.getPixels(sp, 0, sw, 0, 0, sw, sh)
        small.recycle()
        val grid = IntArray(gx * gy)
        for (cy in 0 until gy) for (cx in 0 until gx) {
            val x0 = cx * cw / 4; val x1 = min(sw, max(x0 + 1, (cx + 1) * cw / 4))
            val y0 = cy * ch / 4; val y1 = min(sh, max(y0 + 1, (cy + 1) * ch / 4))
            // 90th-percentile brightness (by luminance) of the cell, robust to specks.
            val list = ArrayList<Int>((x1 - x0) * (y1 - y0))
            for (y in y0 until min(sh, y1)) for (x in x0 until min(sw, x1)) list += sp[y * sw + x]
            if (list.isEmpty()) { grid[cy * gx + cx] = Color.WHITE; continue }
            list.sortBy { lum(it) }
            grid[cy * gx + cx] = list[(list.size * 0.9f).toInt().coerceAtMost(list.size - 1)]
        }
        // Smooth the grid (3x3 max then mean) so text-only cells don't go dark.
        val maxed = IntArray(grid.size)
        for (cy in 0 until gy) for (cx in 0 until gx) {
            var best = grid[cy * gx + cx]
            for (dy in -1..1) for (dx in -1..1) {
                val x = cx + dx; val y = cy + dy
                if (x in 0 until gx && y in 0 until gy && lum(grid[y * gx + x]) > lum(best)) best = grid[y * gx + x]
            }
            maxed[cy * gx + cx] = best
        }
        val gridBmp = Bitmap.createBitmap(maxed, gx, gy, Bitmap.Config.ARGB_8888)
        val smooth = Bitmap.createScaledBitmap(gridBmp, w, h, true)
        gridBmp.recycle()
        val out = IntArray(w * h)
        smooth.getPixels(out, 0, w, 0, 0, w, h)
        smooth.recycle()
        // Very dark "paper" means a photo or dark area, not paper: don't blow it out.
        for (i in out.indices) {
            val c = out[i]
            if (lum(c) < 90) out[i] = Color.rgb(
                max(200, (c shr 16) and 0xFF), max(200, (c shr 8) and 0xFF), max(200, c and 0xFF)
            )
        }
        return out
    }

    private fun lum(c: Int) = (299 * ((c shr 16) and 0xFF) + 587 * ((c shr 8) and 0xFF) + 114 * (c and 0xFF)) / 1000
}
