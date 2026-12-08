package com.hinnka.mycamera.raw

import android.content.Context
import android.graphics.Rect
import android.opengl.GLES30
import android.opengl.GLES31
import com.hinnka.mycamera.lut.RawAdrcPgtmExportGl
import com.hinnka.mycamera.lut.RawAdrcPreviewLtmGl
import com.hinnka.mycamera.lut.RawAdrcPreviewStatsGl
import com.hinnka.mycamera.lut.RawAdrcPreviewTmcGl
import com.hinnka.mycamera.processor.GlesComputeWorkGroup
import com.hinnka.mycamera.utils.PLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/** Compute shaders for capture-time DNG ProfileGainTableMap preparation. */
internal object DngAzxProfileGainTableInputShader {
    val PROFILE_INPUT = """
        #version 310 es

        layout(
            local_size_x = ${GlesComputeWorkGroup.IMAGE_TILE_SIZE},
            local_size_y = ${GlesComputeWorkGroup.IMAGE_TILE_SIZE},
            local_size_z = 1
        ) in;

        precision highp float;
        precision highp int;
        precision highp sampler2D;

        uniform sampler2D uLinearRgbTexture;
        uniform ivec2 uImageSize;
        uniform ivec4 uStatsBounds;
        uniform mat3 uColorCorrectionMatrix;
        uniform int uWarpCount;

        layout(rgba32f, binding = 0) writeonly uniform highp image2D uProfileInput;
        layout(std430, binding = 1) readonly buffer WarpRectilinearBuffer {
            float warpParameters[];
        };

        vec2 warpDestinationToSource(vec2 destinationPixel) {
            vec2 sourcePixel = destinationPixel;
            for (int warpIndex = uWarpCount - 1; warpIndex >= 0; --warpIndex) {
                int offset = warpIndex * 8;
                float radial0 = warpParameters[offset];
                float radial1 = warpParameters[offset + 1];
                float radial2 = warpParameters[offset + 2];
                float radial3 = warpParameters[offset + 3];
                float tangential0 = warpParameters[offset + 4];
                float tangential1 = warpParameters[offset + 5];
                float center0 = warpParameters[offset + 6];
                float center1 = warpParameters[offset + 7];
                vec4 radial = vec4(radial0, radial1, radial2, radial3);
                vec2 tangential = vec2(tangential0, tangential1);
                vec2 center = vec2(center0, center1) * vec2(uImageSize);
                vec2 difference = sourcePixel - center;
                vec2 farthest = max(center, vec2(uImageSize) - center);
                float normalizationRadius = max(length(farthest), 1.0);
                vec2 normalized = difference / normalizationRadius;
                float radiusSquared = min(dot(normalized, normalized), 1.0);
                float ratio = radial.x + radial.y * radiusSquared +
                    radial.z * radiusSquared * radiusSquared +
                    radial.w * radiusSquared * radiusSquared * radiusSquared;
                float horizontal = normalized.x;
                float vertical = normalized.y;
                vec2 tangent = vec2(
                    tangential.y * (radiusSquared + 2.0 * horizontal * horizontal) +
                        2.0 * tangential.x * horizontal * vertical,
                    tangential.x * (radiusSquared + 2.0 * vertical * vertical) +
                        2.0 * tangential.y * horizontal * vertical
                );
                sourcePixel = center + normalizationRadius * (normalized * ratio + tangent);
            }
            return clamp(sourcePixel, vec2(0.0), vec2(uImageSize - ivec2(1)));
        }

        void main() {
            ivec2 outputPosition = ivec2(gl_GlobalInvocationID.xy);
            const ivec2 OUTPUT_SIZE = ivec2(
                ${RawAdrcPreviewStatsGl.WIDTH},
                ${RawAdrcPreviewStatsGl.HEIGHT}
            );
            if (any(greaterThanEqual(outputPosition, OUTPUT_SIZE))) return;

            ivec2 statsSize = uStatsBounds.zw - uStatsBounds.xy;
            ivec2 sourceStart = uStatsBounds.xy +
                (outputPosition * statsSize) / OUTPUT_SIZE;
            ivec2 sourceEnd = uStatsBounds.xy +
                ((outputPosition + ivec2(1)) * statsSize) / OUTPUT_SIZE;
            sourceEnd = max(sourceEnd, sourceStart + ivec2(1));
            sourceStart = clamp(sourceStart, ivec2(0), uImageSize - ivec2(1));
            sourceEnd = clamp(sourceEnd, sourceStart + ivec2(1), uImageSize);

            vec3 profileRgbSum = vec3(0.0);
            float maximumIntensity = 0.0;
            bool validIntensity = true;
            int sampleCount = 0;
            for (int y = sourceStart.y; y < sourceEnd.y; ++y) {
                for (int x = sourceStart.x; x < sourceEnd.x; ++x) {
                    ivec2 sourceCoordinate = ivec2(round(
                        warpDestinationToSource(vec2(x, y))
                    ));
                    vec3 storedCameraRgb = texelFetch(
                        uLinearRgbTexture,
                        sourceCoordinate,
                        0
                    ).rgb;
                    vec3 unclippedProfileRgb = uColorCorrectionMatrix * storedCameraRgb;
                    vec3 rangeRgb = max(unclippedProfileRgb, vec3(0.0));
                    float tableIntensity = dot(rangeRgb, vec3(
                        ${DngAzxProfileGainTableGenerator.PXL_PROFILE_GAIN_TABLE_INPUT_WEIGHTS[0]},
                        ${DngAzxProfileGainTableGenerator.PXL_PROFILE_GAIN_TABLE_INPUT_WEIGHTS[1]},
                        ${DngAzxProfileGainTableGenerator.PXL_PROFILE_GAIN_TABLE_INPUT_WEIGHTS[2]}
                    )) + min(rangeRgb.r, min(rangeRgb.g, rangeRgb.b)) *
                        ${DngAzxProfileGainTableGenerator.PXL_PROFILE_GAIN_TABLE_INPUT_WEIGHTS[3]} +
                        max(rangeRgb.r, max(rangeRgb.g, rangeRgb.b)) *
                        ${DngAzxProfileGainTableGenerator.PXL_PROFILE_GAIN_TABLE_INPUT_WEIGHTS[4]};
                    validIntensity = validIntensity && !any(isnan(unclippedProfileRgb)) &&
                        !any(isinf(unclippedProfileRgb)) && !isnan(tableIntensity) && !isinf(tableIntensity);
                    maximumIntensity = max(maximumIntensity, tableIntensity);
                    profileRgbSum += unclippedProfileRgb;
                    ++sampleCount;
                }
            }
            vec3 meanLinearRgb = profileRgbSum / float(max(sampleCount, 1));
            validIntensity = validIntensity && !any(isnan(meanLinearRgb)) && !any(isinf(meanLinearRgb));
            imageStore(uProfileInput, outputPosition, vec4(meanLinearRgb, validIntensity ? maximumIntensity : -1.0));
        }
    """.trimIndent()
}

