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

/**
 * A color "look": exposure, contrast, shadows, filters and so on.
 *
 * The same GLSL function ([GLSL]) is used by the editor's live preview
 * (VideoFrameRenderer.drawEditorFrame) and by the export ([ColorGradeEffect]),
 * so the saved video looks like the preview. Both run on gamma-encoded SDR
 * colors (the export tone-maps HDR to SDR and uses Media3's default working
 * color space), which is also what the preview samples.
 *
 * Ranges: values marked ±1 are centred on 0 (no change); vignette and fade
 * go from 0 (off) to 1 (strongest).
 */
data class ColorGrade(
    val exposure: Float = 0f,   // ±1  → ±1.5 stops
    val brightness: Float = 0f, // ±1
    val contrast: Float = 0f,   // ±1
    val shadows: Float = 0f,    // ±1  (negative = deeper shadows)
    val highlights: Float = 0f, // ±1
    val saturation: Float = 0f, // ±1  (-1 = black & white)
    val warmth: Float = 0f,     // ±1  (negative = cooler/blue)
    val tint: Float = 0f,       // ±1  (negative = green, positive = magenta)
    val vignette: Float = 0f,   // 0..1
    val fade: Float = 0f,       // 0..1
) {
    val isIdentity: Boolean get() = this == ColorGrade()

    fun get(a: Adjustment): Float = when (a) {
        Adjustment.EXPOSURE -> exposure
        Adjustment.BRIGHTNESS -> brightness
        Adjustment.CONTRAST -> contrast
        Adjustment.SHADOWS -> shadows
        Adjustment.HIGHLIGHTS -> highlights
        Adjustment.SATURATION -> saturation
        Adjustment.WARMTH -> warmth
        Adjustment.TINT -> tint
        Adjustment.VIGNETTE -> vignette
        Adjustment.FADE -> fade
    }

    fun with(a: Adjustment, v: Float): ColorGrade {
        val x = v.coerceIn(a.min, 1f)
        return when (a) {
            Adjustment.EXPOSURE -> copy(exposure = x)
            Adjustment.BRIGHTNESS -> copy(brightness = x)
            Adjustment.CONTRAST -> copy(contrast = x)
            Adjustment.SHADOWS -> copy(shadows = x)
            Adjustment.HIGHLIGHTS -> copy(highlights = x)
            Adjustment.SATURATION -> copy(saturation = x)
            Adjustment.WARMTH -> copy(warmth = x)
            Adjustment.TINT -> copy(tint = x)
            Adjustment.VIGNETTE -> copy(vignette = x)
            Adjustment.FADE -> copy(fade = x)
        }
    }

    /** Every value multiplied by [f] (filter intensity: 0 = off, 1 = full). */
    fun scaled(f: Float): ColorGrade = ColorGrade(
        exposure * f, brightness * f, contrast * f, shadows * f, highlights * f,
        saturation * f, warmth * f, tint * f, vignette * f, fade * f,
    )

    /** Adds two looks (a filter plus the user's slider tweaks), kept in range. */
    operator fun plus(o: ColorGrade): ColorGrade {
        var r = ColorGrade()
        for (a in Adjustment.values()) r = r.with(a, get(a) + o.get(a))
        return r
    }

    /**
     * CPU copy of [GLSL] for small previews (filter thumbnails). Mirrors the
     * shader line by line so thumbnails match the real result. Takes and
     * returns gamma-encoded RGB in 0..1; px/py is the position in the frame.
     */
    fun apply(rgb: FloatArray, px: Float, py: Float) {
        var r = rgb[0]; var g = rgb[1]; var b = rgb[2]
        val e = Math.pow(2.0, exposure * 1.5).toFloat()
        r *= e; g *= e; b *= e
        r += brightness * 0.25f; g += brightness * 0.25f; b += brightness * 0.25f
        val k = 1f + contrast * 0.8f
        r = (r - 0.5f) * k + 0.5f; g = (g - 0.5f) * k + 0.5f; b = (b - 0.5f) * k + 0.5f
        var l = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
        val sh = shadows * 0.3f * (1f - smooth(0f, 0.55f, l))
        val hi = highlights * 0.3f * smooth(0.45f, 1f, l)
        r += sh + hi; g += sh + hi; b += sh + hi
        r += warmth * 0.08f + tint * 0.03f; g += -tint * 0.06f; b += -warmth * 0.08f + tint * 0.03f
        l = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val s = 1f + saturation
        r = l + (r - l) * s; g = l + (g - l) * s; b = l + (b - l) * s
        r += (r * 0.82f + 0.13f - r) * fade; g += (g * 0.82f + 0.13f - g) * fade; b += (b * 0.82f + 0.13f - b) * fade
        val dx = px - 0.5f; val dy = py - 0.5f
        val v = 1f - vignette * 0.9f * smooth(0.3f, 0.75f, Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat())
        rgb[0] = (r * v).coerceIn(0f, 1f); rgb[1] = (g * v).coerceIn(0f, 1f); rgb[2] = (b * v).coerceIn(0f, 1f)
    }

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Applies this look to a copy of a (small) bitmap. */
    fun applyTo(src: android.graphics.Bitmap): android.graphics.Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val c = FloatArray(3)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x; val p = px[i]
            c[0] = ((p shr 16) and 0xff) / 255f; c[1] = ((p shr 8) and 0xff) / 255f; c[2] = (p and 0xff) / 255f
            apply(c, (x + 0.5f) / w, (y + 0.5f) / h)
            px[i] = (0xff shl 24) or ((c[0] * 255f + 0.5f).toInt() shl 16) or ((c[1] * 255f + 0.5f).toInt() shl 8) or (c[2] * 255f + 0.5f).toInt()
        }
        return android.graphics.Bitmap.createBitmap(px, w, h, android.graphics.Bitmap.Config.ARGB_8888)
    }

    /** Uniform values in the order of [UNIFORM_NAMES]. */
    fun uniformValues(): FloatArray = floatArrayOf(
        exposure, brightness, contrast, shadows, highlights,
        saturation, warmth, tint, vignette, fade,
    )

    enum class Adjustment(val label: String, val min: Float) {
        EXPOSURE("Exposure", -1f),
        BRIGHTNESS("Brightness", -1f),
        CONTRAST("Contrast", -1f),
        SHADOWS("Shadows", -1f),
        HIGHLIGHTS("Highlights", -1f),
        SATURATION("Saturation", -1f),
        WARMTH("Warmth", -1f),
        TINT("Tint", -1f),
        VIGNETTE("Vignette", 0f),
        FADE("Fade", 0f),
    }

    enum class Preset(val label: String, val grade: ColorGrade) {
        NONE("Original", ColorGrade()),
        BW("B&W", ColorGrade(saturation = -1f, contrast = 0.1f)),
        NOIR("Noir", ColorGrade(
            saturation = -1f, exposure = -0.25f, contrast = 0.3f,
            shadows = -0.2f, highlights = 0.2f, vignette = 0.45f,
        )),
        WARM("Warm", ColorGrade(warmth = 0.6f, saturation = 0.1f)),
        COOL("Cool", ColorGrade(warmth = -0.6f, saturation = -0.05f)),
        VINTAGE("Vintage", ColorGrade(
            fade = 0.45f, warmth = 0.35f, saturation = -0.3f, contrast = -0.1f, vignette = 0.3f,
        )),
        FADE("Fade", ColorGrade(fade = 0.6f, saturation = -0.15f, contrast = -0.15f)),
    }

    companion object {
        val UNIFORM_NAMES = arrayOf(
            "uExposure", "uBrightness", "uContrast", "uShadows", "uHighlights",
            "uSaturation", "uWarmth", "uTint", "uVignette", "uFade",
        )

        /**
         * `vec3 grade(vec3 color, vec2 pos)`: color is gamma-encoded RGB
         * 0..1, pos is the pixel's position in the output frame (0..1).
         * Every uniform must influence the result (Media3's GlProgram
         * rejects uniforms the compiler optimised away).
         */
        const val GLSL = """
            uniform float uExposure;
            uniform float uBrightness;
            uniform float uContrast;
            uniform float uShadows;
            uniform float uHighlights;
            uniform float uSaturation;
            uniform float uWarmth;
            uniform float uTint;
            uniform float uVignette;
            uniform float uFade;
            const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
            vec3 grade(vec3 c, vec2 pos) {
                c *= exp2(uExposure * 1.5);
                c += uBrightness * 0.25;
                c = (c - 0.5) * (1.0 + uContrast * 0.8) + 0.5;
                float l = clamp(dot(c, LUMA), 0.0, 1.0);
                c += uShadows * 0.3 * (1.0 - smoothstep(0.0, 0.55, l));
                c += uHighlights * 0.3 * smoothstep(0.45, 1.0, l);
                c += vec3(uWarmth * 0.08 + uTint * 0.03, -uTint * 0.06, -uWarmth * 0.08 + uTint * 0.03);
                l = dot(c, LUMA);
                c = mix(vec3(l), c, 1.0 + uSaturation);
                c = mix(c, c * 0.82 + 0.13, uFade);
                float d = length(pos - 0.5);
                c *= 1.0 - uVignette * 0.9 * smoothstep(0.3, 0.75, d);
                return clamp(c, 0.0, 1.0);
            }
        """
    }
}

/** Media3 effect that bakes a [ColorGrade] into exported frames. */
@OptIn(UnstableApi::class)
class ColorGradeEffect(private val grade: ColorGrade) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        ColorGradeShaderProgram(grade, useHdr)

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = grade.isIdentity
}

@OptIn(UnstableApi::class)
private class ColorGradeShaderProgram(
    private val grade: ColorGrade,
    useHdr: Boolean,
) : BaseGlShaderProgram(useHdr, 1) {

    private val program: GlProgram = try {
        GlProgram(VERTEX, FRAGMENT)
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }.also {
        it.setBufferAttribute(
            "aFramePosition",
            GlUtil.getNormalizedCoordinateBounds(),
            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
        )
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(inputWidth, inputHeight)

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            val values = grade.uniformValues()
            ColorGrade.UNIFORM_NAMES.forEachIndexed { i, name -> program.setFloatUniform(name, values[i]) }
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
        """ + ColorGrade.GLSL + """
            void main() {
                vec4 s = texture2D(uTexSampler, vTexSamplingCoord);
                gl_FragColor = vec4(grade(s.rgb, vTexSamplingCoord), s.a);
            }
        """
    }
}
