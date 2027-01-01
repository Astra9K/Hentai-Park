package com.hentaipark.hentai_park

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.opengl.GLES20
import android.os.SystemClock
import android.widget.Toast
import androidx.media3.common.PlaybackException
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener

@androidx.annotation.OptIn(UnstableApi::class)
internal object VideoUpscale {
    private val labels = listOf("关", "效率", "均衡", "质量")
    private fun settings(context: Context) = context.getSharedPreferences("video_rendering", Context.MODE_PRIVATE)
    private fun level(context: Context) = settings(context).getInt("upscale", 0).coerceIn(labels.indices)
    fun label(context: Context) = labels[level(context)]

    fun choose(activity: Activity, tr: (String) -> String) {
        if (activity.isFinishing || activity.isDestroyed) return
        AlertDialog.Builder(activity)
            .setTitle(tr("实时超分"))
            .setSingleChoiceItems(labels.map(tr).toTypedArray(), level(activity)) { dialog, value ->
                settings(activity).edit().putInt("upscale", value).apply()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    // Populate the effects pipeline before prepare. Only the playing pager slot runs the shader.
    fun attach(context: Context, player: ExoPlayer, tr: (String) -> String, paged: Boolean) {
        val app = context.applicationContext
        val prefs = settings(app)
        var activeLevel = -1
        var lastChange = 0L
        var drops = 0
        var since = 0L
        fun applyLevel() {
            val next = if (paged && !player.playWhenReady) 0 else level(app)
            if (activeLevel == next) return
            activeLevel = next
            lastChange = SystemClock.elapsedRealtime()
            drops = 0
            since = lastChange
            player.setVideoEffects(if (next == 0) emptyList() else listOf(EdgeUpscale(next)))
        }
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "upscale") applyLevel()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onPlayWhenReadyChanged(eventTime: AnalyticsListener.EventTime, playWhenReady: Boolean, reason: Int) {
                if (paged) applyLevel()
            }
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                val now = SystemClock.elapsedRealtime()
                if (activeLevel <= 0 || !player.isPlaying || now - lastChange < 3000) return
                player.videoFormat?.let { if (maxOf(it.width, it.height) >= maxEdge(activeLevel)) return }
                if (now - since > 5000) { since = now; drops = 0 }
                drops += droppedFrames
                if (drops >= 20 && elapsedMs < 5000) {
                    prefs.edit().putInt("upscale", activeLevel - 1).apply()
                    Toast.makeText(app, tr("已自动降低超分档位"), Toast.LENGTH_SHORT).show()
                }
            }
            override fun onPlayerReleased(eventTime: AnalyticsListener.EventTime) {
                prefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        })
        applyLevel()
    }

    fun recover(context: Context, player: ExoPlayer, failure: PlaybackException): Boolean {
        if (level(context) == 0 || failure.errorCode != PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED) return false
        settings(context).edit().putInt("upscale", 0).apply()
        player.prepare()
        return true
    }
}

private fun maxEdge(level: Int) = when (level) {
    1 -> 1280
    2 -> 1920
    else -> 2560
}

@androidx.annotation.OptIn(UnstableApi::class)
private class EdgeUpscale(val level: Int) : GlEffect {
    override fun isNoOp(inputWidth: Int, inputHeight: Int) =
        maxOf(inputWidth, inputHeight) >= maxEdge(level)

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): BaseGlShaderProgram =
        try { EdgeProgram(level, useHdr) } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
}

@androidx.annotation.OptIn(UnstableApi::class)
private class EdgeProgram(private val level: Int, private val hdr: Boolean) : BaseGlShaderProgram(hdr, 1) {
    // Sample luminance in source texels, limit enhancement to the local range,
    // and suppress low-contrast noise. The output target does the actual enlargement.
    private val shader = GlProgram("""
        attribute vec4 position;
        varying vec2 uv;
        void main() { gl_Position = position; uv = position.xy * 0.5 + 0.5; }
    """.trimIndent(), """
        precision highp float;
        varying vec2 uv;
        uniform sampler2D image;
        uniform vec2 stepUV;
        uniform float gain;
        float luma(vec2 p) { return dot(texture2D(image,p).rgb, vec3(0.2126,0.7152,0.0722)); }
        void main() {
            vec4 color = texture2D(image,uv);
            if (gain == 0.0) { gl_FragColor = color; return; }
            vec2 dx = vec2(stepUV.x,0.0), dy = vec2(0.0,stepUV.y);
            float y = dot(color.rgb, vec3(0.2126,0.7152,0.0722));
            float a = luma(uv-dx), b = luma(uv+dx), c = luma(uv-dy), d = luma(uv+dy);
            float lo = min(min(a,b),min(c,d)), hi = max(max(a,b),max(c,d));
            float blur = (a+b+c+d+4.0*y)/8.0;
            #if $level == 3
            float diag = luma(uv-dx-dy)+luma(uv+dx-dy)+luma(uv-dx+dy)+luma(uv+dx+dy);
            blur = (4.0*y+2.0*(a+b+c+d)+diag)/16.0;
            #endif
            float detail = (y-blur)*gain*smoothstep(0.015,0.09,hi-lo);
            float delta = clamp(y+detail,min(y,lo),max(y,hi))-y;
            gl_FragColor = vec4(clamp(color.rgb+delta,0.0,1.0),color.a);
        }
    """.trimIndent())

    init { shader.setBufferAttribute("position", GlUtil.getNormalizedCoordinateBounds(), 4) }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        val edge = maxOf(inputWidth, inputHeight)
        val limit = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, limit, 0)
        val cap = minOf(maxEdge(level), limit[0])
        val scale = if (hdr || edge >= cap) 1f else minOf(if (level == 1) 1.5f else 2f, cap.toFloat()/edge)
        shader.setFloatsUniform("stepUV", floatArrayOf(1f/inputWidth, 1f/inputHeight))
        shader.setFloatUniform("gain", if (scale == 1f) 0f else floatArrayOf(0f, .48f, .8f, 1f)[level])
        return Size((inputWidth * scale).toInt(), (inputHeight * scale).toInt())
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            shader.use()
            shader.setSamplerTexIdUniform("image", inputTexId, 0)
            shader.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e, presentationTimeUs) }
    }

    override fun release() {
        try { shader.delete() } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        finally { super.release() }
    }
}
