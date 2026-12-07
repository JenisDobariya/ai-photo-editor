package com.photo_editor.my_photo_editor.ui.scan

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Finds the four corners of a page (document, receipt, card, whiteboard) in a photo, fully on
 * the phone. Works on a small grey copy: blur, gradient edges, a Hough transform for straight
 * lines, then the pair of "horizontal" and pair of "vertical" lines whose quadrilateral is best
 * backed by real edges along all four sides.
 *
 * Corners are returned as fractions of the image (x0,y0 … x3,y3), clockwise from top-left,
 * or null when nothing page-like is found.
 */
object DocumentDetector {

    private const val WORK_SIZE = 360
    private const val THETA_STEPS = 180
    private const val THETA_WINDOW = 10 // degrees each edge pixel votes around its gradient
    private const val CANDIDATES_PER_GROUP = 8
    private const val MIN_AREA_FRACTION = 0.12f
    private const val MIN_SUPPORT = 0.42f

    private val COS = FloatArray(THETA_STEPS) { cos(Math.toRadians(it.toDouble())).toFloat() }
    private val SIN = FloatArray(THETA_STEPS) { sin(Math.toRadians(it.toDouble())).toFloat() }

    private class Line(val theta: Int, val rho: Float, val votes: Int)

    fun detect(bitmap: Bitmap): FloatArray? {
        val scale = WORK_SIZE.toFloat() / max(bitmap.width, bitmap.height)
        val w = max(8, (bitmap.width * min(1f, scale)).roundToInt())
        val h = max(8, (bitmap.height * min(1f, scale)).roundToInt())
        val small = if (w == bitmap.width && h == bitmap.height) bitmap
        else Bitmap.createScaledBitmap(bitmap, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== bitmap) small.recycle()
        val gray = FloatArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            gray[i] = 0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
        }
        return detectGray(gray, w, h)
    }

    /** [gray] is luminance 0..255, row-major, [w]×[h] (any size; it is resampled if large). */
    fun detectGray(gray: FloatArray, w: Int, h: Int): FloatArray? {
        var g = gray
        var gw = w
        var gh = h
        if (max(w, h) > WORK_SIZE * 1.3f) {
            val s = WORK_SIZE.toFloat() / max(w, h)
            gw = max(8, (w * s).roundToInt()); gh = max(8, (h * s).roundToInt())
            g = resample(gray, w, h, gw, gh)
        }
        return try {
            find(g, gw, gh)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun resample(src: FloatArray, w: Int, h: Int, nw: Int, nh: Int): FloatArray {
        // Box average: each target pixel is the mean of the source pixels it covers.
        val out = FloatArray(nw * nh)
        val sx = w.toFloat() / nw
        val sy = h.toFloat() / nh
        for (y in 0 until nh) {
            val y0 = (y * sy).toInt(); val y1 = min(h, max(y0 + 1, ((y + 1) * sy).toInt()))
            for (x in 0 until nw) {
                val x0 = (x * sx).toInt(); val x1 = min(w, max(x0 + 1, ((x + 1) * sx).toInt()))
                var sum = 0f
                for (yy in y0 until y1) {
                    val row = yy * w
                    for (xx in x0 until x1) sum += src[row + xx]
                }
                out[y * nw + x] = sum / ((y1 - y0) * (x1 - x0))
            }
        }
        return out
    }

    private fun blur(src: FloatArray, w: Int, h: Int): FloatArray {
        // Separable [1 4 6 4 1] Gaussian.
        val k = floatArrayOf(1f, 4f, 6f, 4f, 1f)
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (i in -2..2) s += k[i + 2] * src[y * w + (x + i).coerceIn(0, w - 1)]
            tmp[y * w + x] = s / 16f
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (i in -2..2) s += k[i + 2] * tmp[(y + i).coerceIn(0, h - 1) * w + x]
            out[y * w + x] = s / 16f
        }
        return out
    }

    private fun find(gray: FloatArray, w: Int, h: Int): FloatArray? {
        val b = blur(gray, w, h)
        val mag = FloatArray(w * h)
        val dir = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val gx = (b[i - w + 1] + 2 * b[i + 1] + b[i + w + 1]) - (b[i - w - 1] + 2 * b[i - 1] + b[i + w - 1])
            val gy = (b[i + w - 1] + 2 * b[i + w] + b[i + w + 1]) - (b[i - w - 1] + 2 * b[i - w] + b[i - w + 1])
            mag[i] = hypot(gx, gy)
            dir[i] = atan2(gy, gx)
        }

        // Non-maximum suppression: keep thin edges only.
        val thin = FloatArray(w * h)
        for (y in 2 until h - 2) for (x in 2 until w - 2) {
            val i = y * w + x
            val m = mag[i]
            if (m < 1f) continue
            val dx = cos(dir[i]); val dy = sin(dir[i])
            val ox = dx.roundToInt(); val oy = dy.roundToInt()
            if (m >= mag[i + oy * w + ox] && m >= mag[i - oy * w - ox]) thin[i] = m
        }

        // Threshold from the edge strength distribution (adapts to lighting and contrast).
        val nonZero = thin.filter { it > 0f }.sorted()
        if (nonZero.size < 50) return null
        val threshold = max(18f, nonZero[(nonZero.size * 0.80f).toInt()])
        val strong = BooleanArray(w * h) { thin[it] >= threshold }
        val support = BooleanArray(w * h) { thin[it] >= threshold * 0.45f }
        // Loosen support by one pixel so slightly bent edges still count.
        val supportWide = BooleanArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            if (support[i] || support[i - 1] || support[i + 1] || support[i - w] || support[i + w]) supportWide[i] = true
        }

        // Hough: rho in [-diag, diag], each edge pixel votes near its gradient direction.
        val diag = sqrt((w * w + h * h).toFloat()).toInt() + 1
        val rhoSize = 2 * diag + 1
        val acc = IntArray(THETA_STEPS * rhoSize)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            if (!strong[i]) continue
            var t0 = Math.toDegrees(dir[i].toDouble()).roundToInt()
            if (t0 < 0) t0 += 180
            if (t0 >= 180) t0 -= 180
            for (d in -THETA_WINDOW..THETA_WINDOW) {
                var t = t0 + d
                if (t < 0) t += 180
                if (t >= 180) t -= 180
                val rho = (x * COS[t] + y * SIN[t]).roundToInt() + diag
                acc[t * rhoSize + rho]++
            }
        }

        // Peaks with suppression around each pick.
        val lines = ArrayList<Line>()
        val used = BooleanArray(acc.size)
        val minVotes = max(12, min(w, h) / 8)
        repeat(40) {
            var best = -1; var bestV = minVotes - 1
            for (k in acc.indices) if (!used[k] && acc[k] > bestV) { bestV = acc[k]; best = k }
            if (best < 0) return@repeat
            val t = best / rhoSize; val r = best % rhoSize
            lines += Line(t, (r - diag).toFloat(), bestV)
            for (dt in -6..6) {
                var tt = t + dt
                var rr = r
                if (tt < 0) { tt += 180; rr = 2 * diag - r } else if (tt >= 180) { tt -= 180; rr = 2 * diag - r }
                for (dr in -10..10) {
                    val r2 = rr + dr
                    if (r2 in 0 until rhoSize) used[tt * rhoSize + r2] = true
                }
            }
        }

        // theta is the normal's angle: ~90 => horizontal line, ~0/180 => vertical line.
        val horiz = lines.filter { abs(it.theta - 90) <= 40 }.take(CANDIDATES_PER_GROUP)
        val vert = lines.filter { it.theta <= 50 || it.theta >= 130 }.take(CANDIDATES_PER_GROUP)
        if (horiz.size < 2 || vert.size < 2) return null

        val imgArea = (w * h).toFloat()
        // (quad, edge score, area) of every outline that passes the checks.
        val found = ArrayList<Triple<FloatArray, Float, Float>>()
        val margin = 0.06f * max(w, h)
        for (a in horiz.indices) for (b2 in a + 1 until horiz.size) {
            var top = horiz[a]; var bottom = horiz[b2]
            if (rhoAtCenter(top, w, h) > rhoAtCenter(bottom, w, h)) { val t = top; top = bottom; bottom = t }
            for (c in vert.indices) for (d in c + 1 until vert.size) {
                var left = vert[c]; var right = vert[d]
                if (xAtCenter(left, w, h) > xAtCenter(right, w, h)) { val t = left; left = right; right = t }
                val tl = intersect(top, left) ?: continue
                val tr = intersect(top, right) ?: continue
                val br = intersect(bottom, right) ?: continue
                val bl = intersect(bottom, left) ?: continue
                val q = floatArrayOf(tl[0], tl[1], tr[0], tr[1], br[0], br[1], bl[0], bl[1])
                var inside = true
                for (k in 0 until 4) {
                    val x = q[k * 2]; val y = q[k * 2 + 1]
                    if (x < -margin || y < -margin || x > w + margin || y > h + margin) { inside = false; break }
                }
                if (!inside || !convex(q)) continue
                val area = polyArea(q)
                if (area < imgArea * MIN_AREA_FRACTION) continue
                // Every side must be backed by edges; the weakest side limits the score.
                var minSide = 1f
                var total = 0f
                for (k in 0 until 4) {
                    val s = sideSupport(supportWide, mag, dir, w, h, q[k * 2], q[k * 2 + 1], q[(k + 1) % 4 * 2], q[(k + 1) % 4 * 2 + 1])
                    minSide = min(minSide, s)
                    total += s
                }
                if (minSide < MIN_SUPPORT * 0.75f || total / 4f < MIN_SUPPORT) continue
                // Opposite sides of a real page don't differ wildly in length.
                val l0 = dist(q, 0, 1); val l1 = dist(q, 1, 2); val l2 = dist(q, 2, 3); val l3 = dist(q, 3, 0)
                if (min(l0, l2) / max(l0, l2) < 0.4f || min(l1, l3) / max(l1, l3) < 0.4f) continue
                found += Triple(q, total / 4f * 0.6f + minSide * 0.4f, area)
            }
        }
        if (found.isEmpty()) return null
        // Best backed by consistent edges, with a small bonus for size (a box printed on the
        // page has edges too, but the sheet around it is bigger).
        val q = found.maxBy { it.second + 0.25f * sqrt(it.third / imgArea) }.first
        // Pull corners 0.5% towards the centre so no strip of table shows at the edges.
        val cx = (q[0] + q[2] + q[4] + q[6]) / 4f
        val cy = (q[1] + q[3] + q[5] + q[7]) / 4f
        return FloatArray(8) { k ->
            val v = if (k % 2 == 0) q[k] + (cx - q[k]) * 0.012f else q[k] + (cy - q[k]) * 0.012f
            (if (k % 2 == 0) v / w else v / h).coerceIn(0f, 1f)
        }
    }

    /** y where the line crosses the vertical centre of the image. */
    private fun rhoAtCenter(l: Line, w: Int, h: Int): Float {
        val s = SIN[l.theta]
        return if (abs(s) < 1e-3f) Float.MAX_VALUE else (l.rho - w / 2f * COS[l.theta]) / s
    }

    /** x where the line crosses the horizontal centre of the image. */
    private fun xAtCenter(l: Line, w: Int, h: Int): Float {
        val c = COS[l.theta]
        return if (abs(c) < 1e-3f) Float.MAX_VALUE else (l.rho - h / 2f * SIN[l.theta]) / c
    }

    private fun intersect(a: Line, b: Line): FloatArray? {
        val det = COS[a.theta] * SIN[b.theta] - SIN[a.theta] * COS[b.theta]
        if (abs(det) < 0.2f) return null // nearly parallel
        val x = (a.rho * SIN[b.theta] - b.rho * SIN[a.theta]) / det
        val y = (COS[a.theta] * b.rho - COS[b.theta] * a.rho) / det
        return floatArrayOf(x, y)
    }

    private fun convex(q: FloatArray): Boolean {
        var sign = 0
        for (k in 0 until 4) {
            val ax = q[(k + 1) % 4 * 2] - q[k * 2]; val ay = q[(k + 1) % 4 * 2 + 1] - q[k * 2 + 1]
            val bx = q[(k + 2) % 4 * 2] - q[(k + 1) % 4 * 2]; val by = q[(k + 2) % 4 * 2 + 1] - q[(k + 1) % 4 * 2 + 1]
            val cross = ax * by - ay * bx
            val s = if (cross > 0) 1 else -1
            if (sign == 0) sign = s else if (s != sign) return false
        }
        return true
    }

    fun polyArea(q: FloatArray): Float {
        var a = 0f
        for (k in 0 until 4) {
            val n = (k + 1) % 4
            a += q[k * 2] * q[n * 2 + 1] - q[n * 2] * q[k * 2 + 1]
        }
        return abs(a) / 2f
    }

    private fun dist(q: FloatArray, a: Int, b: Int) = hypot(q[a * 2] - q[b * 2], q[a * 2 + 1] - q[b * 2 + 1])

    /**
     * How well the segment is backed by one consistent edge. A paper border is light on one
     * side and dark on the other all along; wood grain, cloth and printed lines flip between
     * the two, so opposite-facing edge points cancel out. 0..1.
     */
    private fun sideSupport(
        edge: BooleanArray, mag: FloatArray, dir: FloatArray, w: Int, h: Int,
        x0: Float, y0: Float, x1: Float, y1: Float
    ): Float {
        val len = hypot(x1 - x0, y1 - y0)
        val n = max(8, len.toInt())
        // Unit normal of the side.
        val nx = -(y1 - y0) / max(1e-3f, len)
        val ny = (x1 - x0) / max(1e-3f, len)
        var pos = 0; var neg = 0; var seen = 0
        // Skip the ends: corners are often rounded, folded or out of frame.
        for (i in (n * 0.06f).toInt()..(n * 0.94f).toInt()) {
            val t = i / n.toFloat()
            val x = (x0 + (x1 - x0) * t).roundToInt(); val y = (y0 + (y1 - y0) * t).roundToInt()
            if (x < 1 || y < 1 || x >= w - 1 || y >= h - 1) continue
            seen++
            val c = y * w + x
            if (!edge[c]) continue
            // Direction from the strongest of the pixel and its 4 neighbours.
            var k = c
            for (o in intArrayOf(c - 1, c + 1, c - w, c + w)) if (mag[o] > mag[k]) k = o
            val d = cos(dir[k]) * nx + sin(dir[k]) * ny
            if (d > 0.3f) pos++ else if (d < -0.3f) neg++
        }
        // A side mostly outside the photo (page cut by the frame) gets partial credit.
        if (seen < n * 0.3f) return 0.5f
        return (max(pos, neg) - min(pos, neg) * 1.5f).coerceAtLeast(0f) / seen.toFloat()
    }
}
