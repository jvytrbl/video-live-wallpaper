package io.github.codeg0blin.videowallpaper

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CropMathTest {

    private val eps = 1e-4f

    @Test
    fun fullFrameIsWholeNdcRange() {
        assertArrayEquals(floatArrayOf(-1f, 1f, -1f, 1f), CropMath.toNdc(0f, 0f, 1920f, 1080f, 1920, 1080), eps)
    }

    @Test
    fun topLeftQuarterMapsToUpperLeftNdc() {
        // Source y grows downward, NDC y grows upward: the top-left quarter
        // of the picture is x in [-1, 0], y in [0, 1].
        assertArrayEquals(floatArrayOf(-1f, 0f, 0f, 1f), CropMath.toNdc(0f, 0f, 960f, 540f, 1920, 1080), eps)
    }

    @Test
    fun landscapeVideoInPortraitFrameCropsCentreColumn() {
        // 1920x1080 video in a 9:19.5 frame at zoom 1: full height, narrow centre slice.
        val r = CropMath.visibleRegion(900f, 1950f, 1920, 1080, 1f, 960f, 540f)
        assertEquals(1080f, r[3], 0.5f)
        assertEquals(1080f * 900f / 1950f, r[2], 0.5f)
        assertEquals(960f - r[2] / 2f, r[0], 0.5f)
        assertEquals(0f, r[1], eps)
    }

    @Test
    fun panIsClampedToVideoEdges() {
        val r = CropMath.visibleRegion(900f, 1950f, 1920, 1080, 1f, -5000f, 99999f)
        assertEquals(0f, r[0], eps)   // can't go past the left edge
        assertEquals(0f, r[1], eps)   // full height visible, so top stays 0
    }

    @Test
    fun zoomShrinksVisibleWindow() {
        val r1 = CropMath.visibleRegion(900f, 1950f, 1080, 1920, 1f, 540f, 960f)
        val r2 = CropMath.visibleRegion(900f, 1950f, 1080, 1920, 2f, 540f, 960f)
        assertEquals(r1[2] / 2f, r2[2], 0.5f)
        assertEquals(r1[3] / 2f, r2[3], 0.5f)
    }

    @Test
    fun outputIsCappedEvenAndKeepsAspect() {
        val o = CropMath.outputSize(2160f, 4680f, optimize = true, maxWidth = 1080)
        assertEquals(1080, o[0])
        assertEquals(2340, o[1])
    }

    @Test
    fun outputNeverUpscalesAndIsEven() {
        val o = CropMath.outputSize(499f, 1081f, optimize = true, maxWidth = 1080)
        assertEquals(0, o[0] % 2)
        assertEquals(0, o[1] % 2)
        assertEquals(498, o[0])
    }

    @Test
    fun noOptimizeKeepsSourceResolution() {
        val o = CropMath.outputSize(2160f, 4680f, optimize = false, maxWidth = 1080)
        assertEquals(2160, o[0])
    }
}

class ColorGradeTest {
    @Test
    fun identityLeavesColorsAlone() {
        val c = floatArrayOf(0.2f, 0.5f, 0.8f)
        ColorGrade().apply(c, 0.5f, 0.5f)
        assertArrayEquals(floatArrayOf(0.2f, 0.5f, 0.8f), c, 1e-4f)
    }

    @Test
    fun bwRemovesColor() {
        val c = floatArrayOf(0.9f, 0.2f, 0.1f)
        ColorGrade.Preset.BW.grade.apply(c, 0.5f, 0.5f)
        assertEquals(c[0], c[1], 1e-4f)
        assertEquals(c[1], c[2], 1e-4f)
    }

    @Test
    fun intensityScalesAndPlusClamps() {
        val half = ColorGrade.Preset.NOIR.grade.scaled(0.5f)
        assertEquals(-0.5f, half.saturation, 1e-4f)
        val sum = ColorGrade(saturation = -0.8f) + ColorGrade(saturation = -0.8f)
        assertEquals(-1f, sum.saturation, 1e-4f)
        val vig = ColorGrade(vignette = 0.2f) + ColorGrade(vignette = -0.5f)
        assertEquals(0f, vig.vignette, 1e-4f)
    }
}

class LibrarySortTest {
    private fun item(id: String, at: Long, edited: Boolean = false, look: String? = null, name: String? = null, gif: Boolean = false) =
        LibraryItem(id, at, 0L, gif, edited, look, name)

    private val items = listOf(item("a", 100), item("b", 300, edited = true), item("c", 200), item("d", 400))

    @Test
    fun newestFirst() = assertEquals(listOf("d", "b", "c", "a"), Library.sort(items, Library.SORT_NEWEST).map { it.id })

    @Test
    fun oldestFirst() = assertEquals(listOf("a", "c", "b", "d"), Library.sort(items, Library.SORT_OLDEST).map { it.id })

    @Test
    fun editedFirstThenNewest() = assertEquals(listOf("b", "d", "c", "a"), Library.sort(items, Library.SORT_EDITED).map { it.id })

    @Test
    fun displayNamePrefersUserName() {
        assertEquals("Beach", item("x", 0, name = "Beach").displayName())
        assertTrue(item("x", 0, look = "Noir 60%").displayName().endsWith("· Noir 60%"))
        assertTrue(item("x", 0, gif = true).displayName().endsWith("· GIF"))
        assertTrue(item("x", 0, name = "   ").displayName().endsWith("· Video"))
    }
}
