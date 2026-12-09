package io.github.codeg0blin.videowallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LibraryRepairTest {
    private fun dirWith(vararg files: Pair<String, Int>): File {
        val d = Files.createTempDirectory("lib").toFile()
        val old = System.currentTimeMillis() - 10 * 60_000L
        for ((name, size) in files) {
            File(d, name).apply { writeBytes(ByteArray(size)); setLastModified(old) }
        }
        return d
    }

    @Test
    fun rebuildsOneItemPerMediaFile() {
        val d = dirWith("aaaa1111.mp4" to 10, "bbbb2222.gif" to 10, "aaaa1111.jpg" to 5, "library.json.tmp" to 3)
        val items = Library.rebuildFromFiles(d, System.currentTimeMillis())
        assertEquals(setOf("aaaa1111", "bbbb2222"), items.map { it.id }.toSet())
        assertTrue(items.first { it.id == "bbbb2222" }.isGif)
    }

    @Test
    fun skipsEmptyRecentAndOddFiles() {
        val d = dirWith("empty000.mp4" to 0, "we ird.mp4" to 10, "x.mp4.part" to 10)
        File(d, "fresh000.mp4").writeBytes(ByteArray(10)) // just written: maybe an unfinished export
        assertEquals(emptyList<LibraryItem>(), Library.rebuildFromFiles(d, System.currentTimeMillis()))
    }
}
