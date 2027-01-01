package com.music.bitchord.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas

// Apart, so a picture hovering at the threshold doesn't flip the controls back and forth.
private const val DARK_CONTROLS_ON = 0.45f
private const val DARK_CONTROLS_OFF = 0.35f

/** Whether the controls should be dark over a backdrop of this relative [luminance]. */
@Composable
internal fun rememberDarkControls(luminance: Float?): Boolean {
    val last = remember { booleanArrayOf(false) }
    val dark = when {
        luminance == null -> last[0]
        last[0] -> luminance > DARK_CONTROLS_OFF
        else -> luminance > DARK_CONTROLS_ON
    }
    last[0] = dark
    return dark
}

/** White to black and black to white, as greys, keeping each pixel's opacity. */
private val InvertedInk = ColorFilter.colorMatrix(
    ColorMatrix(
        floatArrayOf(
            -0.213f, -0.715f, -0.072f, 0f, 255f,
            -0.213f, -0.715f, -0.072f, 0f, 255f,
            -0.213f, -0.715f, -0.072f, 0f, 255f,
            0f, 0f, 0f, 1f, 0f,
        ),
    ),
)

/**
 * Draws the content in dark ink while [dark] says so. The content must be drawn
 * plain, without the blend effects, which have nothing to blend with in a layer.
 */
internal fun Modifier.darkInk(dark: () -> Boolean): Modifier = drawWithContent {
    if (!dark()) {
        drawContent()
        return@drawWithContent
    }
    drawIntoCanvas { canvas ->
        val spill = 48f * density
        canvas.saveLayer(
            Rect(-spill, -spill, size.width + spill, size.height + spill),
            Paint().apply { colorFilter = InvertedInk },
        )
        drawContent()
        canvas.restore()
    }
}
