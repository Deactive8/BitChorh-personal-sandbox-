package com.music.bitchord.ui.player

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
            Box(Modifier.fillMaxSize().background(Color.Magenta)) {
                AndroidCanvasArtworkPlayer(
                    canvas = CanvasArtwork(url = android.net.Uri.fromFile(file).toString()),
                    isPlaying = true,
                    modifier = Modifier.fillMaxSize(),
                    contentMode = CanvasContentMode.FIT_PORTRAIT,
                    alignPortraitTop = true,
                    bottomFade = 0.42f,
                    bottomFadeEndPx = end,
                    reflect = true,
                )
            }
        }
    }
}
