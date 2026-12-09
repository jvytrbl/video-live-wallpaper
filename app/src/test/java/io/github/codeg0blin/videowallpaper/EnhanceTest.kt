package io.github.codeg0blin.videowallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnhanceTest {
    private fun px(r: Int, g: Int, b: Int) = (0xff shl 24) or (r shl 16) or (g shl 8) or b

    /** A gradient image with the given brightness range and color cast. */
    private fun image(lo: Int, hi: Int, dr: Int = 0, dg: Int = 0, db: Int = 0, gray: Boolean = false): IntArray =
        IntArray(4000) { i ->
            val v = lo + (hi - lo) * (i % 400) / 399
            if (gray) px((v + dr).coerceIn(0, 255), (v + dg).coerceIn(0, 255), (v + db).coerceIn(0, 255))
            else when (i % 3) {
                0 -> px((v + 60 + dr).coerceIn(0, 255), (v + dg).coerceIn(0, 255), (v - 30 + db).coerceIn(0, 255))
                1 -> px((v - 30 + dr).coerceIn(0, 255), (v + 50 + dg).coerceIn(0, 255), (v + db).coerceIn(0, 255))
                else -> px((v + dr).coerceIn(0, 255), (v - 20 + dg).coerceIn(0, 255), (v + 60 + db).coerceIn(0, 255))
            }
        }

    @Test
    fun darkFootageIsBrightened() {
        val g = Enhance.autoGrade(image(5, 90))
        assertTrue("exposure ${g.exposure}", g.exposure > 0.2f)
    }

    @Test
    fun brightFootageIsDarkened() {
        val g = Enhance.autoGrade(image(170, 250))
        assertTrue("exposure ${g.exposure}", g.exposure < -0.1f)
    }

    @Test
    fun flatFootageGetsContrast() {
        val g = Enhance.autoGrade(image(100, 150))
        assertTrue("contrast ${g.contrast}", g.contrast > 0.2f)
    }

    @Test
    fun blueCastIsWarmedUp() {
        val g = Enhance.autoGrade(image(20, 235, dr = -25, db = 25, gray = true))
        assertTrue("warmth ${g.warmth}", g.warmth > 0.2f)
    }

    @Test
    fun wellExposedNeutralFootageBarelyChanges() {
        val g = Enhance.autoGrade(image(8, 248))
        assertEquals(0f, g.exposure, 0.12f)
        assertEquals(0f, g.contrast, 0.05f)
        assertEquals(0f, g.warmth, 0.12f)
    }

    @Test
    fun capsKeepItSubtle() {
        val g = Enhance.autoGrade(IntArray(1000) { px(0, 0, 255) })
        assertTrue(g.exposure <= 0.4f && g.warmth >= -0.32f && g.contrast <= 0.32f)
    }
}
