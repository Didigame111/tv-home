package br.arthur.tvhome

import java.util.Calendar
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkyTest {
    private fun at(hour: Int, minute: Int = 0, day: Int = 15): SkyMoment {
        val millis = Calendar.getInstance().apply {
            clear()
            set(2026, Calendar.JANUARY, day, hour, minute)
        }.timeInMillis
        return SkyMoment(millis, 1920, 1080, 2f)
    }

    private fun overlap(x: Float, y: Float, w: Float, h: Float, z: Zone) =
        x < z.right && x + w > z.left && y < z.bottom && y + h > z.top

    @Test
    fun `sun is up at noon and stars are out at midnight`() {
        val noon = at(12)
        assertTrue(noon.sunUp)
        assertEquals(0f, noon.starVis, 0f)
        assertEquals(0f, noon.lampVis, 0f)
        val midnight = at(0)
        assertFalse(midnight.sunUp)
        assertEquals(1f, midnight.starVis, 0f)
        assertEquals(1f, midnight.lampVis, 0f)
    }

    @Test
    fun `a settled night sky needs no repainting for minutes`() {
        // New moon on 18 January 2026, so nothing moves across the sky.
        assertEquals(at(1, 0, 18).backKey, at(1, 0, 18).backKey)
        val keys = (0 until 10).map { at(1, it, 18).backKey }.toSet()
        assertTrue("${keys.size} looks in ten minutes", keys.size <= 4)
    }

    @Test
    fun `the clock always clears the sun when there is room to`() {
        val random = Random(1)
        for (minute in 390..1110 step 5) {
            val bodies = at(minute / 60, minute % 60, 18).bodies(pad = 140f) // new moon: the sun alone
            repeat(20) {
                // A "12:45" sized block between the margins and the hills.
                val (x, y) = clearSpot(640f, 300f, 112f, 112f, 1808f, 561f, bodies, random)
                assertTrue(x >= 112f && x + 640f <= 1808f && y >= 112f && y + 300f <= 562f)
                assertTrue("covers the sun at $minute", bodies.none { overlap(x, y, 640f, 300f, it) })
            }
        }
    }

    @Test
    fun `with nowhere clear the clock covers as little as it can`() {
        val wall = Zone(0f, 0f, 900f, 1000f)
        val (x, _) = clearSpot(400f, 100f, 0f, 0f, 1000f, 200f, listOf(wall), Random(3))
        assertTrue("x was $x", x > 570f)
    }

    @Test
    fun `an open sky uses all of it`() {
        val random = Random(5)
        val xs = List(300) { clearSpot(400f, 100f, 0f, 0f, 1400f, 300f, emptyList(), random).first }
        assertTrue(xs.min() < 100f && xs.max() > 900f)
    }

    @Test
    fun `an unlit moon takes no room`() {
        assertTrue(at(12, 0, 18).bodies(10f).size == 1)
    }
}
