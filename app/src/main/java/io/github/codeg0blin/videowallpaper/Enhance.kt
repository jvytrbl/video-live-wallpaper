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
import kotlin.math.ln

/**
 * Classic (non-AI) quality enhancement: denoise, sharpen and de-banding,
 * all 0..1. Like [ColorGrade], one GLSL function ([GLSL]) is shared by the
 * editor preview and the export ([EnhanceEffect]); it runs on the source
 * picture before cropping, so its strength is the same in both.
 *
 * Auto-enhance is not a filter here: [autoGrade] analyses a few frames and
 * returns a [ColorGrade] correction (exposure, contrast, white balance,
 * saturation) that the editor adds to the look.
 */
data class Enhance(
    val sharpen: Float = 0f,
    val denoise: Float = 0f,
    val deband: Float = 0f,
) {
    val isIdentity: Boolean get() = sharpen <= 0.001f && denoise <= 0.001f && deband <= 0.001f

    companion object {
        /**
         * `vec3 enhance(vec2 uv)`. The including shader defines
         * `SAMPLE(p)` (returns rgb at texture coordinate p) before this, and
         * sets `uTexel` to one source pixel in texture coordinates. The 3x3
         * kernels are symmetric, so a rotated texture matrix doesn't matter.
         */
        const val GLSL = """
            uniform float uSharpen;
            uniform float uDenoise;
            uniform float uDeband;
            uniform vec2 uTexel;
            float enhHash(vec2 p) {
                vec3 p3 = fract(vec3(p.xyx) * 0.1031);
                p3 += dot(p3, p3.yzx + 33.33);
                return fract((p3.x + p3.y) * p3.z);
            }
            float enhW(vec3 n, vec3 c, float k) { vec3 d = n - c; return exp(k * dot(d, d)); }
            vec3 enhance(vec2 uv) {
                vec3 c = SAMPLE(uv);
                if (uSharpen + uDenoise + uDeband < 0.001) return c;
                vec2 dx = vec2(uTexel.x, 0.0);
                vec2 dy = vec2(0.0, uTexel.y);
                vec3 n1 = SAMPLE(uv - dx); vec3 n2 = SAMPLE(uv + dx);
                vec3 n3 = SAMPLE(uv - dy); vec3 n4 = SAMPLE(uv + dy);
                vec3 n5 = SAMPLE(uv - dx - dy); vec3 n6 = SAMPLE(uv + dx - dy);
                vec3 n7 = SAMPLE(uv - dx + dy); vec3 n8 = SAMPLE(uv + dx + dy);
                vec3 box = (c + n1 + n2 + n3 + n4 + n5 + n6 + n7 + n8) / 9.0;

                // Denoise: edge-preserving average (neighbours that look alike count more).
                float sig = 0.03 + 0.16 * uDenoise;
                float k = -1.0 / (2.0 * sig * sig);
                float w1 = enhW(n1, c, k); float w2 = enhW(n2, c, k); float w3 = enhW(n3, c, k); float w4 = enhW(n4, c, k);
                float w5 = enhW(n5, c, k); float w6 = enhW(n6, c, k); float w7 = enhW(n7, c, k); float w8 = enhW(n8, c, k);
                vec3 acc = c + n1 * w1 + n2 * w2 + n3 * w3 + n4 * w4 + n5 * w5 + n6 * w6 + n7 * w7 + n8 * w8;
                float ws = 1.0 + w1 + w2 + w3 + w4 + w5 + w6 + w7 + w8;
                vec3 base = mix(c, acc / ws, uDenoise);

                // Sharpen: unsharp mask with "coring": differences too small to
                // be real detail (grain) are left alone; edges get crisper.
                vec3 detail = base - box;
                float core = 0.03 + 0.04 * uDenoise;
                detail *= smoothstep(core, core * 2.5, length(detail));
                base += detail * (uSharpen * 1.8);

                // De-band: look ~14 px away in 4 directions (randomly rotated per
                // pixel). If all are almost the same colour, this is a smooth
                // gradient cut into steps by compression: use their average.
                float ang = enhHash(gl_FragCoord.xy) * 6.2831853;
                vec2 d1 = vec2(cos(ang), sin(ang)) * 14.0;
                vec2 d2 = vec2(-d1.y, d1.x);
                vec3 f1 = SAMPLE(uv + d1 * uTexel); vec3 f2 = SAMPLE(uv - d1 * uTexel);
                vec3 f3 = SAMPLE(uv + d2 * uTexel); vec3 f4 = SAMPLE(uv - d2 * uTexel);
                vec3 dm = max(max(abs(f1 - c), abs(f2 - c)), max(abs(f3 - c), abs(f4 - c)));
                float flatness = 1.0 - smoothstep(0.016, 0.04, max(dm.r, max(dm.g, dm.b)));
                base = mix(base, (f1 + f2 + f3 + f4) * 0.25, flatness * uDeband);
                base += (enhHash(gl_FragCoord.yx + 17.0) - 0.5) * (1.5 / 255.0) * uDeband;
                return clamp(base, 0.0, 1.0);
            }
        """

        /**
         * Auto-enhance from sample pixels (ARGB ints from a few small
         * frames). Aims for a mid-level average, full contrast range,
         * neutral white balance and healthy saturation; every correction is
         * capped so it never looks overdone.
         */
        fun autoGrade(pixels: IntArray): ColorGrade {
            if (pixels.isEmpty()) return ColorGrade()
            val hist = IntArray(256)
            var sr = 0.0; var sg = 0.0; var sb = 0.0; var sat = 0.0
            for (p in pixels) {
                val r = (p shr 16) and 0xff; val g = (p shr 8) and 0xff; val b = p and 0xff
                val l = (0.2126 * r + 0.7152 * g + 0.0722 * b).toInt().coerceIn(0, 255)
                hist[l]++
                sr += r; sg += g; sb += b
                val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
                sat += if (mx == 0) 0.0 else (mx - mn).toDouble() / mx
            }
            val n = pixels.size.toDouble()
            fun pct(q: Double): Double {
                val target = q * n
                var acc = 0.0
                for (i in 0..255) { acc += hist[i]; if (acc >= target) return i / 255.0 }
                return 1.0
            }
            val lo = pct(0.02); val hi = pct(0.98); val mid = pct(0.5)
            val r = sr / n / 255.0; val g = sg / n / 255.0; val b = sb / n / 255.0
            val avgSat = sat / n

            // Exposure: bring the median toward 0.47 (in stops, 1 unit = 1.5 stops).
            val exposure = if (mid > 0.01) (ln(0.47 / mid) / ln(2.0) / 1.5).coerceIn(-0.5, 0.5) * 0.8 else 0.4
            // Contrast: stretch the 2–98% range toward ~0.94 wide; never flatten.
            val range = (hi - lo).coerceAtLeast(0.05)
            val contrast = ((0.94 / range - 1.0) / 0.8).coerceIn(0.0, 0.45) * 0.7
            // White balance (grey world): warmth moves R up / B down by 0.08 per unit.
            val warmth = (((b - r) / 2.0) / 0.08).coerceIn(-0.45, 0.45) * 0.7
            val tint = ((g - (r + b) / 2.0) / 0.06).coerceIn(-0.4, 0.4) * 0.6
            // Saturation: lift dull footage a little, leave colourful footage alone.
            val saturation = ((0.32 - avgSat) * 1.2).coerceIn(0.0, 0.25)
            return ColorGrade(
                exposure = exposure.toFloat(),
                contrast = contrast.toFloat(),
                warmth = warmth.toFloat(),
                tint = tint.toFloat(),
                saturation = saturation.toFloat(),
            )
        }
    }
}

/** Media3 effect that bakes [Enhance] into exported frames (before cropping). */
@OptIn(UnstableApi::class)
class EnhanceEffect(private val enhance: Enhance) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        EnhanceShaderProgram(enhance, useHdr)

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = enhance.isIdentity
}

@OptIn(UnstableApi::class)
private class EnhanceShaderProgram(private val enhance: Enhance, useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
    private var texelX = 0f
    private var texelY = 0f

    private val program: GlProgram = try {
        GlProgram(VERTEX, FRAGMENT)
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }.also {
        it.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        texelX = 1f / inputWidth.coerceAtLeast(1)
        texelY = 1f / inputHeight.coerceAtLeast(1)
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setFloatUniform("uSharpen", enhance.sharpen)
            program.setFloatUniform("uDenoise", enhance.denoise)
            program.setFloatUniform("uDeband", enhance.deband)
            program.setFloatsUniform("uTexel", floatArrayOf(texelX, texelY))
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
            #define SAMPLE(p) texture2D(uTexSampler, p).rgb
        """ + Enhance.GLSL + """
            void main() {
                gl_FragColor = vec4(enhance(vTexSamplingCoord), 1.0);
            }
        """
    }
}
