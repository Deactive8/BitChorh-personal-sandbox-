package com.music.bitchord.data.custom

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CustomMediaStoreTest {

    private val root: File = Files.createTempDirectory("custom-media").toFile()
    private val store = CustomMediaStore(root)

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun put(keys: List<String>, text: String) = runBlocking {
        store.put(keys, "lrc") { it.writeText(text) }
    }

    private fun song(id: String, title: String = "Golden Hour", artist: String = "JVKE") =
        CustomMediaKeys.song(id, title, artist)

    @Test
    fun `a file is found again, also by a new store reading the index`() {
        put(song("abc"), "mine")
        assertEquals("mine", store.find(song("abc"))?.readText())
        assertEquals("mine", CustomMediaStore(root).find(song("abc"))?.readText())
    }

    @Test
    fun `another upload of the same song gets the same file`() {
        put(song("audio"), "mine")
        assertEquals("mine", store.find(song("video", title = "Golden Hour (Official Video)"))?.readText())
        assertNull(store.find(song("other", title = "Upside Down")))
    }

    @Test
    fun `replacing on one upload replaces it on the other and deletes the old file`() {
        val old = put(song("audio"), "old")
        put(song("video"), "new")
        assertEquals("new", store.find(listOf("id|audio"))?.readText())
        assertTrue(!old.exists())
    }

    @Test
    fun `removing on one upload removes it everywhere`() {
        val file = put(song("audio"), "mine")
        store.remove(song("video"))
        assertNull(store.find(song("audio")))
        assertTrue(!file.exists())
    }

    @Test
    fun `a failed import leaves the previous file in place`() {
        put(song("abc"), "kept")
        assertFailsWith<IllegalStateException> {
            runBlocking { store.put(song("abc"), "mp4") { error("decoder said no") } }
        }
        assertEquals("kept", store.find(song("abc"))?.readText())
        assertEquals(2, root.listFiles()?.size) // the index and the one file
    }

    @Test
    fun `untagged files do not share art with each other`() {
        put(CustomMediaKeys.song("content://1", "Track 01", "<unknown>"), "mine")
        assertNull(store.find(CustomMediaKeys.song("content://2", "Track 01", "<unknown>")))
    }

    @Test
    fun `titles in other scripts still tell songs apart`() {
        put(CustomMediaKeys.song("a", "कमल", "लता"), "mine")
        assertNull(store.find(CustomMediaKeys.song("b", "कोमल", "लता")))
        assertEquals("mine", store.find(CustomMediaKeys.song("c", "कमल", "लता"))?.readText())
    }

    @Test
    fun `an album is matched on its first credit, whoever guests`() {
        put(CustomMediaKeys.album("Views", "Drake", null), "mine")
        assertEquals("mine", store.find(CustomMediaKeys.album("views", "Drake feat. Rihanna", "MPREb_x"))?.readText())
        assertNull(store.find(CustomMediaKeys.album("Views", "Someone Else", null)))
        assertTrue(CustomMediaKeys.album(null, "Drake", null).isEmpty())
    }
}
