package tech.mmarca.healthcalculations.signal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CuffPulseWavePairingTest {

    private val minute = 60_000L
    private val day = 24 * 60 * minute
    private val t0 = 1_700_000_000_000L

    private fun cuff(at: Long) = CuffReading(at, 120, 80, 65)
    private fun auto(start: Long) = PulseWaveSlot(start, onDemand = false)
    private fun now(start: Long) = PulseWaveSlot(start, onDemand = true)

    @Test
    fun `the nearest automatic window within half an hour is taken`() {
        val pairs = CuffPulseWavePairing.pair(listOf(cuff(t0)), listOf(auto(t0 - 20 * minute), auto(t0 - 5 * minute), auto(t0 + 40 * minute)))
        assertEquals(1, pairs.size)
        assertEquals(t0 - 5 * minute, pairs[0].window.startMillis)
    }

    @Test
    fun `a window further than the tolerance is not paired`() {
        assertTrue(CuffPulseWavePairing.pair(listOf(cuff(t0)), listOf(auto(t0 + 31 * minute))).isEmpty())
        assertTrue(CuffPulseWavePairing.pair(listOf(cuff(t0)), listOf(now(t0 - 12 * minute))).isEmpty())
    }

    @Test
    fun `an on-demand window within ten minutes beats a nearer automatic one`() {
        val pairs = CuffPulseWavePairing.pair(listOf(cuff(t0)), listOf(auto(t0 - 1 * minute), now(t0 - 8 * minute)))
        assertTrue(pairs.single().window.onDemand)
    }

    @Test
    fun `an on-demand window past ten minutes falls back to an automatic one`() {
        val pairs = CuffPulseWavePairing.pair(listOf(cuff(t0)), listOf(now(t0 - 15 * minute), auto(t0 - 20 * minute)))
        assertFalse(pairs.single().window.onDemand)
    }

    @Test
    fun `a window pairs with one reading only`() {
        val pairs = CuffPulseWavePairing.pair(listOf(cuff(t0), cuff(t0 + 2 * minute)), listOf(auto(t0 - 1 * minute)))
        assertEquals(1, pairs.size)
        assertEquals(t0, pairs[0].cuff.atMillis)
    }

    @Test
    fun `readings in a row take their own windows`() {
        val pairs = CuffPulseWavePairing.pair(listOf(cuff(t0 + 2 * minute), cuff(t0)), listOf(auto(t0 - 1 * minute), auto(t0 + 3 * minute)))
        assertEquals(2, pairs.size)
        assertEquals(listOf(t0, t0 + 2 * minute), pairs.map { it.cuff.atMillis })
        assertEquals(2, pairs.map { it.window.id }.toSet().size)
    }

    @Test
    fun `a window used before is not offered again`() {
        val window = auto(t0)
        assertTrue(CuffPulseWavePairing.pair(listOf(cuff(t0)), listOf(window), usedWindowIds = setOf(window.id)).isEmpty())
    }

    @Test
    fun `the distance is that of the window's middle`() {
        val pair = CuffPulseWavePairing.pair(listOf(cuff(t0)), listOf(now(t0 - 5 * minute))).single()
        assertEquals(5 * minute - 30_000L, pair.distanceMillis)
    }

    @Test
    fun `no pairs is no calibration`() {
        val status = CuffPulseWavePairing.status(emptyList(), t0)
        assertEquals(0, status.pairs)
        assertFalse(status.complete)
        assertNull(status.validUntilMillis)
        assertFalse(status.expired)
    }

    private fun pairAt(at: Long) = CuffPulseWavePair(cuff(at), auto(at), 0)

    @Test
    fun `three pairs within thirty days are a calibration valid thirty days from the newest`() {
        val pairs = listOf(pairAt(t0), pairAt(t0 + 2 * day), pairAt(t0 + 5 * day))
        val status = CuffPulseWavePairing.status(pairs, t0 + 6 * day)
        assertEquals(3, status.pairs)
        assertTrue(status.complete)
        assertEquals(t0 + 35 * day, status.validUntilMillis)
        assertFalse(status.expired)
        assertTrue(CuffPulseWavePairing.status(pairs, t0 + 36 * day).expired)
    }

    @Test
    fun `two pairs are not enough`() {
        val status = CuffPulseWavePairing.status(listOf(pairAt(t0), pairAt(t0 + day)), t0 + day)
        assertEquals(2, status.pairs)
        assertFalse(status.complete)
        assertFalse(status.expired)
    }

    @Test
    fun `a pair older than thirty days before the newest is outside the set`() {
        val status = CuffPulseWavePairing.status(listOf(pairAt(t0), pairAt(t0 + 40 * day), pairAt(t0 + 41 * day)), t0 + 41 * day)
        assertEquals(2, status.pairs)
        assertFalse(status.complete)
    }
}
