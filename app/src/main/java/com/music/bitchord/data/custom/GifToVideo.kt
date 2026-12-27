@file:Suppress("DEPRECATION") // Movie: the only platform GIF decoder that seeks by time.

package com.music.bitchord.data.custom

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Movie
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Turns an animated GIF into the looping MP4 the cover player takes. Media3
 * reads only a GIF's first frame, so that frame is exported as a still of the
 * right length with every moment of the GIF drawn over it.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal object GifToVideo {

    private const val FRAME_RATE = 30
    private const val MIN_EDGE = 480
    private const val MAX_EDGE = 1080

    /** A very short loop is repeated up to this, so the player isn't restarting constantly. */
    private const val MIN_LENGTH_MS = 2_000
    private const val MAX_LENGTH_MS = 60_000

    suspend fun convert(context: Context, bytes: ByteArray, out: File) {
        val movie = Movie.decodeByteArray(bytes, 0, bytes.size)
        requireNotNull(movie) { "not a readable GIF" }
        val loopMs = movie.duration()
        require(loopMs > 0 && movie.width() > 0 && movie.height() > 0) { "not an animated GIF" }

        val longEdge = maxOf(movie.width(), movie.height())
        val scale = longEdge.coerceIn(MIN_EDGE, MAX_EDGE).toFloat() / longEdge
        // H.264 wants even sides.
        val width = ((movie.width() * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
        val height = ((movie.height() * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
        val overlay = GifOverlay(movie, loopMs, width, height)
        val repeats = (MIN_LENGTH_MS + loopMs - 1) / loopMs
        val lengthMs = (loopMs.toLong() * repeats.coerceAtLeast(1)).coerceAtMost(MAX_LENGTH_MS.toLong())

        val still = File.createTempFile("gif", ".png", context.cacheDir)
        try {
            still.outputStream().use { overlay.getBitmap(0L).compress(Bitmap.CompressFormat.PNG, 100, it) }
            val item = EditedMediaItem.Builder(
                MediaItem.Builder()
                    .setUri(Uri.fromFile(still))
                    .setMimeType(MimeTypes.IMAGE_PNG)
                    .setImageDurationMs(lengthMs)
                    .build(),
            )
                .setFrameRate(FRAME_RATE)
                .setEffects(
                    Effects(
                        emptyList(),
                        listOf<Effect>(
                            Presentation.createForWidthAndHeight(
                                width, height, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP,
                            ),
                            OverlayEffect(listOf(overlay)),
                        ),
                    ),
                )
                .build()
            export(context, EditedMediaItemSequence.Builder(item).build(), out)
        } finally {
            still.delete()
        }
    }

    private suspend fun export(context: Context, video: EditedMediaItemSequence, out: File): Unit =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { cont ->
                val transformer = Transformer.Builder(context)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            if (cont.isActive) cont.resume(Unit)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException,
                        ) {
                            if (cont.isActive) cont.resumeWithException(exportException)
                        }
                    })
                    .build()
                transformer.start(Composition.Builder(listOf(video)).build(), out.path)
                cont.invokeOnCancellation { Handler(Looper.getMainLooper()).post { transformer.cancel() } }
            }
        }

    /** One bitmap redrawn in place; the redraw is what tells Media3 to upload it again. */
    private class GifOverlay(
        private val movie: Movie,
        private val loopMs: Int,
        width: Int,
        height: Int,
    ) : BitmapOverlay() {
        private val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        private val canvas = Canvas(bitmap).apply {
            scale(width.toFloat() / movie.width(), height.toFloat() / movie.height())
        }
        private var drawnAt = -1

        override fun getBitmap(presentationTimeUs: Long): Bitmap {
            val at = ((presentationTimeUs / 1_000L) % loopMs).toInt()
            if (at != drawnAt) {
                // Video has no transparency; see-through pixels sit on black.
                bitmap.eraseColor(Color.BLACK)
                movie.setTime(at)
                movie.draw(canvas, 0f, 0f)
                drawnAt = at
            }
            return bitmap
        }
    }
}
