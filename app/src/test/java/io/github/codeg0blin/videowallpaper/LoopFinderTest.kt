package io.github.codeg0blin.videowallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class LoopFinderTest {
    /** A "video" whose picture repeats every [period] frames (like a swinging pendulum). */
    private fun periodic(frames: Int, period: Int): List<FloatArray> = List(frames) { f ->
        FloatArray(30) { px -> (128 + 100 * sin(2 * PI * f / period + px * 0.2)).toFloat() }
    }

    @Test
    fun findsTheNaturalPeriod() {
        val loops = LoopFinder.find(periodic(120, 30), minSamples = 20)
        assertTrue(loops.isNotEmpty())
        val best = loops.first()
        assertEquals("loop length should be a whole number of periods", 0, (best.end - best.start) % 30)
        assertEquals(LoopFinder.Quality.SEAMLESS, LoopFinder.quality(best.ratio))
    }

    @Test
    fun respectsMinimumLength() {
        val loops = LoopFinder.find(periodic(120, 10), minSamples = 25)
        assertTrue(loops.all { it.end - it.start >= 25 })
    }

    @Test
    fun returnsUpToThreeDistinctLoops() {
        val loops = LoopFinder.find(periodic(150, 30), minSamples = 20, count = 3, separation = 5)
        assertEquals(3, loops.size)
        for (a in loops) for (b in loops) if (a !== b) {
            assertTrue(kotlin.math.abs(a.start - b.start) >= 5 || kotlin.math.abs(a.end - b.end) >= 5)
        }
    }

    @Test
    fun nonRepeatingFootageIsRatedAsAJump() {
        // Brightness ramps steadily: the end never looks like the start.
        val ramp = List(80) { f -> FloatArray(30) { f * 3f } }
        val best = LoopFinder.find(ramp, minSamples = 30).first()
        assertTrue(LoopFinder.quality(best.ratio) == LoopFinder.Quality.VISIBLE)
    }

    @Test
    fun tooShortClipGivesNothing() {
        assertTrue(LoopFinder.find(periodic(10, 5), minSamples = 20).isEmpty())
    }
}
