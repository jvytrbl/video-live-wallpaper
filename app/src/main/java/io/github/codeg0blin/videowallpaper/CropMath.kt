package io.github.codeg0blin.videowallpaper

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Pure geometry for the editor's crop, kept separate so it can be unit-tested. */
object CropMath {

    /**
     * Converts a crop window in source pixels (y down) to Media3 Crop
     * arguments in normalised device coordinates (-1..1, y up):
     * [left, right, bottom, top].
     */
    fun toNdc(left: Float, top: Float, width: Float, height: Float, videoW: Int, videoH: Int): FloatArray =
        floatArrayOf(
            left / videoW * 2f - 1f,
            (left + width) / videoW * 2f - 1f,
            1f - (top + height) / videoH * 2f,
            1f - top / videoH * 2f,
        )

    /**
     * Output size for a crop of [cropW] x [cropH] source pixels: capped to
     * [maxWidth] when [optimize] is on (never upscaled), aspect preserved,
     * both sides even (encoders require it). Returns [width, height].
     */
    fun outputSize(cropW: Float, cropH: Float, optimize: Boolean, maxWidth: Int): IntArray {
        val w = even(if (optimize) min(maxWidth.toFloat(), cropW) else cropW)
        val h = even(w * cropH / cropW)
        return intArrayOf(w, h)
    }

    /**
     * Visible window [left, top, width, height] in source pixels for a frame
     * of [frameW] x [frameH] screen pixels showing the video at [zoom]
     * (1 = just covers the frame), centred as close to ([centerX], [centerY])
     * as the video's edges allow.
     */
    fun visibleRegion(
        frameW: Float, frameH: Float, videoW: Int, videoH: Int,
        zoom: Float, centerX: Float, centerY: Float,
    ): FloatArray {
        val s = max(frameW / videoW, frameH / videoH) * zoom
        val visW = min(frameW / s, videoW.toFloat())
        val visH = min(frameH / s, videoH.toFloat())
        val cx = centerX.coerceIn(visW / 2f, videoW - visW / 2f)
        val cy = centerY.coerceIn(visH / 2f, videoH - visH / 2f)
        return floatArrayOf(cx - visW / 2f, cy - visH / 2f, visW, visH)
    }

    private fun even(v: Float): Int = max(2, (v.roundToInt() / 2) * 2)
}
