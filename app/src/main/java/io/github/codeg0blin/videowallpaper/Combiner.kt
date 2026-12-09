package io.github.codeg0blin.videowallpaper

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.GLES20
import android.os.Build
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File
import kotlin.math.max

/**
 * Joins several videos into one clip, back to back, each scaled to cover a
 * portrait 1080-wide frame (screen aspect), silent, 30 fps. With [fade], each
 * clip fades in from and out to black. The result is a temporary file that
 * then opens in the editor for trimming, filters and saving.
 *
 * Must be started and used from the main thread (Transformer requires a
 * Looper).
 */
@OptIn(UnstableApi::class)
class Combiner(private val context: Context) {

    private var transformer: Transformer? = null
    private val progress = ProgressHolder()

    /** 0..100, or -1 when unknown. */
    fun progressPercent(): Int {
        val t = transformer ?: return -1
        return if (t.getProgress(progress) == Transformer.PROGRESS_STATE_AVAILABLE) progress.progress else -1
    }

    fun start(uris: List<Uri>, fade: Boolean, onDone: (File?, String?) -> Unit) {
        val (w, h) = outputSize()
        val items = uris.map { uri ->
            val effects = mutableListOf<Effect>(
                FrameDropEffect.createDefaultFrameDropEffect(30f),
                Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP),
            )
            if (fade) effects += FadeEffect(durationUs(uri))
            EditedMediaItem.Builder(MediaItem.fromUri(uri))
                .setRemoveAudio(true)
                .setEffects(Effects(emptyList(), effects))
                .build()
        }
        val out = File(context.cacheDir, "combined_${System.currentTimeMillis()}.mp4")
        val composition = Composition.Builder(EditedMediaItemSequence(items))
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
        val t = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer = null
                    DiagLog.log("combine: ${uris.size} clips done, ${out.length() / 1024} KB")
                    onDone(out, null)
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    transformer = null
                    out.delete()
                    DiagLog.log("combine failed ${exportException.errorCodeName}: ${exportException.message}")
                    onDone(null, exportException.errorCodeName)
                }
            })
            .build()
        transformer = t
        DiagLog.log("combine: ${uris.size} clips, ${w}x$h, fade=$fade")
        t.start(composition, out.absolutePath)
    }

    fun cancel() {
        transformer?.cancel()
        transformer = null
    }

    private fun durationUs(uri: Uri): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, uri)
            (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000L
        } catch (e: Exception) {
            0L
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }

    @Suppress("DEPRECATION")
    private fun outputSize(): Pair<Int, Int> {
        val wm = context.getSystemService(WindowManager::class.java)
        var sw: Int
        var sh: Int
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            sw = b.width(); sh = b.height()
        } else {
            val m = android.util.DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(m)
            sw = m.widthPixels; sh = m.heightPixels
        }
        if (sw > sh) sw = sh.also { sh = sw }
        val w = 1080
        val h = max(2, (w.toLong() * sh / sw).toInt() / 2 * 2)
        return w to h
    }

    companion object {
        /** Deletes combined clips left over from earlier sessions. */
        fun cleanUp(context: Context) {
            context.cacheDir.listFiles { f -> f.name.startsWith("combined_") }?.forEach { it.delete() }
        }
    }
}

/**
 * Fades a clip in from black over its first [FADE_US] and out to black over
 * its last. Time is measured from the first frame this effect sees, so it
 * works whatever timestamps the sequence gives each clip.
 */
@OptIn(UnstableApi::class)
private class FadeEffect(private val clipDurationUs: Long) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        FadeShaderProgram(clipDurationUs, useHdr)

    companion object {
        const val FADE_US = 350_000L
    }
}

@OptIn(UnstableApi::class)
private class FadeShaderProgram(private val clipDurationUs: Long, useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
    private var firstUs = -1L

    private val program: GlProgram = try {
        GlProgram(VERTEX, FRAGMENT)
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }.also {
        it.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(inputWidth, inputHeight)

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        if (firstUs < 0) firstUs = presentationTimeUs
        val t = presentationTimeUs - firstUs
        val fin = (t.toFloat() / FadeEffect.FADE_US).coerceIn(0f, 1f)
        val fout = if (clipDurationUs > 0) ((clipDurationUs - t).toFloat() / FadeEffect.FADE_US).coerceIn(0f, 1f) else 1f
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setFloatUniform("uLevel", minOf(fin, fout))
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
            uniform float uLevel;
            varying vec2 vTexSamplingCoord;
            void main() {
                vec4 s = texture2D(uTexSampler, vTexSamplingCoord);
                gl_FragColor = vec4(s.rgb * uLevel, s.a);
            }
        """
    }
}
