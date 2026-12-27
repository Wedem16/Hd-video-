package com.example.engine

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
 * Upgraded OpenGL ES enhancement shader for Offline Fast Mode:
 * - Resolution-adaptive sampling radius so effects are clearly visible at 720p, 1080p, 2K, AND 4K
 * - Edge-preserving dual-ring bilateral luma + chroma denoise (smooths film grain & shadow noise)
 * - AMD CAS-inspired multi-scale Contrast-Adaptive Sharpening + unsharp mask with soft anti-halo limit
 * - HDR-safe luminance weights (BT.2020 when useHdr=true, BT.709 for SDR) with no highlight clipping in HDR
 */
@OptIn(UnstableApi::class)
class FastEnhanceGlEffect(
    private val sharpenStrength: Float,
    private val denoiseStrength: Float
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return FastEnhanceShaderProgram(
            useHdr = useHdr,
            sharpenStrength = sharpenStrength.coerceIn(0f, 1f),
            denoiseStrength = denoiseStrength.coerceIn(0f, 1f)
        )
    }
}

@OptIn(UnstableApi::class)
private class FastEnhanceShaderProgram(
    private val useHdr: Boolean,
    private val sharpenStrength: Float,
    private val denoiseStrength: Float
) : BaseGlShaderProgram(useHdr, /* inputTexturePoolCapacity= */ 1) {

    private var texelWidth = 1f / 1920f
    private var texelHeight = 1f / 1080f
    private var radiusScale = 1.5f

    private val glProgram: GlProgram = try {
        GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
            setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
            )
            setFloatsUniform("uTexTransformationMatrix", GlUtil.create4x4IdentityMatrix())
            setFloatsUniform("uTransformationMatrix", GlUtil.create4x4IdentityMatrix())
        }
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        val safeW = inputWidth.coerceAtLeast(1)
        val safeH = inputHeight.coerceAtLeast(1)
        texelWidth = 1f / safeW.toFloat()
        texelHeight = 1f / safeH.toFloat()
        // Scale filter kernel radius proportionally to resolution so 4K/2K aren't under-filtered
        val minDim = minOf(safeW, safeH).toFloat()
        radiusScale = (minDim / 480f).coerceIn(1.0f, 3.0f)
        return Size(safeW, safeH)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            glProgram.setFloatsUniform("uTexelSize", floatArrayOf(texelWidth, texelHeight))
            glProgram.setFloatUniform("uRadiusScale", radiusScale)
            glProgram.setFloatUniform("uDenoiseStrength", denoiseStrength)
            glProgram.setFloatUniform("uSharpenStrength", sharpenStrength)
            glProgram.setFloatUniform("uUseHdr", if (useHdr) 1.0f else 0.0f)
            glProgram.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try {
            glProgram.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            uniform mat4 uTransformationMatrix;
            uniform mat4 uTexTransformationMatrix;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = uTransformationMatrix * aFramePosition;
                vec4 texCoord = vec4(aFramePosition.xy * 0.5 + 0.5, 0.0, 1.0);
                vTexSamplingCoord = (uTexTransformationMatrix * texCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform vec2 uTexelSize;
            uniform float uRadiusScale;
            uniform float uDenoiseStrength;
            uniform float uSharpenStrength;
            uniform float uUseHdr;
            varying vec2 vTexSamplingCoord;

            float calcLuma(vec3 c) {
                vec3 weights = (uUseHdr > 0.5)
                    ? vec3(0.2627, 0.6780, 0.0593)
                    : vec3(0.2126, 0.7152, 0.0722);
                return dot(c, weights);
            }

            void main() {
                vec2 uv = vTexSamplingCoord;
                vec2 step1 = uTexelSize * uRadiusScale;
                vec2 step2 = step1 * 2.0;

                vec4 centerSample = texture2D(uTexSampler, uv);
                vec3 center = centerSample.rgb;

                // Inner ring (1x adaptive radius)
                vec3 n  = texture2D(uTexSampler, uv + vec2(0.0, -step1.y)).rgb;
                vec3 s  = texture2D(uTexSampler, uv + vec2(0.0,  step1.y)).rgb;
                vec3 e  = texture2D(uTexSampler, uv + vec2( step1.x, 0.0)).rgb;
                vec3 w  = texture2D(uTexSampler, uv + vec2(-step1.x, 0.0)).rgb;
                vec3 ne = texture2D(uTexSampler, uv + vec2( step1.x, -step1.y)).rgb;
                vec3 nw = texture2D(uTexSampler, uv + vec2(-step1.x, -step1.y)).rgb;
                vec3 se = texture2D(uTexSampler, uv + vec2( step1.x,  step1.y)).rgb;
                vec3 sw = texture2D(uTexSampler, uv + vec2(-step1.x,  step1.y)).rgb;

                // Outer cardinal ring (2x adaptive radius) for wide grain & macro detail
                vec3 n2 = texture2D(uTexSampler, uv + vec2(0.0, -step2.y)).rgb;
                vec3 s2 = texture2D(uTexSampler, uv + vec2(0.0,  step2.y)).rgb;
                vec3 e2 = texture2D(uTexSampler, uv + vec2( step2.x, 0.0)).rgb;
                vec3 w2 = texture2D(uTexSampler, uv + vec2(-step2.x, 0.0)).rgb;

                vec3 result = center;

                // 1. Dual-ring edge-preserving bilateral luma + chroma denoise
                if (uDenoiseStrength > 0.005) {
                    float sigma = mix(0.05, 0.34, uDenoiseStrength);
                    float invTwoSigmaSq = 1.0 / (2.0 * sigma * sigma);
                    vec3 acc = center;
                    float wSum = 1.0;

                    float lCenter = calcLuma(center);

                    float wt;
                    float diff;

                    diff = length(n - center) * 0.6 + abs(calcLuma(n) - lCenter) * 0.7;
                    wt = exp(-diff * diff * invTwoSigmaSq) * 1.1; acc += n * wt; wSum += wt;

                    diff = length(s - center) * 0.6 + abs(calcLuma(s) - lCenter) * 0.7;
                    wt = exp(-diff * diff * invTwoSigmaSq) * 1.1; acc += s * wt; wSum += wt;

                    diff = length(e - center) * 0.6 + abs(calcLuma(e) - lCenter) * 0.7;
                    wt = exp(-diff * diff * invTwoSigmaSq) * 1.1; acc += e * wt; wSum += wt;

                    diff = length(w - center) * 0.6 + abs(calcLuma(w) - lCenter) * 0.7;
                    wt = exp(-diff * diff * invTwoSigmaSq) * 1.1; acc += w * wt; wSum += wt;

                    diff = length(ne - center) * 0.6 + abs(calcLuma(ne) - lCenter) * 0.7;
                    wt = exp(-diff * diff * invTwoSigmaSq) * 0.8; acc += ne * wt; wSum += wt;

                    diff = length(nw - center) * 0.6 + abs(calcLuma(nw) - lCenter) * 0.7;
                    wt = exp(-diff * diff * invTwoSigmaSq) * 0.8; acc += nw * wt; wSum += wt;

                    diff = length(se - center) * 0.6 + abs(calcLuma(se) - lCenter) * 0.7;
                    wt = exp(-diff * diff * invTwoSigmaSq) * 0.8; acc += se * wt; wSum += wt;

                    diff = length(sw - center) * 0.6 + abs(calcLuma(sw) - lCenter) * 0.7;
                    wt = exp(-diff * diff * invTwoSigmaSq) * 0.8; acc += sw * wt; wSum += wt;

                    diff = length(n2 - center) * 0.6 + abs(calcLuma(n2) - lCenter) * 0.8;
                    wt = exp(-diff * diff * invTwoSigmaSq) * 0.65; acc += n2 * wt; wSum += wt;

                    diff = length(s2 - center) * 0.6 + abs(calcLuma(s2) - lCenter) * 0.8;
                    wt = exp(-diff * diff * invTwoSigmaSq) * 0.65; acc += s2 * wt; wSum += wt;

                    diff = length(e2 - center) * 0.6 + abs(calcLuma(e2) - lCenter) * 0.8;
                    wt = exp(-diff * diff * invTwoSigmaSq) * 0.65; acc += e2 * wt; wSum += wt;

                    diff = length(w2 - center) * 0.6 + abs(calcLuma(w2) - lCenter) * 0.8;
                    wt = exp(-diff * diff * invTwoSigmaSq) * 0.65; acc += w2 * wt; wSum += wt;

                    vec3 denoised = acc / max(wSum, 0.001);
                    result = mix(center, denoised, clamp(uDenoiseStrength * 0.95, 0.0, 0.95));
                }

                // 2. Multi-scale Contrast-Adaptive Sharpening (CAS-style) + clarity
                if (uSharpenStrength > 0.005) {
                    vec3 minLocal = min(result, min(min(n, s), min(e, w)));
                    vec3 maxLocal = max(result, max(max(n, s), max(e, w)));

                    // Fine detail high-pass
                    vec3 fineBlur = (n + s + e + w) * 0.16 + (ne + nw + se + sw) * 0.09;
                    float fineDetail = calcLuma(result - fineBlur);

                    // Mid-scale clarity high-pass
                    vec3 midBlur = (n2 + s2 + e2 + w2) * 0.25;
                    float midDetail = calcLuma(result - midBlur);

                    // Adaptive weight suppresses noise amplification in flat regions and avoids harsh clipping
                    float localContrast = max(0.02, calcLuma(maxLocal - minLocal));
                    float adaptiveGain = clamp(localContrast * 2.5, 0.35, 1.0);

                    float combinedDetail = (fineDetail * 0.72 + midDetail * 0.28) * adaptiveGain;
                    float strength = uSharpenStrength * 2.6;
                    float overshootLimit = mix(0.18, 0.42, uSharpenStrength);
                    float delta = clamp(combinedDetail * strength, -overshootLimit, overshootLimit);

                    result = result + vec3(delta);
                }

                // Preserve HDR highlight headroom (> 1.0) when processing Dolby Vision / HDR10 / HLG
                if (uUseHdr > 0.5) {
                    result = max(result, vec3(0.0));
                } else {
                    result = clamp(result, 0.0, 1.0);
                }

                gl_FragColor = vec4(result, centerSample.a);
            }
        """
    }
}
