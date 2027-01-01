package com.music.bitchord.ui.components

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.custom.CustomImport
import com.music.bitchord.data.custom.CustomMedia
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings

/** Starts the pickers behind the menu's custom artwork and lyrics pages. */
class CustomMediaActions(
    val pickArtwork: (Song, wholeAlbum: Boolean) -> Unit,
    val importLyrics: (Song) -> Unit,
    val pasteLyrics: (Song) -> Unit,
)

/**
 * The file pickers and the paste box. Call it from somewhere that stays on
 * screen: the menu that asks for them closes first, and a picker's answer is
 * lost if whatever registered it has gone.
 */
@Composable
fun rememberCustomMediaActions(): CustomMediaActions {
    val context = LocalContext.current
    // What the open picker is for. Saved, since the activity can be rebuilt behind it.
    var artworkKeys by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var lyricsKeys by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var pasteKeys by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }

    val artworkPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val keys = artworkKeys
        artworkKeys = null
        if (uri != null && keys != null) {
            toast(context, R.string.custom_importing)
            CustomMedia.launchImport(
                { CustomMedia.importArtwork(context.applicationContext, uri, keys) },
            ) { toast(context, it.message(R.string.custom_artwork_done)) }
        }
    }
    val lyricsPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val keys = lyricsKeys
        lyricsKeys = null
        if (uri != null && keys != null) {
            CustomMedia.launchImport(
                { CustomMedia.importLyrics(context.applicationContext, uri, keys) },
            ) { toast(context, it.message(R.string.custom_lyrics_done)) }
        }
    }

    pasteKeys?.let { keys ->
        PasteLyricsDialog(keys) { pasteKeys = null }
    }

    return remember(artworkPicker, lyricsPicker) {
        CustomMediaActions(
            pickArtwork = { song, wholeAlbum ->
                artworkKeys = ArrayList(CustomMedia.artworkKeys(song, wholeAlbum))
                runCatching { artworkPicker.launch(arrayOf("video/*", "image/gif")) }
                    .onFailure { toast(context, R.string.custom_import_failed) }
            },
            importLyrics = { song ->
                lyricsKeys = ArrayList(CustomMedia.lyricsKeys(song))
                // No type filter: .lrc has no agreed MIME type and pickers would grey it out.
                runCatching { lyricsPicker.launch(arrayOf("*/*")) }
                    .onFailure { toast(context, R.string.custom_import_failed) }
            },
            pasteLyrics = { song -> pasteKeys = ArrayList(CustomMedia.lyricsKeys(song)) },
        )
    }
}

/** The menu pages for [song]; [onClose] dismisses the menu before a picker opens. */
@Composable
fun customMediaMenu(song: Song, actions: CustomMediaActions, onClose: () -> Unit): CustomMediaMenu {
    val artRevision by CustomMedia.artRevision.collectAsStateWithLifecycle()
    val lyricsRevision by CustomMedia.lyricsRevision.collectAsStateWithLifecycle()
    val syncedLyrics by AppSettings.syncedLyrics.collectAsStateWithLifecycle()
    val hasSongArtwork = remember(song, artRevision) { CustomMedia.hasSongArtwork(song) }
    val hasAlbumArtwork = remember(song, artRevision) { CustomMedia.hasAlbumArtwork(song) }
    val hasLyrics = remember(song, lyricsRevision) { CustomMedia.hasLyrics(song) }
    return CustomMediaMenu(
        hasSongArtwork = hasSongArtwork,
        hasAlbumArtwork = hasAlbumArtwork,
        onPickSongArtwork = { onClose(); actions.pickArtwork(song, false) },
        onPickAlbumArtwork = if (CustomMedia.canSetAlbumArtwork(song)) {
            { onClose(); actions.pickArtwork(song, true) }
        } else {
            null
        },
        onRemoveSongArtwork = { CustomMedia.removeSongArtwork(song) },
        onRemoveAlbumArtwork = { CustomMedia.removeAlbumArtwork(song) },
        // Nothing would show them with synced lyrics switched off.
        lyrics = if (syncedLyrics) {
            CustomLyricsMenu(
                hasLyrics = hasLyrics,
                onImport = { onClose(); actions.importLyrics(song) },
                onPaste = { onClose(); actions.pasteLyrics(song) },
                onRemove = { CustomMedia.removeLyrics(song) },
            )
        } else {
            null
        },
    )
}

/** Stays open with the reason when the text can't be used, so nothing typed is lost. */
@Composable
private fun PasteLyricsDialog(keys: List<String>, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<Int?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.custom_paste_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        error = null
                    },
                    placeholder = { Text(stringResource(R.string.custom_paste_hint)) },
                    isError = error != null,
                    supportingText = error?.let { { Text(stringResource(it)) } },
                    minLines = 6,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = text.isNotBlank(),
                onClick = {
                    val pasted = text
                    CustomMedia.launchImport({ CustomMedia.saveLyrics(pasted, keys) }) { result ->
                        if (result == CustomImport.DONE) {
                            toast(context, R.string.custom_lyrics_done)
                            onDismiss()
                        } else {
                            error = result.message(R.string.custom_lyrics_done)
                        }
                    }
                },
            ) { Text(stringResource(R.string.custom_paste_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

private fun CustomImport.message(done: Int): Int = when (this) {
    CustomImport.DONE -> done
    CustomImport.TOO_LARGE -> R.string.custom_import_too_large
    CustomImport.UNSUPPORTED -> R.string.custom_import_unsupported
    CustomImport.NOT_SYNCED -> R.string.custom_import_not_synced
    CustomImport.FAILED -> R.string.custom_import_failed
}

private fun toast(context: Context, message: Int) {
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}
