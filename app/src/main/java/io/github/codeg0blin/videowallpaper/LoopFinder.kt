package io.github.codeg0blin.videowallpaper

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Finds trim points where a clip loops seamlessly.
 *
 * Every analysed frame is reduced to a tiny colour thumbnail (its
 * "signature"). A loop that plays samples [start, end) and then jumps back to
 * `start` looks seamless when the frame that would naturally come next
 * (`end`) looks like `start`, and — for continuous motion — the last frame
 * (`end - 1`) looks like the one just before the start (`start - 1`).
 * Scores are compared with the clip's normal frame-to-frame change, so a jump
 * no bigger than an ordinary step reads as "Seamless" whatever the footage.
 */
object LoopFinder {

    /** A found loop, in analysed-sample indices (end exclusive). */
    data class Loop(val start: Int, val end: Int, val score: Float, val ratio: Float)

    enum class Quality(val label: String) {
        SEAMLESS("Seamless"), VERY_SMOOTH("Very smooth"), SMOOTH("Smooth"), VISIBLE("Visible jump")
    }

    fun quality(ratio: Float): Quality = when {
        ratio <= 1.3f -> Quality.SEAMLESS
        ratio <= 2.2f -> Quality.VERY_SMOOTH
        ratio <= 4f -> Quality.SMOOTH
        else -> Quality.VISIBLE
    }

    /** Mean absolute difference per colour value (0..255). */
    fun distance(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += abs(a[i] - b[i])
        return s / a.size
    }

    /**
     * The [count] best loops at least [minSamples] long, not overlapping
     * each other (starts and ends at least [separation] samples apart).
     * Pure function — unit-tested.
     */
    fun find(sigs: List<FloatArray>, minSamples: Int, count: Int = 3, separation: Int = 5): List<Loop> {
        val n = sigs.size
        if (n < minSamples + 1 || minSamples < 2) return emptyList()
        // Typical change between consecutive frames (median), the yardstick.
        val steps = (1 until n).map { distance(sigs[it - 1], sigs[it]) }.sorted()
        val typical = max(steps[steps.size / 2], 0.5f)

        val candidates = ArrayList<Loop>()
        for (start in 0 until n - minSamples) {
            for (end in start + minSamples until n) {
                // `end` is the frame that would follow the loop's last frame.
                val jump = distance(sigs[end], sigs[start])
                val score = if (start >= 1) {
                    0.65f * jump + 0.35f * distance(sigs[end - 1], sigs[start - 1])
                } else jump
                candidates += Loop(start, end, score, score / typical)
            }
        }
        // Best first; on a near-tie prefer the longer loop (more of the video).
        candidates.sortWith(compareBy<Loop> { (it.score * 20).toInt() }.thenByDescending { it.end - it.start })
        val picked = ArrayList<Loop>()
        for (c in candidates) {
            if (picked.any { abs(it.start - c.start) < separation && abs(it.end - c.end) < separation }) continue
            picked += c
            if (picked.size == count) break
        }
        return picked
    }

    /** Tiny RGB signature of a frame (24 px wide, aspect kept). */
    private fun signature(frame: Bitmap): FloatArray {
        val w = 24
        val h = max(1, (24L * frame.height / frame.width).toInt())
        val small = Bitmap.createScaledBitmap(frame, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== frame) small.recycle()
        val out = FloatArray(px.size * 3)
        for (i in px.indices) {
            out[i * 3] = ((px[i] shr 16) and 0xff).toFloat()
            out[i * 3 + 1] = ((px[i] shr 8) and 0xff).toFloat()
            out[i * 3 + 2] = (px[i] and 0xff).toFloat()
        }
        return out
    }

    /** Signatures plus how many milliseconds each sample step is. */
    class Samples(val sigs: List<FloatArray>, val msPerSample: Double, val analysedMs: Long)

    /**
     * Decodes the first [maxMs] of the clip in order and keeps up to
     * [maxSamples] evenly spaced frames. Uses fast sequential decoding where
     * available (Android 9+), else frame-by-time lookups. [progress] gets 0..100.
     */
    fun sample(
        context: Context, uri: Uri, durationMs: Long,
        maxMs: Long = 30_000L, maxSamples: Int = 450, progress: (Int) -> Unit = {},
    ): Samples {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            val analysedMs = min(durationMs, maxMs)
            val frameCount = if (Build.VERSION.SDK_INT >= 28)
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull() ?: 0 else 0
            if (Build.VERSION.SDK_INT >= 28 && frameCount > 1 && durationMs > 0) {
                try {
                    val fps = frameCount * 1000.0 / durationMs
                    val total = min(frameCount, ceil(analysedMs * fps / 1000.0).toInt())
                    val stride = max(1, ceil(total.toDouble() / maxSamples).toInt())
                    val params = MediaMetadataRetriever.BitmapParams().apply { preferredConfig = Bitmap.Config.RGB_565 }
                    val sigs = ArrayList<FloatArray>()
                    var index = 0
                    while (index < total) {
                        val chunk = min(4, total - index)
                        val frames = r.getFramesAtIndex(index, chunk, params)
                        frames.forEachIndexed { k, f ->
                            if ((index + k) % stride == 0) sigs += signature(f)
                            f.recycle()
                        }
                        index += chunk
                        progress(index * 100 / total)
                    }
                    if (sigs.size >= 3) return Samples(sigs, stride * 1000.0 / fps, analysedMs)
                } catch (e: Exception) {
                    DiagLog.log("loop finder: sequential decode failed (${e.javaClass.simpleName}), using fallback")
                }
            }
            // Fallback: frames every ~100 ms by time.
            val step = max(100L, analysedMs / maxSamples)
            val sigs = ArrayList<FloatArray>()
            var t = 0L
            while (t < analysedMs) {
                r.getFrameAtTime(t * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)?.let {
                    sigs += signature(it)
                    it.recycle()
                }
                t += step
                progress((t * 100 / analysedMs).toInt().coerceAtMost(100))
            }
            return Samples(sigs, step.toDouble(), analysedMs)
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }
}
