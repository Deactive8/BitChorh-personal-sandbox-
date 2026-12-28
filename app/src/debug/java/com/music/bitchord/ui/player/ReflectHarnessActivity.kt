package com.music.bitchord.ui.player

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.music.bitchord.data.canvas.CanvasArtwork
import java.io.File

/** Temporary: the player's video view on its own, to screenshot the reflection. */
class ReflectHarnessActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val file = File(filesDir, intent.getStringExtra("file")!!)
        val heightPerWidth = intent.getStringExtra("ratio")!!.toFloat()
        val end = resources.displayMetrics.widthPixels * heightPerWidth
        setContent {
            var bounds by remember { mutableStateOf(IntSize.Zero) }
            Box(Modifier.fillMaxSize().onSizeChanged { bounds = it }.background(Color.Magenta)) {
                AndroidCanvasArtworkPlayer(
                    canvas = CanvasArtwork(url = android.net.Uri.fromFile(file).toString()),
                    isPlaying = true,
                    modifier = Modifier.fillMaxSize(),
                    contentMode = CanvasContentMode.FIT_PORTRAIT,
                    alignPortraitTop = true,
                    portraitRevealBounds = bounds,
                    bottomFade = 0.42f,
                    bottomFadeEndPx = end,
                    reflect = true,
                )
            }
        }
    }
}
