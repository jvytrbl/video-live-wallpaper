package io.github.codeg0blin.videowallpaper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupNameTest {
    private fun ok(name: String) = Backup.MEDIA_ENTRY.matchEntire(name) != null

    @Test
    fun acceptsOnlyGalleryMediaNames() {
        assertTrue(ok("media/3f9a1c22b0d94e11.mp4"))
        assertTrue(ok("media/abc_DEF-1.gif"))
        assertTrue(ok("media/3f9a1c22b0d94e11.jpg"))
    }

    @Test
    fun rejectsTraversalAndOddNames() {
        assertFalse(ok("media/../../shared_prefs/x.mp4"))
        assertFalse(ok("../media/a.mp4"))
        assertFalse(ok("/media/a.mp4"))
        assertFalse(ok("media/a/b.mp4"))
        assertFalse(ok("media/a.mp4.exe"))
        assertFalse(ok("media/a.sh"))
        assertFalse(ok("media/.mp4"))
        assertFalse(ok("media/a b.mp4"))
    }
}
