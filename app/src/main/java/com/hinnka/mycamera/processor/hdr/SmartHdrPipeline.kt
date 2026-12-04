package com.hinnka.mycamera.processor.hdr

/**
 * Smart HDR Phase A+B — design (this file is the pipeline entry contract).
 *
 * Phase A — AUTO HDR (dynamic bracketing):
 *  1. [SmartHdrSceneEvaluator] analyses a lightweight luma histogram / percentiles of the
 *     FIRST frame of a burst (pure CPU Kotlin, no Android deps, so it is unit-testable and
 *     can also be driven from a native-side stats buffer later).
 *  2. It emits a [SmartHdrBracketPlan]: frame count + per-frame EV offsets. Offsets are
 *     clamped to the sensor exposure capability (max +/-2 EV hard limit) and further to the
 *     per-sensor reachable EV computed from ISO/shutter ranges supplied by the caller
 *     (Camera2Controller reads those via `CameraExposureRanges` / `readExposureRanges` —
 *     this file never touches CameraCharacteristics directly, keeping ownership clean).
 *
 * Phase B — HDR MANUAL (user parameters):
 *  shadow lift / highlight recovery / tone-curve strength / fusion on-off live in
 *  `RawTuningConfiguration` (`RawTuningOverride.hdrShadowLift`, `hdrHighlightRecovery`,
 *  `hdrToneCurveStrength`, `hdrExposureFusion`) with per-lens / per-scope overrides using
 *  the existing override inheritance (`settingsForLens` firstNotNullOf chain). Manual
 *  presets scale the weights and the final tone stage of [MertensExposureFusion].
 *
 * Fusion:
 *  [MertensExposureFusion] implements a Mertens-style blend (contrast + saturation +
 *  well-exposedness weights, 3–4 level Laplacian pyramid). It runs on RGB float arrays.
 *  If fusion throws or returns null (too few surviving frames, allocation failure), the
 *  caller MUST fall back to the existing DRO pipeline unchanged.
 *
 * Anti-ghost (minimal):
 *  [MotionBlurRejector] computes a per-frame sharpness score (mean |Sobel| on a
 *  downsampled luma plane) relative to the base frame; frames below the threshold are
 *  rejected before fusion. Full registration is intentionally out of scope for Phase A+B.
 *
 * Invocation order per burst:
 *  frame[0] -> SceneLumaStats -> SmartHdrBracketPlan -> capture remaining frames
 *  -> MotionBlurRejector.filter() -> MertensExposureFusion.fuse() ?: DRO fallback
 *  -> manual-preset tone stage (shadow lift / highlight recovery / tone curve).
 */
internal object SmartHdrPipeline
