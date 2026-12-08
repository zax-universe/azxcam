package com.hinnka.mycamera.model

import com.google.gson.JsonObject

/** Sanitizes legacy recipe fields only while reading persisted recipes. */
internal object LegacyColorRecipeMigration {
    fun migrate(params: ColorRecipeParams, obj: JsonObject): ColorRecipeParams = migrate(
        params = params,
        hasTonality = obj.has("tonality"),
    )

    fun migrate(
        params: ColorRecipeParams,
        hasTonality: Boolean = false,
    ): ColorRecipeParams {
        val saturation = params.saturation.finiteOr(1f)
        if (!hasTonality) return params.copy(saturation = saturation.coerceIn(0f, 2f))
        return params.copy(
            saturation = saturation.coerceIn(0f, 2f),
            tonality = params.tonality.finiteOr(0f).coerceIn(-1f, 1f),
        )
    }

    private fun Float.finiteOr(default: Float): Float = if (isFinite()) this else default
}
