package tech.mmarca.healthcalculations.signal

import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PulseWaveFeaturesTest {

    /**
     * One pulse at [phaseMillis] after its foot: a half-cosine upstroke of exactly [riseMillis], then an
     * exponential fall with time constant [decayMillis], plus a small reflected bump 300 ms after the peak.
     */
    private fun pulse(phaseMillis: Double, riseMillis: Double, decayMillis: Double): Double = when {
        phaseMillis < 0 -> 0.0
        phaseMillis < riseMillis -> 0.5 * (1 - cos(PI * phaseMillis / riseMillis))
        else -> {
            val after = phaseMillis - riseMillis
            val bump = 0.12 * exp(-((after - 300) * (after - 300)) / (2 * 60.0 * 60.0))
            exp(-after / decayMillis) + bump
        }
    }

    /** A 25 Hz window of [seconds] with the foot of every pulse [periodMillis] apart, on a DC level and a slow drift. */
    private fun window(
        seconds: Int = 30,
        periodMillis: Double = 800.0,
        riseMillis: Double = 200.0,
        decayMillis: Double = 250.0,
        noise: Double = 0.0,
        seed: Long = 3,
    ): Pair<DoubleArray, DoubleArray> {
        val random = Random(seed)
        val count = seconds * 25
        val times = DoubleArray(count) { 1_000.0 + it * 40.0 }
        val values = DoubleArray(count) { i ->
            val t = i * 40.0
            val phase = t - Math.floor(t / periodMillis) * periodMillis
            100_000.0 + 20_000.0 * pulse(phase, riseMillis, decayMillis) + 300.0 * Math.sin(t / 4_000.0) +
                random.nextGaussian() * noise * 20_000.0
        }
        return times to values
    }

    @Test
    fun `the rise time of a known pulse is recovered within a sample`() {
        val (t, v) = window(riseMillis = 200.0)
        val result = PulseWaveFeatures.extract(t, v)!!
        assertEquals(200.0, result.riseMillis, 45.0)
        assertEquals(800.0, result.intervalMillis, 20.0)
        assertTrue("${result.usableBeats} of ${result.detectedBeats}", result.usableBeats >= 20)
        assertTrue("${result.signalQuality}", result.signalQuality > 0.8)
    }

    @Test
    fun `a slower upstroke gives a longer rise time`() {
        val fast = extract(window(riseMillis = 140.0))!!
        val slow = extract(window(riseMillis = 260.0))!!
        assertTrue("${fast.riseMillis} < ${slow.riseMillis}", slow.riseMillis - fast.riseMillis > 60.0)
    }

    @Test
    fun `a wider pulse gives a wider half height width`() {
        val narrow = extract(window(decayMillis = 150.0))!!
        val wide = extract(window(decayMillis = 400.0))!!
        assertNotNull(narrow.widthHalfMillis)
        assertNotNull(wide.widthHalfMillis)
        assertTrue(wide.widthHalfMillis!! - narrow.widthHalfMillis!! > 80.0)
    }

    @Test
    fun `the interval follows the heart rate`() {
        val (t, v) = window(periodMillis = 1000.0)
        assertEquals(1000.0, PulseWaveFeatures.extract(t, v)!!.intervalMillis, 25.0)
    }

    @Test
    fun `modest noise leaves the rise time near the true one`() {
        val (t, v) = window(noise = 0.04)
        val result = PulseWaveFeatures.extract(t, v)!!
        assertEquals(200.0, result.riseMillis, 60.0)
    }

    @Test
    fun `a window of mostly noise gives nothing`() {
        val (t, v) = window(noise = 3.0)
        assertNull(PulseWaveFeatures.extract(t, v))
    }

    @Test
    fun `a window with a gap gives nothing`() {
        val (t, v) = window()
        val keep = t.indices.filter { it < 300 || it > 330 }
        assertNull(PulseWaveFeatures.extract(DoubleArray(keep.size) { t[keep[it]] }, DoubleArray(keep.size) { v[keep[it]] }))
    }

    @Test
    fun `a short window gives nothing`() {
        val (t, v) = window(seconds = 15)
        assertNull(PulseWaveFeatures.extract(t, v))
    }

    @Test
    fun `motion over the limit gives nothing and motion under it is kept`() {
        val (t, v) = window()
        assertNull(PulseWaveFeatures.extract(t, v, motionLevel = 80.0, maxMotionLevel = 50.0))
        assertEquals(20.0, PulseWaveFeatures.extract(t, v, motionLevel = 20.0, maxMotionLevel = 50.0)!!.motionLevel!!, 0.0)
        assertNull(PulseWaveFeatures.extract(t, v)!!.motionLevel)
    }

    @Test
    fun `an irregular rhythm lowers the quality`() {
        val (t, v) = window(seed = 5)
        val steady = PulseWaveFeatures.extract(t, v)!!
        // Beats supplied from the detector, with a third of them moved by 150 ms.
        val beats = PpgBeats.detect(t, v)!!.mapIndexed { i, b -> if (i % 3 == 0) b + 150.0 else b }.toDoubleArray()
        val ragged = PulseWaveFeatures.extract(t, v, beatTimesMillis = beats)
        assertTrue(ragged == null || ragged.signalQuality < steady.signalQuality)
    }

    @Test
    fun `the second derivative waves are found on a pulse with a clear upstroke`() {
        val result = extract(window())!!
        assertNotNull(result.bOverA)
        assertTrue(result.bOverA!! < 0)
        assertTrue(abs(result.bOverA!!) < 5)
    }

    private fun extract(w: Pair<DoubleArray, DoubleArray>) = PulseWaveFeatures.extract(w.first, w.second)

    @Test
    fun `diagnose of a clean window gives the same window as extract and no rejection`() {
        val (t, v) = window()
        val d = PulseWaveFeatures.diagnose(t, v)
        val e = PulseWaveFeatures.extract(t, v)!!
        assertNull(d.rejection)
        assertEquals(e.usableBeats, d.window!!.usableBeats)
        assertEquals(e.signalQuality, d.window!!.signalQuality, 0.0)
        assertEquals(t.size, d.samples)
        assertEquals(e.usableBeats, d.usableBeats)
        assertEquals(40.0, d.longestGapMillis, 1e-9)
        assertEquals(800.0, d.medianIntervalMillis!!, 20.0)
    }

    @Test
    fun `diagnose names the gate that dropped a window`() {
        val (t, v) = window()
        assertEquals(PulseWaveRejection.MOTION, PulseWaveFeatures.diagnose(t, v, 5.0, 1.0).rejection)
        val (st, sv) = window(seconds = 10)
        assertEquals(PulseWaveRejection.TOO_SHORT, PulseWaveFeatures.diagnose(st, sv).rejection)
        val gapped = t.copyOf()
        for (i in 300 until gapped.size) gapped[i] += 200.0
        val gap = PulseWaveFeatures.diagnose(gapped, v)
        assertEquals(PulseWaveRejection.GAP, gap.rejection)
        assertEquals(240.0, gap.longestGapMillis, 1e-9)
        assertNull(gap.window)
        val flat = PulseWaveFeatures.diagnose(t, DoubleArray(t.size) { 1.0 })
        assertEquals(PulseWaveRejection.NO_RHYTHM, flat.rejection)
    }

    @Test
    fun `an upside-down pulse is turned around and measured like the right way up one`() {
        val (t, v) = window()
        val mean = v.average()
        val inverted = DoubleArray(v.size) { 2 * mean - v[it] }
        val up = PulseWaveFeatures.diagnose(t, v)
        val down = PulseWaveFeatures.diagnose(t, inverted)
        assertTrue(!up.upsideDown)
        assertTrue(down.upsideDown)
        assertNull(down.rejection)
        assertEquals(up.window!!.riseMillis, down.window!!.riseMillis, 45.0)
        assertEquals(800.0, down.window!!.intervalMillis, 20.0)
    }

    @Test
    fun `diagnose counts why beats were not measured`() {
        val (t, v) = window(riseMillis = 700.0, decayMillis = 100.0)
        val d = PulseWaveFeatures.diagnose(t, v)
        assertTrue("${d.rejection} ${d.beatRejections}", d.beatRejections.isNotEmpty() || d.rejection == null)
    }
}
