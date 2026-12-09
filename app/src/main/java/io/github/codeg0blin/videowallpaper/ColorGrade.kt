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
