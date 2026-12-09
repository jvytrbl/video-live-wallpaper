package io.github.codeg0blin.videowallpaper

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * How a video sits in the phone-shaped frame.
 *
 * FILL crops to cover the screen (what portrait videos want). GRADIENT and
 * BLACK fit the *whole* video (nothing cropped, nothing panned) and fill the
 * space around it: GRADIENT with softly drifting colour blobs made from the
 * video's own palette (like Spicetify's moving backgrounds), BLACK with bars.
 * The same GLSL ([GLSL]) draws the background in the editor preview and in
 * the export ([FramingEffect]).
 */
enum class FramingMode(val shaderValue: Float) { FILL(0f), GRADIENT(1f), BLACK(2f) }

object Framing {

    /**
     * Where a video of [videoAspect] (w/h) sits, fitted and centred, in a
     * frame of [frameAspect]: [x0, y0, x1, y1] as fractions, y down.
     */
    fun fitRect(videoAspect: Float, frameAspect: Float): FloatArray =
        if (videoAspect >= frameAspect) {
            val h = frameAspect / videoAspect
            floatArrayOf(0f, (1f - h) / 2f, 1f, (1f + h) / 2f)
        } else {
            val w = videoAspect / frameAspect
            floatArrayOf((1f - w) / 2f, 0f, (1f + w) / 2f, 1f)
        }

    /** Even canvas size for a fitted export: [maxWidth] wide, screen-shaped. */
    fun canvasSize(maxWidth: Int, screenW: Int, screenH: Int): IntArray {
        val w = max(2, maxWidth / 2 * 2)
        val h = max(2, (w.toLong() * screenH / screenW).toInt() / 2 * 2)
        return intArrayOf(w, h)
    }

    /**
     * The video's 4 main colours (r,g,b × 4, 0..1) from sample pixels:
     * k-means in RGB, then gently brightened/saturated so the gradient glows
     * instead of looking muddy. Ordered by how much of the picture they cover.
     */
    fun palette(pixels: IntArray): FloatArray {
        val n = pixels.size
        if (n == 0) return floatArrayOf(0.35f, 0.3f, 0.75f, 0.75f, 0.4f, 0.8f, 0.95f, 0.6f, 0.5f, 0.3f, 0.2f, 0.45f)
        val px = Array(n) { i ->
            val p = pixels[i]
            floatArrayOf(((p shr 16) and 0xff) / 255f, ((p shr 8) and 0xff) / 255f, (p and 0xff) / 255f)
        }
        // Initial centres: pixels at luminance quartiles (deterministic).
        val byLum = px.sortedBy { 0.2126f * it[0] + 0.7152f * it[1] + 0.0722f * it[2] }
        val k = 4
        val centres = Array(k) { j -> byLum[min(n - 1, (n * (2 * j + 1)) / (2 * k))].copyOf() }
        val counts = IntArray(k)
        val assign = IntArray(n)
        repeat(10) {
            for (i in 0 until n) {
                var best = 0
                var bestD = Float.MAX_VALUE
                for (j in 0 until k) {
                    val dr = px[i][0] - centres[j][0]; val dg = px[i][1] - centres[j][1]; val db = px[i][2] - centres[j][2]
                    val d = dr * dr + dg * dg + db * db
                    if (d < bestD) { bestD = d; best = j }
                }
                assign[i] = best
            }
            val sums = Array(k) { FloatArray(3) }
            counts.fill(0)
            for (i in 0 until n) {
                val j = assign[i]
                sums[j][0] += px[i][0]; sums[j][1] += px[i][1]; sums[j][2] += px[i][2]
                counts[j]++
            }
            for (j in 0 until k) if (counts[j] > 0) {
                centres[j][0] = sums[j][0] / counts[j]; centres[j][1] = sums[j][1] / counts[j]; centres[j][2] = sums[j][2] / counts[j]
            }
        }
        val order = (0 until k).sortedByDescending { counts[it] }
        val out = FloatArray(12)
        order.forEachIndexed { slot, j ->
            val c = vivid(centres[j])
            out[slot * 3] = c[0]; out[slot * 3 + 1] = c[1]; out[slot * 3 + 2] = c[2]
        }
        return out
    }

