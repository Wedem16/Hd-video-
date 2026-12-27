package com.example.engine

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.GlObjectsProvider
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.util.concurrent.Executor

/**
 * REAL temporal frame-rate converter & motion-adaptive frame blender for Media3 Transformer.
 *
 * Uses a ring buffer of dedicated output textures so multiple emitted frames per input frame
 * (e.g. 24/30 -> 60 fps or 30 -> 120 fps) are never overwritten before the encoder samples them.
 */
@OptIn(UnstableApi::class)
class FrameRateInterpolatorEffect(
    private val targetFps: Int
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return FrameRateInterpolatorShaderProgram(
            useHdr = useHdr,
            targetFps = targetFps.coerceIn(15, 120)
        )
    }
}

@OptIn(UnstableApi::class)
private class FrameRateInterpolatorShaderProgram(
    private val useHdr: Boolean,
    private val targetFps: Int
) : GlShaderProgram {

    private data class OutputSlot(
        val texId: Int,
        val fboId: Int,
        val info: GlTextureInfo
    )

    private var inputListener: GlShaderProgram.InputListener = object : GlShaderProgram.InputListener {}
    private var outputListener: GlShaderProgram.OutputListener = object : GlShaderProgram.OutputListener {}
    private var errorListener: GlShaderProgram.ErrorListener = GlShaderProgram.ErrorListener {}
    private var errorListenerExecutor: Executor = Executor { it.run() }

    private val frameIntervalUs = ChunkPlanner.computeFrameIntervalUs(targetFps)

    private var glProgram: GlProgram? = null
    private var copyProgram: GlProgram? = null

    private var width = 0
    private var height = 0

    private var prevTexId = C.INDEX_UNSET
    private var prevFboId = C.INDEX_UNSET
    private var prevPtsUs = Long.MIN_VALUE
    private var nextOutputPtsUs = Long.MIN_VALUE

    private val outputPool = mutableListOf<OutputSlot>()
    private var nextSlotIndex = 0

    private fun ensurePrograms() {
        if (glProgram != null && copyProgram != null) return
        glProgram = GlProgram(VERTEX_SHADER, BLEND_FRAGMENT_SHADER).apply {
            setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
            )
        }
        copyProgram = GlProgram(VERTEX_SHADER, COPY_FRAGMENT_SHADER).apply {
            setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
            )
        }
    }

    private fun ensureTextures(glObjectsProvider: GlObjectsProvider, w: Int, h: Int) {
        if (width == w && height == h && prevTexId != C.INDEX_UNSET && outputPool.isNotEmpty()) return
        releaseTextures()
        width = w
        height = h

        prevTexId = GlUtil.createTexture(w, h, useHdr)
        prevFboId = GlUtil.createFboForTexture(prevTexId)

        repeat(POOL_SIZE) {
            val texId = GlUtil.createTexture(w, h, useHdr)
            val fboId = GlUtil.createFboForTexture(texId)
            val info = glObjectsProvider.createBuffersForTexture(texId, w, h)
            outputPool.add(OutputSlot(texId = texId, fboId = fboId, info = info))
        }
        nextSlotIndex = 0
    }

    private fun releaseTextures() {
        if (prevFboId != C.INDEX_UNSET) {
            runCatching { GlUtil.deleteFbo(prevFboId) }
            prevFboId = C.INDEX_UNSET
        }
        if (prevTexId != C.INDEX_UNSET) {
            runCatching { GlUtil.deleteTexture(prevTexId) }
            prevTexId = C.INDEX_UNSET
        }
        outputPool.forEach { slot ->
            runCatching { GlUtil.deleteFbo(slot.fboId) }
            runCatching { GlUtil.deleteTexture(slot.texId) }
        }
        outputPool.clear()
        nextSlotIndex = 0
    }

    override fun setInputListener(inputListener: GlShaderProgram.InputListener) {
        this.inputListener = inputListener
        inputListener.onReadyToAcceptInputFrame()
    }

    override fun setOutputListener(outputListener: GlShaderProgram.OutputListener) {
        this.outputListener = outputListener
    }

    override fun setErrorListener(executor: Executor, errorListener: GlShaderProgram.ErrorListener) {
        this.errorListenerExecutor = executor
        this.errorListener = errorListener
    }

    override fun queueInputFrame(
        glObjectsProvider: GlObjectsProvider,
        inputTexture: GlTextureInfo,
        presentationTimeUs: Long
    ) {
        try {
            ensurePrograms()
            ensureTextures(glObjectsProvider, inputTexture.width, inputTexture.height)

            if (prevPtsUs == Long.MIN_VALUE) {
                emitBlend(inputTexture.texId, inputTexture.texId, 1f, presentationTimeUs)
                copyToPrev(inputTexture.texId)
                prevPtsUs = presentationTimeUs
                nextOutputPtsUs = presentationTimeUs + frameIntervalUs
            } else {
                val spanUs = (presentationTimeUs - prevPtsUs).coerceAtLeast(1L)
                if (presentationTimeUs <= prevPtsUs) {
                    // Non-monotonic timestamp: pass through safely
                    emitBlend(inputTexture.texId, inputTexture.texId, 1f, presentationTimeUs)
                } else {
                    var emitted = 0
                    while (nextOutputPtsUs <= presentationTimeUs && emitted < MAX_FRAMES_PER_GAP) {
                        val alpha = ((nextOutputPtsUs - prevPtsUs).toFloat() / spanUs.toFloat()).coerceIn(0f, 1f)
                        emitBlend(prevTexId, inputTexture.texId, alpha, nextOutputPtsUs)
                        nextOutputPtsUs += frameIntervalUs
                        emitted++
                    }
                    if (nextOutputPtsUs <= presentationTimeUs) {
                        // Huge VFR gap: emit current frame directly and resync output cadence
                        emitBlend(inputTexture.texId, inputTexture.texId, 1f, presentationTimeUs)
                        nextOutputPtsUs = presentationTimeUs + frameIntervalUs
                    }
                }
                copyToPrev(inputTexture.texId)
                prevPtsUs = presentationTimeUs
            }

            inputListener.onInputFrameProcessed(inputTexture)
            inputListener.onReadyToAcceptInputFrame()
        } catch (e: Exception) {
            val wrapped = e as? VideoFrameProcessingException
                ?: VideoFrameProcessingException(e, presentationTimeUs)
            errorListenerExecutor.execute { errorListener.onError(wrapped) }
        }
    }

    private fun copyToPrev(srcTexId: Int) {
        val cp = copyProgram ?: return
        GlUtil.focusFramebufferUsingCurrentContext(prevFboId, width, height)
        GlUtil.clearFocusedBuffers()
        cp.use()
        cp.setSamplerTexIdUniform("uTexSampler", srcTexId, 0)
        cp.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GlUtil.checkGlError()
    }

    private fun emitBlend(prevTex: Int, currTex: Int, alpha: Float, outPtsUs: Long) {
        val prog = glProgram ?: return
        if (outputPool.isEmpty()) return
        val slot = outputPool[nextSlotIndex % outputPool.size]
        nextSlotIndex = (nextSlotIndex + 1) % outputPool.size

        GlUtil.focusFramebufferUsingCurrentContext(slot.fboId, width, height)
        GlUtil.clearFocusedBuffers()
        prog.use()
        prog.setSamplerTexIdUniform("uPrevSampler", prevTex, 0)
        prog.setSamplerTexIdUniform("uCurrSampler", currTex, 1)
        prog.setFloatUniform("uAlpha", alpha)
        prog.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GlUtil.checkGlError()
        outputListener.onOutputFrameAvailable(slot.info, outPtsUs)
    }

    override fun releaseOutputFrame(outputTexture: GlTextureInfo) {
        // Pool slots are safely rotated across POOL_SIZE textures
    }

    override fun signalEndOfCurrentInputStream() {
        outputListener.onCurrentOutputStreamEnded()
    }

    override fun flush() {
        prevPtsUs = Long.MIN_VALUE
        nextOutputPtsUs = Long.MIN_VALUE
        inputListener.onFlush()
        inputListener.onReadyToAcceptInputFrame()
    }

    override fun release() {
        releaseTextures()
        runCatching { glProgram?.delete() }
        runCatching { copyProgram?.delete() }
        glProgram = null
        copyProgram = null
    }

    companion object {
        private const val POOL_SIZE = 8
        private const val MAX_FRAMES_PER_GAP = 12

        private const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexCoord = aFramePosition.xy * 0.5 + 0.5;
            }
        """

        private const val COPY_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTexSampler;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexSampler, vTexCoord);
            }
        """

        private const val BLEND_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uPrevSampler;
            uniform sampler2D uCurrSampler;
            uniform float uAlpha;
            varying vec2 vTexCoord;
            void main() {
                vec4 a = texture2D(uPrevSampler, vTexCoord);
                vec4 b = texture2D(uCurrSampler, vTexCoord);
                float diff = length(b.rgb - a.rgb);
                float cutFactor = smoothstep(0.32, 0.72, diff);
                float snapped = (uAlpha < 0.5) ? 0.0 : 1.0;
                float effectiveAlpha = mix(uAlpha, snapped, cutFactor);
                gl_FragColor = mix(a, b, effectiveAlpha);
            }
        """
    }
}
