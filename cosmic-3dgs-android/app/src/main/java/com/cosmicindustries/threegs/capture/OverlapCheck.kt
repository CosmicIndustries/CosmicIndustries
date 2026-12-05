package com.cosmicindustries.threegs.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Photo-to-photo overlap check (build 005). The van scan split into three groups because
 * neighbouring photos were 20 to 40 degrees apart: too little shared view for the aligner
 * to join them. This compares each kept frame with the previous kept frame of the same pass
 * on small grayscale thumbnails: it slides one over the other, finds the best match, and
 * reports how much of the picture the two share.
 *
 * It's a guide, not the aligner: a turn, a step sideways or a zoom all read as a shift.
 * A match score under [MIN_MATCH] means the two photos don't look alike at all.
 */
class OverlapCheck {
    private var last: FloatArray? = null
    private var lastPass: Pass? = null

    /** Overlap with the previous kept frame of [pass], 0..1, or null for the first frame of a pass. */
    fun measure(file: File, pass: Pass): Result? {
        val thumb = thumbnail(file) ?: return null
        val prev = if (pass == lastPass) last else null
        last = thumb
        lastPass = pass
        return prev?.let { compare(it, thumb) }
    }

    /** Forget the previous frame (new pass, or the run was paused and the user moved). */
    fun reset() {
        last = null
        lastPass = null
    }

    data class Result(val overlap: Float, val match: Float)

    companion object {
        const val W = 64
        const val H = 48
        const val MIN_MATCH = 0.35f
        /** Below this the aligner tends to lose the link between two photos. */
        const val MIN_OVERLAP = 0.60f

        fun thumbnail(file: File): FloatArray? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= W * 4) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val big = BitmapFactory.decodeFile(file.path, opts) ?: return null
            val small = Bitmap.createScaledBitmap(big, W, H, true)
            if (small != big) big.recycle()
            val px = IntArray(W * H)
            small.getPixels(px, 0, W, 0, 0, W, H)
            small.recycle()
            return FloatArray(W * H) { i ->
                val c = px[i]
                0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
            }
        }

        /** Best shift of b against a (zero-mean normalized correlation), and the shared area at that shift. */
        fun compare(a: FloatArray, b: FloatArray): Result {
            var best = -1f
            var bestDx = 0
            var bestDy = 0
            val maxDx = W * 3 / 4
            val maxDy = H * 3 / 4
            var dy = -maxDy
            while (dy <= maxDy) {
                var dx = -maxDx
                while (dx <= maxDx) {
                    val score = zncc(a, b, dx, dy)
                    if (score > best) { best = score; bestDx = dx; bestDy = dy }
                    dx += 2
                }
                dy += 2
            }
            val shared = ((W - abs(bestDx)) * (H - abs(bestDy))).toFloat() / (W * H)
            return Result(overlap = if (best < MIN_MATCH) 0f else shared, match = best)
        }

        /** Correlation of a and b where b is moved by (dx, dy); needs a quarter of the picture to overlap. */
        private fun zncc(a: FloatArray, b: FloatArray, dx: Int, dy: Int): Float {
            val x0 = maxOf(0, dx)
            val x1 = minOf(W, W + dx)
            val y0 = maxOf(0, dy)
            val y1 = minOf(H, H + dy)
            val n = (x1 - x0) * (y1 - y0)
            if (n < W * H / 4) return -1f
            var sa = 0.0; var sb = 0.0; var saa = 0.0; var sbb = 0.0; var sab = 0.0
            for (y in y0 until y1) {
                val ra = y * W
                val rb = (y - dy) * W
                for (x in x0 until x1) {
                    val va = a[ra + x].toDouble()
                    val vb = b[rb + x - dx].toDouble()
                    sa += va; sb += vb; saa += va * va; sbb += vb * vb; sab += va * vb
                }
            }
            val ma = sa / n
            val mb = sb / n
            val cov = sab / n - ma * mb
            val va = saa / n - ma * ma
            val vb = sbb / n - mb * mb
            if (va <= 1e-6 || vb <= 1e-6) return -1f
            return (cov / sqrt(va * vb)).toFloat()
        }
    }
}
