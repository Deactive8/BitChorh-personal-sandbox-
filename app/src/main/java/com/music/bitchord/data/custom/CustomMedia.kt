package com.music.bitchord.data.custom

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.webkit.MimeTypeMap
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.canvas.CanvasArtwork
import com.music.bitchord.data.canvas.CanvasSource
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.model.Song
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class CustomImport { DONE, TOO_LARGE, UNSUPPORTED, NOT_SYNCED, FAILED }

/**
 * The listener's own animated covers and synced lyrics. Both win over every
 * online source, and neither touches the network.
 */
object CustomMedia {

    private const val TAG = "CustomMedia"

    private const val MAX_VIDEO_BYTES = 100L * 1024 * 1024

    /** A GIF is held in memory while it is converted. */
    private const val MAX_GIF_BYTES = 30 * 1024 * 1024

    private var art: CustomMediaStore? = null
    private var lyrics: CustomMediaStore? = null

    /** Outlives the screen that asked, so an import survives a rotation. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _artRevision = MutableStateFlow(0)
    private val _lyricsRevision = MutableStateFlow(0)

    /** Bumped when a cover is added or removed, so whatever is on screen looks again. */
    val artRevision: StateFlow<Int> = _artRevision.asStateFlow()
    val lyricsRevision: StateFlow<Int> = _lyricsRevision.asStateFlow()

    fun init(context: Context) {
        // Videos are too big for Android's 25 MB cloud backup, and going over
        // it loses the whole app's backup. Lyrics are tiny, so they go along.
        art = CustomMediaStore(File(context.noBackupFilesDir, "custom_art"))
        lyrics = CustomMediaStore(File(context.filesDir, "custom_lyrics"))
    }

    // ---- Artwork ---------------------------------------------------------

    private fun songKeys(song: Song) = CustomMediaKeys.song(song.videoId, song.title, song.artist)

    private fun albumKeys(song: Song) = CustomMediaKeys.album(song.albumName, song.artist, song.albumId)

    /** The cover for [song]: one chosen for the track beats one for its album. */
    fun canvasFor(song: Song): CanvasArtwork? {
        val store = art ?: return null
        return (store.find(songKeys(song)) ?: store.find(albumKeys(song)))?.asCanvas()
    }

    fun albumCanvas(album: String, artist: String, albumId: String? = null): CanvasArtwork? =
        art?.find(CustomMediaKeys.album(album, artist, albumId))?.asCanvas()

    private fun File.asCanvas() = CanvasArtwork(url = Uri.fromFile(this).toString(), source = CanvasSource.CUSTOM)

    fun hasSongArtwork(song: Song): Boolean = art?.find(songKeys(song)) != null

    fun hasAlbumArtwork(song: Song): Boolean = art?.find(albumKeys(song)) != null

    fun canSetAlbumArtwork(song: Song): Boolean = albumKeys(song).isNotEmpty()

    fun artworkKeys(song: Song, wholeAlbum: Boolean): List<String> =
        if (wholeAlbum) albumKeys(song) else songKeys(song)

    fun removeSongArtwork(song: Song) = removeArtwork(songKeys(song))

    fun removeAlbumArtwork(song: Song) = removeArtwork(albumKeys(song))

    private fun removeArtwork(keys: List<String>) {
        runCatching { art?.remove(keys) }.onFailure { Log.d(TAG, "remove failed: ${it.message}") }
        _artRevision.update { it + 1 }
    }

    /** Copies the video at [uri] in, converting it first if it is a GIF. */
    suspend fun importArtwork(context: Context, uri: Uri, keys: List<String>): CustomImport {
        val store = art ?: return CustomImport.FAILED
        return importing {
            val resolver = context.contentResolver
            // A cloud provider can take seconds to open a file: never on the main thread.
            val head = withContext(Dispatchers.IO) { resolver.openInputStream(uri)?.use { it.readAtMost(6) } }
                ?: throw Refused(CustomImport.FAILED)
            if (String(head, Charsets.US_ASCII).startsWith("GIF8")) {
                val bytes = withContext(Dispatchers.IO) { readCapped(context, uri, MAX_GIF_BYTES) }
                store.put(keys, "mp4") { target ->
                    withContext(Dispatchers.IO) { GifToVideo.convert(context, bytes, target) }
                }
            } else {
                val extension = resolver.getType(uri)?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
                store.put(keys, extension ?: "mp4") { target ->
                    withContext(Dispatchers.IO) {
                        copyCapped(context, uri, target, MAX_VIDEO_BYTES)
                        if (!isVideo(target)) throw Refused(CustomImport.UNSUPPORTED)
                    }
                }
            }
            _artRevision.update { it + 1 }
        }
    }

