package tech.mmarca.healthcalculations.insights

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PulseNightWindowTest {

    /** A day of 900 minutes awake, an evening from 600 on, 480 asleep and 120 awake again. */
    private val pulse = FloatArray(1500) { if (it in 900 until 1380) 55f + it % 3 else 75f + it % 9 }
    private val still = FloatArray(1500)

    private fun find(pulse: FloatArray = this.pulse, steps: FloatArray = still) = PulseNightWindow.find(pulse, steps, from = 600)

    private fun assertNear(first: Int, last: Int, found: IntRange?) =
        assertTrue("$found", found != null && abs(found.first - first) <= 3 && abs(found.last - last) <= 3)

    @Test
    fun `the stretch of low pulse is the night`() = assertNear(900, 1379, find())

    @Test
    fun `an hour of a higher pulse, or of none, does not end it`() {
        assertNear(900, 1379, find(pulse.copyOf().also { it.fill(80f, 1100, 1160) }))
        assertNear(900, 1379, find(pulse.copyOf().also { it.fill(Float.NaN, 1100, 1160) }))
    }

    @Test
    fun `steps end it where the pulse does not`() {
        val lying = pulse.copyOf().also { it.fill(58f, 1380, 1500) }
        assertEquals(1499, find(lying)!!.last)
        assertNear(900, 1379, find(lying, still.copyOf().also { it.fill(20f, 1380, 1500) }))
    }

    @Test
    fun `it does not begin before the hour it is looked for from, and minutes without a pulse do not add to it`() {
        val low = pulse.copyOf().also { it.fill(55f, 500, 900) }
        assertEquals(600, find(low)!!.first)
        assertNear(900, 1379, find(pulse.copyOf().also { it.fill(Float.NaN, 700, 900) }))
    }

    @Test
    fun `a short stretch is no night, and too few minutes with a pulse give none`() {
        assertNull(find(FloatArray(1500) { if (it in 900 until 1050) 55f else 75f + it % 9 }))
        assertNull(find(FloatArray(1500) { if (it % 20 == 0 && it < 1000) 55f else Float.NaN }))
    }
}
