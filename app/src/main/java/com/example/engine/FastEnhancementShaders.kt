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
 * Custom OpenGL ES 2.0/3.0 enhancement shader for Fast Mode:
 * - Edge-preserving 3x3 bilateral-style spatial noise reduction (preserves sharp edges while smoothing grain)
 * - Luminance-weighted unsharp-mask sharpening with halo/ringing clamping
 * - Subtle local micro-contrast boost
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
    useHdr: Boolean,
    private val sharpenStrength: Float,
    private val denoiseStrength: Float
) : BaseGlShaderProgram(useHdr, /* inputTexturePoolCapacity= */ 1) {

    private var texelWidth = 1f / 1920f
    private var texelHeight = 1f / 1080f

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
        return Size(safeW, safeH)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            glProgram.setFloatsUniform("uTexelSize", floatArrayOf(texelWidth, texelHeight))
            glProgram.setFloatUniform("uDenoiseStrength", denoiseStrength)
            glProgram.setFloatUniform("uSharpenStrength", sharpenStrength)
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
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform vec2 uTexelSize;
            uniform float uDenoiseStrength;
            uniform float uSharpenStrength;
            varying vec2 vTexSamplingCoord;

            float luma(vec3 c) {
                return dot(c, vec3(0.2126, 0.7152, 0.0722));
            }

            void main() {
                vec2 uv = vTexSamplingCoord;
                vec4 centerSample = texture2D(uTexSampler, uv);
                vec3 center = centerSample.rgb;

                // 3x3 neighborhood samples
                vec3 n  = texture2D(uTexSampler, uv + vec2(0.0, -uTexelSize.y)).rgb;
                vec3 s  = texture2D(uTexSampler, uv + vec2(0.0,  uTexelSize.y)).rgb;
                vec3 e  = texture2D(uTexSampler, uv + vec2( uTexelSize.x, 0.0)).rgb;
                vec3 w  = texture2D(uTexSampler, uv + vec2(-uTexelSize.x, 0.0)).rgb;
                vec3 ne = texture2D(uTexSampler, uv + vec2( uTexelSize.x, -uTexelSize.y)).rgb;
                vec3 nw = texture2D(uTexSampler, uv + vec2(-uTexelSize.x, -uTexelSize.y)).rgb;
                vec3 se = texture2D(uTexSampler, uv + vec2( uTexelSize.x,  uTexelSize.y)).rgb;
                vec3 sw = texture2D(uTexSampler, uv + vec2(-uTexelSize.x,  uTexelSize.y)).rgb;

                vec3 result = center;

                // 1. Edge-preserving bilateral-style denoise
                if (uDenoiseStrength > 0.01) {
                    float sigma = mix(0.04, 0.18, uDenoiseStrength);
                    float invTwoSigmaSq = 1.0 / (2.0 * sigma * sigma);
                    vec3 acc = center * 1.4;
                    float wSum = 1.4;

                    vec3 s0 = n;  float d0 = luma(abs(s0 - center)); float wt0 = exp(-d0 * d0 * invTwoSigmaSq) * 1.0; acc += s0 * wt0; wSum += wt0;
                    vec3 s1 = s;  float d1 = luma(abs(s1 - center)); float wt1 = exp(-d1 * d1 * invTwoSigmaSq) * 1.0; acc += s1 * wt1; wSum += wt1;
                    vec3 s2 = e;  float d2 = luma(abs(s2 - center)); float wt2 = exp(-d2 * d2 * invTwoSigmaSq) * 1.0; acc += s2 * wt2; wSum += wt2;
                    vec3 s3 = w;  float d3 = luma(abs(s3 - center)); float wt3 = exp(-d3 * d3 * invTwoSigmaSq) * 1.0; acc += s3 * wt3; wSum += wt3;
                    vec3 s4 = ne; float d4 = luma(abs(s4 - center)); float wt4 = exp(-d4 * d4 * invTwoSigmaSq) * 0.7; acc += s4 * wt4; wSum += wt4;
                    vec3 s5 = nw; float d5 = luma(abs(s5 - center)); float wt5 = exp(-d5 * d5 * invTwoSigmaSq) * 0.7; acc += s5 * wt5; wSum += wt5;
                    vec3 s6 = se; float d6 = luma(abs(s6 - center)); float wt6 = exp(-d6 * d6 * invTwoSigmaSq) * 0.7; acc += s6 * wt6; wSum += wt6;
                    vec3 s7 = sw; float d7 = luma(abs(s7 - center)); float wt7 = exp(-d7 * d7 * invTwoSigmaSq) * 0.7; acc += s7 * wt7; wSum += wt7;

                    vec3 denoised = acc / max(wSum, 0.001);
                    result = mix(center, denoised, uDenoiseStrength * 0.85);
                }

                // 2. Luminance-weighted unsharp mask with anti-halo clamp
                if (uSharpenStrength > 0.01) {
                    vec3 blur = (n + s + e + w) * 0.175 + (ne + nw + se + sw) * 0.075;
                    float detail = luma(result - blur);
                    float maxOvershoot = 0.12;
                    detail = clamp(detail, -maxOvershoot, maxOvershoot);
                    float amount = uSharpenStrength * 1.35;
                    result = clamp(result + vec3(detail * amount), 0.0, 1.0);
                }

                gl_FragColor = vec4(result, centerSample.a);
            }
        """
    }
}
