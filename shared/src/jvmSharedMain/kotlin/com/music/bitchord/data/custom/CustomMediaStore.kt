package com.music.bitchord.data.custom

import java.io.File
import java.text.Normalizer
import java.util.Locale
import java.util.UUID

/**
 * Files the listener added themselves (their own animated cover, their own
 * lyrics), and which tracks each one belongs to.
 *
 * Every file is a private copy under [root], so moving or deleting the original
 * changes nothing and no storage permission has to be held on to. An index file
 * beside them maps keys (see [CustomMediaKeys]) to file names. Each import gets
 * a new name, so anything holding the old one can't mistake it for the new.
 */
class CustomMediaStore(private val root: File) {

    private var entries: MutableMap<String, String>? = null

    /** The file behind the first of [keys] that has one. */
    @Synchronized
    fun find(keys: List<String>): File? {
        val index = load()
        return keys.asSequence()
            .mapNotNull { index[it] }
            .map { File(root, it) }
            .firstOrNull { it.isFile }
    }

    /**
     * Stores a new file and points [keys] at it, along with every other key
     * that shared a file with one of them. [write] fills the file it is given;
     * if it throws, nothing changes. Runs outside the lock, since a copy or a
     * conversion can take seconds and [find] is asked from the main thread.
     */
    suspend fun put(keys: List<String>, extension: String, write: suspend (File) -> Unit): File {
        require(keys.isNotEmpty()) { "nothing to file this under" }
        synchronized(this) { load() }
        root.mkdirs()
        val safe = extension.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }.take(5)
        val file = File(root, "${UUID.randomUUID()}.${safe.ifEmpty { "bin" }}")
        synchronized(this) { pending += file.name }
        try {
            write(file)
            check(file.isFile && file.length() > 0L) { "nothing was written" }
            synchronized(this) {
                val index = load()
                val replaced = keys.mapNotNull { index[it] }.toSet()
                val shared = index.filterValues { it in replaced }.keys.toList()
                val next = LinkedHashMap(index)
                (keys + shared).forEach { next[it] = file.name }
                save(next)
                replaced.forEach { File(root, it).delete() }
            }
        } catch (e: Throwable) {
            file.delete()
            throw e
        } finally {
            synchronized(this) { pending -= file.name }
        }
        return file
    }

    /**
     * Deletes whatever [keys] resolve to, under every key it was filed under,
     * so it doesn't linger on another upload of the same song.
     */
    @Synchronized
    fun remove(keys: List<String>) {
        val index = load()
        val gone = keys.mapNotNull { index[it] }.toSet()
        if (gone.isEmpty()) return
        save(LinkedHashMap(index.filterValues { it !in gone }))
        gone.forEach { File(root, it).delete() }
    }

    /** Files being written right now, which the clean-up in [load] leaves alone. */
    private val pending = mutableSetOf<String>()

    private fun load(): Map<String, String> {
        entries?.let { return it }
        val read = LinkedHashMap<String, String>()
        val file = File(root, INDEX)
        if (file.isFile) {
            file.readLines().forEach { line ->
                val key = line.substringBeforeLast('\t', "")
                val name = line.substringAfterLast('\t', "")
                if (key.isNotEmpty() && name.isNotEmpty() && '/' !in name) read[key] = name
            }
        }
        // Left behind by an import the process died in the middle of.
        val kept = read.values.toSet() + pending + INDEX
        root.listFiles()?.filter { it.isFile && it.name !in kept }?.forEach { it.delete() }
        entries = read
        return read
    }

    private fun save(next: MutableMap<String, String>) {
        root.mkdirs()
        val temp = File(root, "$INDEX.tmp")
        temp.writeText(next.entries.joinToString("") { "${it.key}\t${it.value}\n" })
        check(temp.renameTo(File(root, INDEX))) { "could not save the index" }
        entries = next
    }

    private companion object {
        const val INDEX = "index.tsv"
    }
}

/**
 * What a user's file is filed under.
 *
 * A song goes under its id and also under its title and artist: switching
 * between a track's audio and video uploads changes the id, and the listener
 * would see their art vanish. The flip side is that two uploads sharing a title
 * and artist share the file.
 */
object CustomMediaKeys {

    fun song(videoId: String, title: String, artist: String): List<String> = buildList {
        if (videoId.isNotBlank()) add("id|${oneLine(videoId)}")
        val name = fold(title.replace(PACKAGING, " "))
        val credit = fold(artist)
        // Untagged local files are all "unknown artist"; sharing art between
        // every "Track 01" among them would be wrong.
        if (name.isNotEmpty() && credit.isNotEmpty() && credit !in NOBODY) add("song|$name|$credit")
    }

    fun album(album: String?, artist: String, albumId: String?): List<String> = buildList {
        if (!albumId.isNullOrBlank()) add("albumid|${oneLine(albumId)}")
        val name = fold(album.orEmpty())
        // The first credit only: a guest on one track doesn't make it another album.
        val lead = fold(artist.split(CREDIT_SEPARATOR).first())
        if (name.isNotEmpty() && lead.isNotEmpty() && lead !in NOBODY) add("album|$name|$lead")
    }

    private fun oneLine(value: String) = value.replace(Regex("[\\t\\r\\n]"), " ")

    /**
     * Case and punctuation folded away. Letters of every script are kept, marks
     * included, since in many of them the marks are the vowels.
     */
    private fun fold(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}]+"), " ")
            .trim()

    private val NOBODY = setOf("unknown", "unknown artist")

    private val CREDIT_SEPARATOR =
        Regex("\\s*[,&;]\\s*|\\s+(?:feat\\.?|ft\\.?|featuring)\\s+", RegexOption.IGNORE_CASE)

    private val PACKAGING = Regex(
        """[(\[]\s*(?:official|lyrical|lyric video|video|audio)[^)\]]*[)\]]""",
        RegexOption.IGNORE_CASE,
    )
}