    private fun isVideo(file: File): Boolean {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
        } catch (_: RuntimeException) {
            false
        } finally {
            retriever.release()
        }
    }

    // ---- Lyrics ----------------------------------------------------------

    private fun lyricsKeys(videoId: String, title: String, artist: String) =
        CustomMediaKeys.song(videoId, title, artist)

    fun lyricsKeys(song: Song): List<String> = lyricsKeys(song.videoId, song.title, song.artist)

    /** The listener's file for this track. Its name changes with every import. */
    fun lyricsFile(videoId: String, title: String, artist: String): File? =
        lyrics?.find(lyricsKeys(videoId, title, artist))

    fun hasLyrics(song: Song): Boolean = lyrics?.find(lyricsKeys(song)) != null

    suspend fun readLyrics(file: File): List<LyricLine>? = withContext(Dispatchers.IO) {
        runCatching { UserLyrics.parse(file.readText()) }
            .onFailure { Log.d(TAG, "could not read lyrics: ${it.message}") }
            .getOrNull()
    }

    suspend fun lyricsFor(videoId: String, title: String, artist: String): List<LyricLine>? =
        lyricsFile(videoId, title, artist)?.let { readLyrics(it) }

    suspend fun importLyrics(context: Context, uri: Uri, keys: List<String>): CustomImport = importing {
        val raw = withContext(Dispatchers.IO) { UserLyrics.decode(readCapped(context, uri, UserLyrics.MAX_BYTES)) }
        store(raw, keys)
    }

    suspend fun saveLyrics(text: String, keys: List<String>): CustomImport = importing { store(text, keys) }

    private suspend fun store(raw: String, keys: List<String>) {
        val store = lyrics ?: throw Refused(CustomImport.FAILED)
        withContext(Dispatchers.IO) {
            if (UserLyrics.parse(raw) == null) throw Refused(CustomImport.NOT_SYNCED)
            store.put(keys, "lrc") { it.writeText(raw) }
        }
        _lyricsRevision.update { it + 1 }
    }

    fun removeLyrics(song: Song) {
        runCatching { lyrics?.remove(lyricsKeys(song)) }.onFailure { Log.d(TAG, "remove failed: ${it.message}") }
        _lyricsRevision.update { it + 1 }
    }

    /** Runs an import on [scope] and reports how it ended. */
    fun launchImport(import: suspend () -> CustomImport, onResult: (CustomImport) -> Unit) {
        scope.launch { onResult(import()) }
    }

    // ---- Reading picked files --------------------------------------------

    private class Refused(val reason: CustomImport) : Exception()

    private suspend fun importing(block: suspend () -> Unit): CustomImport = try {
        block()
        CustomImport.DONE
    } catch (e: CancellationException) {
        throw e
    } catch (e: Refused) {
        e.reason
    } catch (_: IllegalArgumentException) {
        // What [GifToVideo] says of a still or unreadable GIF.
        CustomImport.UNSUPPORTED
    } catch (e: Exception) {
        Log.d(TAG, "import failed: ${e.message}")
        CustomImport.FAILED
    } catch (_: OutOfMemoryError) {
        CustomImport.TOO_LARGE
    }

    private fun InputStream.readAtMost(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() < limit) {
            val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun readCapped(context: Context, uri: Uri, limit: Int): ByteArray {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readAtMost(limit + 1) }
            ?: throw Refused(CustomImport.FAILED)
        if (bytes.size > limit) throw Refused(CustomImport.TOO_LARGE)
        return bytes
    }

    private fun copyCapped(context: Context, uri: Uri, target: File, limit: Long) {
        val input = context.contentResolver.openInputStream(uri) ?: throw Refused(CustomImport.FAILED)
        input.use { source ->
            target.outputStream().use { sink ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > limit) throw Refused(CustomImport.TOO_LARGE)
                    sink.write(buffer, 0, read)
                }
            }
        }
    }
}
