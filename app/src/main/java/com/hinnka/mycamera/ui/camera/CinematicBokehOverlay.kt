package com.hinnka.mycamera.ui.camera

import android.widget.ImageView
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.hinnka.mycamera.processor.CinematicBokehController

/**
 * Viewfinder overlay that displays the Cinematic bokeh preview produced by
 * [CinematicBokehController]. Backed by a plain ImageView so frame updates
 * never recompose Compose — the controller publishes a reused bitmap and the
 * view invalidates itself, keeping the viewfinder jank-free on mid-tier
 * devices.
 */
@Composable
fun CinematicBokehOverlay(
    controller: CinematicBokehController?,
    modifier: Modifier = Modifier,
) {
    if (controller == null) return
    AndroidView(
        modifier = modifier,
        factory = { context ->
            ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                // Frame pushes come from the bokeh thread: bounce to the UI
                // thread through the view's own handler.
                controller.setListener { bitmap ->
                    post {
                        setImageBitmap(bitmap)
                    }
                }
            }
        },
        update = { view ->
            view.visibility = if (controller.enabled) ImageView.VISIBLE else ImageView.GONE
        },
    )
}
