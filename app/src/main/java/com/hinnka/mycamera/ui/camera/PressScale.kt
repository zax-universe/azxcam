package com.hinnka.mycamera.ui.camera

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Press feedback for the camera's round controls: scales down to [pressedScale]
 * while pressed (~120ms) and springs back to full size on release.
 *
 * Observes raw pointer events on the Initial pass, so it composes on top of
 * existing `clickable`/`IconButton` gestures without interfering with them.
 * Place it in the modifier chain AFTER the clickable so it sits closest to
 * the pointer events (event dispatch order matters at the Initial pass).
 */
fun Modifier.pressScale(
    pressedScale: Float = 0.92f,
    durationMillis: Int = 120,
): Modifier = composed {
    val scale = remember { Animatable(1f) }
    var pressJob by remember { mutableStateOf<Job?>(null) }
    // rememberCoroutineScope provides the composition's MonotonicFrameClock,
    // which Animatable.animateTo requires (a bare CoroutineScope crashes with
    // "A MonotonicFrameClock is not available in this CoroutineContext").
    val scope = rememberCoroutineScope()
    this.then(
        Modifier
            .pointerInput(pressedScale, durationMillis) {
                val pressSpec = tween<Float>(
                    durationMillis = durationMillis,
                    easing = FastOutSlowInEasing
                )
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressJob?.cancel()
                    pressJob = scope.launch { scale.animateTo(pressedScale, pressSpec) }
                    // Returns the up change, or null when the gesture is cancelled
                    // (e.g. pointer dragged out or intercepted elsewhere).
                    waitForUpOrCancellation(PointerEventPass.Initial)
                    pressJob?.cancel()
                    pressJob = scope.launch { scale.animateTo(1f, pressSpec) }
                }
            }
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
            }
    )
}
