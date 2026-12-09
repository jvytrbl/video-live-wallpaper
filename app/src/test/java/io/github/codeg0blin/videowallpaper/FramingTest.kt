package io.github.codeg0blin.videowallpaper

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FramingTest {
    @Test
    fun landscapeVideoFitsFullWidthCentred() {
        val r = Framing.fitRect(16f / 9f, 1080f / 2400f)
        assertEquals(0f, r[0], 1e-4f); assertEquals(1f, r[2], 1e-4f)
        val h = (1080f / 2400f) / (16f / 9f)
        assertEquals((1f - h) / 2f, r[1], 1e-4f); assertEquals((1f + h) / 2f, r[3], 1e-4f)
    }

    @Test
    fun narrowVideoFitsFullHeight() {
        val r = Framing.fitRect(0.3f, 0.45f)
        assertEquals(0f, r[1], 1e-4f); assertEquals(1f, r[3], 1e-4f)
        assertTrue(r[0] > 0f && r[2] < 1f)
    }

    @Test
    fun sameAspectFillsFrame() = assertArrayEquals(floatArrayOf(0f, 0f, 1f, 1f), Framing.fitRect(0.45f, 0.45f), 1e-4f)

    @Test
    fun canvasIsEvenAndScreenShaped() {
        val c = Framing.canvasSize(1080, 1080, 2400)
        assertEquals(1080, c[0]); assertEquals(2400, c[1])
        val d = Framing.canvasSize(1081, 1080, 2401)
        assertEquals(0, d[0] % 2); assertEquals(0, d[1] % 2)
    }

    private fun px(r: Int, g: Int, b: Int) = (0xff shl 24) or (r shl 16) or (g shl 8) or b

    @Test
    fun paletteFindsTheMainColoursMostCommonFirst() {
        val pixels = IntArray(1000) { i -> if (i < 600) px(220, 40, 40) else px(30, 60, 200) }
        val p = Framing.palette(pixels)
        assertEquals(12, p.size)
        assertTrue("first colour should be the red one", p[0] > p[2])
        val hasBlue = (0 until 4).any { p[it * 3 + 2] > p[it * 3] + 0.2f }
        assertTrue("blue should be in the palette", hasBlue)
    }

    @Test
    fun paletteLiftsVeryDarkFootage() {
        val p = Framing.palette(IntArray(500) { px(5, 5, 8) })
        for (i in 0 until 4) {
            val l = 0.2126f * p[i * 3] + 0.7152f * p[i * 3 + 1] + 0.0722f * p[i * 3 + 2]
            assertTrue("colour $i too dark: $l", l >= 0.15f)
        }
    }

    @Test
    fun emptyInputGivesDefaultPalette() = assertEquals(12, Framing.palette(IntArray(0)).size)
}