    /** Lift very dark colours and boost saturation a little. */
    private fun vivid(c: FloatArray): FloatArray {
        val l = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]
        val s = 1.25f
        var r = l + (c[0] - l) * s; var g = l + (c[1] - l) * s; var b = l + (c[2] - l) * s
        val minLum = 0.16f
        if (l < minLum) {
            val lift = minLum - l
            r += lift; g += lift; b += lift
        }
        return floatArrayOf(r.coerceIn(0f, 1f), g.coerceIn(0f, 1f), b.coerceIn(0f, 1f))
    }

    val UNIFORM_PALETTE = arrayOf("uPal0", "uPal1", "uPal2", "uPal3")

    /**
     * `vec3 background(vec2 p)`: the colour around the fitted video at frame
     * position p (0..1, y down). Uniforms: uPal0..3 (palette), uPhase (0..1,
     * one full drift per clip so loops are seamless), uCanvasAspect (w/h),
     * uBgMode (1 gradient, 2 black), uRect (video rect, for its soft shadow).
     */
    const val GLSL = """
        uniform vec3 uPal0;
        uniform vec3 uPal1;
        uniform vec3 uPal2;
        uniform vec3 uPal3;
        uniform float uPhase;
        uniform float uCanvasAspect;
        uniform float uBgMode;
        uniform vec4 uRect;
        float frHash(vec2 p) {
            vec3 p3 = fract(vec3(p.xyx) * 0.1031);
            p3 += dot(p3, p3.yzx + 33.33);
            return fract((p3.x + p3.y) * p3.z);
        }
        float frBlob(vec2 q, vec2 c, float r2) { vec2 d = q - c; return exp(-dot(d, d) / r2); }
        vec3 background(vec2 p) {
            vec3 col = vec3(0.0);
            if (uBgMode < 1.5) {
                float t = uPhase * 6.2831853;
                float a = uCanvasAspect;
                vec2 q = vec2(p.x * a, p.y);
                float w0 = frBlob(q, vec2((0.22 + 0.26 * sin(t)) * a, 0.18 + 0.14 * cos(t)), 0.045);
                float w1 = frBlob(q, vec2((0.80 + 0.20 * cos(t + 1.7)) * a, 0.34 + 0.18 * sin(t + 0.9)), 0.040);
                float w2 = frBlob(q, vec2((0.28 + 0.26 * sin(t + 3.1)) * a, 0.70 + 0.16 * cos(t + 2.2)), 0.045);
                float w3 = frBlob(q, vec2((0.74 + 0.22 * cos(t + 4.0)) * a, 0.88 + 0.12 * sin(t + 5.0)), 0.040);
                vec3 base = (uPal0 + uPal1 + uPal2 + uPal3) * 0.25 * 0.45;
                col = (uPal0 * w0 + uPal1 * w1 + uPal2 * w2 + uPal3 * w3 + base * 0.12) / (w0 + w1 + w2 + w3 + 0.12);
                col *= 0.92;
                // Soft shadow under the video so it floats above the glow.
                float dy = max(uRect.y - p.y, p.y - uRect.w);
                float dx = max(uRect.x - p.x, p.x - uRect.z);
                float dist = max(max(dx, dy), 0.0);
                col *= 1.0 - 0.35 * exp(-dist * 28.0);
                // Tiny dither so smooth gradients don't show 8-bit banding.
                col += (frHash(gl_FragCoord.xy) - 0.5) * (1.5 / 255.0);
            }
            return clamp(col, 0.0, 1.0);
        }
    """
}

/** Effect parameters the editor hands to both preview and export. */
class FramingParams(
    val mode: FramingMode,
    val rect: FloatArray,      // video rect in the frame, [x0, y0, x1, y1], y down
    val palette: FloatArray,   // 12 floats
    val canvasAspect: Float,
)

/**
 * Media3 effect: places the (already enhanced) video, fitted, on a
 * [canvasW] x [canvasH] canvas with the motion gradient or black around it.
 * The drift completes one cycle per [clipDurationUs] so the saved clip loops
 * without a jump in the background.
 */
@OptIn(UnstableApi::class)
class FramingEffect(
    private val params: FramingParams,
    private val canvasW: Int,
    private val canvasH: Int,
    private val clipDurationUs: Long,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        FramingShaderProgram(params, canvasW, canvasH, clipDurationUs, useHdr)
}

@OptIn(UnstableApi::class)
private class FramingShaderProgram(
    private val params: FramingParams,
    private val canvasW: Int,
    private val canvasH: Int,
    private val clipDurationUs: Long,
    useHdr: Boolean,
) : BaseGlShaderProgram(useHdr, 1) {
    private var firstUs = -1L

    private val program: GlProgram = try {
        GlProgram(VERTEX, FRAGMENT)
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }.also {
        it.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(canvasW, canvasH)

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        if (firstUs < 0) firstUs = presentationTimeUs
        val phase = if (clipDurationUs > 0)
            (((presentationTimeUs - firstUs).toDouble() / clipDurationUs) % 1.0).toFloat() else 0f
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            for (i in 0 until 4) {
                program.setFloatsUniform(Framing.UNIFORM_PALETTE[i], params.palette.copyOfRange(i * 3, i * 3 + 3))
            }
            program.setFloatUniform("uPhase", phase)
            program.setFloatUniform("uCanvasAspect", params.canvasAspect)
            program.setFloatUniform("uBgMode", params.mode.shaderValue)
            program.setFloatsUniform("uRect", params.rect)
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try {
            program.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    companion object {
        private const val VERTEX = """
            attribute vec4 aFramePosition;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
            }
        """
        private const val FRAGMENT = """
            precision mediump float;
            uniform sampler2D uTexSampler;
            varying vec2 vTexSamplingCoord;
        """ + Framing.GLSL + """
            void main() {
                vec2 p = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
                vec3 col;
                if (p.x >= uRect.x && p.x <= uRect.z && p.y >= uRect.y && p.y <= uRect.w) {
                    vec2 uv = (p - uRect.xy) / (uRect.zw - uRect.xy);
                    col = texture2D(uTexSampler, vec2(uv.x, 1.0 - uv.y)).rgb;
                } else {
                    col = background(p);
                }
                gl_FragColor = vec4(col, 1.0);
            }
        """
    }
}