internal class DngAzxProfileGainTableAlgorithm {
    enum class Mode {
        QUALCOMM_ADRC,
        HDR_NET,
    }

    data class Input(
        val mode: Mode,
        val context: Context,
        val linearRgbTextureId: Int,
        val width: Int,
        val height: Int,
        val linearRgbTextureWidth: Int = width,
        val linearRgbTextureHeight: Int = height,
        val metadata: RawMetadata,
        val statsBounds: Rect?,
        /** Total BaselineExposure used by DNG ProfileGainTableMap lookup. */
        val rendererBaselineExposureEv: Float,
        val hdrNetMaxRatio: Float = RawSceneExposureMath.FAST_MOMENTS_MAX_HDR_RATIO,
        val hdrNetExposureOverride: Pair<Float, Float>? = null,
        val colorCorrectionMatrix: FloatArray,
        val warpRectilinear: FloatArray? = null,
        val installProfileGainTableTexture: (DngProfileGainTableMap, Int) -> Unit,
        val isNoOpWarp: (FloatArray) -> Boolean,
    )

    data class Output(
        val map: DngProfileGainTableMap,
        val hdrRatio: Float? = null,
        val sourceToShortGain: Float? = null,
    )

    /**
     * The ML HDRNet/Fast-Moments exposure paths were removed together with their mgc_* models,
     * so no capture-time ProfileGainTableMap can be generated; callers fall back to the
     * engine's own (Android default) exposure handling.
     */
    fun execute(input: Input): Output? {
        PLog.w(TAG, "${input.mode} ProfileGainTableMap generation unavailable: ML exposure models removed")
        return null
    }

    private companion object {
        const val TAG = "DngAzxProfileGainTableAlgorithm"
    }
}
