package com.photo_editor.my_photo_editor.ui.gallery

import android.graphics.Bitmap
import coil.size.Size
import coil.transform.Transformation

/**
 * Crops a square around a face. [box] is left, top, right, bottom as fractions of the photo,
 * so it works on whatever size Coil decoded. The face gets some margin, like a profile picture.
 */
class FaceCropTransformation(private val box: FloatArray) : Transformation {

    override val cacheKey: String = "faceCrop-" + box.joinToString(",")

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val w = input.width
        val h = input.height
        val cx = (box[0] + box[2]) / 2f * w
        val cy = (box[1] + box[3]) / 2f * h
        val side = (maxOf((box[2] - box[0]) * w, (box[3] - box[1]) * h) * MARGIN)
            .coerceAtMost(minOf(w, h).toFloat()).toInt().coerceAtLeast(1)
        val left = (cx - side / 2f).toInt().coerceIn(0, w - side)
        val top = (cy - side / 2f).toInt().coerceIn(0, h - side)
        return Bitmap.createBitmap(input, left, top, side, side)
    }

    private companion object {
        const val MARGIN = 1.6f
    }
}
