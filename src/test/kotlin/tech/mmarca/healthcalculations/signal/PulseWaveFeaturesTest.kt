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

    /**
     * An upside-down window with a strong secondary wave after each systolic peak, as a real watch gives:
     * the signal falls fast with each pulse and a dicrotic wave follows, so a detector run on the turned
     * signal finds a second beat in each pulse. The period breathes by [breathing] around [periodMillis].
     */
    private fun dicroticInverted(
        periodMillis: Double = 1_000.0,
        breathing: Double = 0.04,
        noise: Double = 0.0,
    ): Pair<DoubleArray, DoubleArray> {
        val random = Random(11)
        val count = 60 * 25
        val times = DoubleArray(count) { 1_000.0 + it * 40.0 }
        var foot = 0.0
        var nextFoot = periodMillis
        val values = DoubleArray(count) { i ->
            val t = i * 40.0
            while (t >= nextFoot) {
                foot = nextFoot
                nextFoot += periodMillis * (1 + breathing * Math.sin(2 * PI * nextFoot / 5_000.0))
            }
            val phase = t - foot
            val rise = 150.0
            val shape = if (phase < rise) {
                0.5 * (1 - cos(PI * phase / rise))
            } else {
                val after = phase - rise
                exp(-after / 200.0) + 0.6 * exp(-((after - 230.0) * (after - 230.0)) / (2 * 60.0 * 60.0))
            }
            100_000.0 - 20_000.0 * shape + random.nextGaussian() * noise * 20_000.0
        }
        return times to values
    }

    @Test
    fun `an upside-down pulse with a dicrotic wave is accepted and its interval is the heart's`() {
        val (t, v) = dicroticInverted()
        val d = PulseWaveFeatures.diagnose(t, v)
        assertTrue("${d.rejection} ${d.detectedBeats} ${d.usableBeats} ${d.beatRejections}", d.upsideDown)
        assertNull("${d.rejection} ${d.beatRejections} ${d.signalQuality}", d.rejection)
        val w = d.window!!
        assertTrue("${w.signalQuality}", w.signalQuality > 0.5)
        assertEquals(w.detectedBeats, d.detectedBeats)
        assertEquals(1_000.0, w.intervalMillis, 20.0)
        assertTrue("${w.usableBeats} of ${w.detectedBeats}", w.usableBeats >= 0.8 * w.detectedBeats)
        assertEquals(150.0, w.riseMillis, 45.0)
    }

    @Test
    fun `caller beat times of an upside-down signal are its feet`() {
        val (t, v) = dicroticInverted()
        val feet = PpgBeats.detect(t, v)!!
        val own = PulseWaveFeatures.diagnose(t, v)
        val given = PulseWaveFeatures.diagnose(t, v, beatTimesMillis = feet)
        assertNull(given.rejection)
        assertEquals(own.window!!.intervalMillis, given.window!!.intervalMillis, 1e-9)
    }

    @Test
    fun `an upside-down window of mostly noise is still rejected`() {
        val (t, v) = dicroticInverted(noise = 3.0)
        assertNull(PulseWaveFeatures.extract(t, v))
    }

    private fun diag(w: Pair<DoubleArray, DoubleArray>) = PulseWaveFeatures.diagnose(w.first, w.second)

    /** A 60 s window whose every [every]th beat (none when 0) comes [shiftMillis] late, so two intervals are off. */
    private fun irregular(every: Int, shiftMillis: Double): Pair<DoubleArray, DoubleArray> {
        val feet = ArrayList<Double>()
        var at = 500.0
        var n = 0
        while (at < 62_000.0) {
            feet += at + if (every > 0 && n % every == 7 % every) shiftMillis else 0.0
            at += 800.0
            n++
        }
        val times = DoubleArray(1_500) { 1_000.0 + it * 40.0 }
        val values = DoubleArray(times.size) { i ->
            val t = times[i]
            val foot = feet.lastOrNull { it <= t } ?: -1e9
            100_000.0 + 20_000.0 * pulse(t - foot, 200.0, 250.0) + 300.0 * Math.sin(t / 4_000.0)
        }
        return times to values
    }

    private fun confidenceWithShifted(every: Int, shiftMillis: Double, motion: Double? = null) =
        irregular(every, shiftMillis).let { (t, v) -> PulseWaveFeatures.diagnose(t, v, motionLevel = motion) }

    @Test
    fun `a clean window has a high confidence in whole percent`() {
        val (t, v) = window(seconds = 60)
        val w = PulseWaveFeatures.diagnose(t, v).window!!
        assertTrue("${w.confidence}", w.confidence >= PulseWaveFeatures.HIGH_CONFIDENCE)
        assertEquals(PulseWaveReliability.HIGH, w.reliability)
        assertEquals((w.confidence * 100).toInt().toDouble(), w.confidencePercent.toDouble(), 1.0)
        assertEquals(w.signalQuality, w.confidence, 0.0)
    }

    @Test
    fun `polarity is the waveform skew, the same right way up and upside down`() {
        val (t, v) = window()
        val mean = v.average()
        val inverted = DoubleArray(v.size) { 2 * mean - v[it] }
        val up = PulseWaveFeatures.diagnose(t, v)
        val down = PulseWaveFeatures.diagnose(t, inverted)
        assertTrue("${up.confidence}", up.confidence!!.polarity > 0.0)
        assertEquals(up.confidence!!.polarity, down.confidence!!.polarity, 1e-6)
    }

    @Test
    fun `polarity falls to its floor for a waveform that is not skewed upwards`() {
        // A pure sine has no skew; its beats are found, but the polarity factor must not be certain.
        val n = 25 * 40
        val t = DoubleArray(n) { it * 40.0 }
        val v = DoubleArray(n) { Math.sin(2 * Math.PI * 1.1 * it / 25.0) }
        val d = PulseWaveFeatures.diagnose(t, v)
        val c = d.confidence!!
        assertEquals(PulseWaveFeatures.POLARITY_FLOOR, c.polarity, 0.15)
    }

    @Test
    fun `a clean upside-down window with a dicrotic wave is as confident as the right way up one`() {
        val d = diag(dicroticInverted())
        assertTrue(d.upsideDown)
        assertTrue("${d.signalQuality}", d.signalQuality!! >= PulseWaveFeatures.GOOD_CONFIDENCE)
        assertEquals(1.0, d.confidence!!.polarity, 1e-9)
    }

    @Test
    fun `one outlier interval leaves the window good`() {
        val clean = confidenceWithShifted(every = 0, shiftMillis = 0.0).window!!
        val single = confidenceWithShifted(every = 40, shiftMillis = 400.0)
        assertNull("${single.rejection}", single.rejection)
        assertTrue("${single.signalQuality}", single.signalQuality!! >= PulseWaveFeatures.GOOD_CONFIDENCE)
        assertTrue(single.signalQuality!! < clean.confidence)
    }

    @Test
    fun `many outlier intervals give a low confidence that is reported, not dropped`() {
        val many = confidenceWithShifted(every = 3, shiftMillis = 300.0)
        val few = confidenceWithShifted(every = 12, shiftMillis = 300.0)
        val clean = confidenceWithShifted(every = 0, shiftMillis = 0.0)
        assertTrue("${many.signalQuality} ${many.rejection}", many.rejection != null || many.window!!.reliability == PulseWaveReliability.LOW)
        assertTrue("${few.signalQuality} < ${clean.signalQuality}", few.signalQuality!! < clean.signalQuality!!)
        assertTrue(many.signalQuality!! < few.signalQuality!!)
    }

    @Test
    fun `noise lowers the confidence`() {
        val clean = diag(window(seconds = 60, seed = 5)).signalQuality!!
        val noisy = diag(window(seconds = 60, seed = 5, noise = 0.12))
        assertTrue("${noisy.rejection} ${noisy.signalQuality}", noisy.signalQuality == null || noisy.signalQuality!! < clean)
    }

    @Test
    fun `motion lowers the confidence without rejecting a window under the limit`() {
        val (t, v) = window(seconds = 60, seed = 5)
        val still = PulseWaveFeatures.diagnose(t, v, motionLevel = 0.0, maxMotionLevel = 0.5)
        val moving = PulseWaveFeatures.diagnose(t, v, motionLevel = 0.3, maxMotionLevel = 0.5)
        assertNull(moving.rejection)
        assertTrue(moving.signalQuality!! < still.signalQuality!!)
        assertEquals(PulseWaveRejection.MOTION, PulseWaveFeatures.diagnose(t, v, motionLevel = 0.6, maxMotionLevel = 0.5).rejection)
    }

    @Test
    fun `more usable beats give more confidence`() {
        val few = diag(window(seconds = 30, seed = 5)).confidence!!
        val more = diag(window(seconds = 60, seed = 5)).confidence!!
        assertTrue("${few.count} ${more.count}", few.count < more.count)
        assertEquals(1.0, more.count, 1e-9)
    }

    @Test
    fun `the confidence does not depend on the unit the caller measures motion in`() {
        val (t, v) = window(seconds = 60, seed = 5)
        val a = PulseWaveFeatures.diagnose(t, v, motionLevel = 0.05, maxMotionLevel = 0.1).signalQuality!!
        val b = PulseWaveFeatures.diagnose(t, v, motionLevel = 50.0, maxMotionLevel = 100.0).signalQuality!!
        assertEquals(a, b, 1e-9)
    }

    @Test
    fun `the reliability follows the thresholds`() {
        assertEquals(PulseWaveReliability.HIGH, PulseWaveReliability.of(0.75))
        assertEquals(PulseWaveReliability.MEDIUM, PulseWaveReliability.of(0.62))
        assertEquals(PulseWaveReliability.LOW, PulseWaveReliability.of(0.49))
        assertEquals(61L, PulseWaveConfidence.percent(0.619).toLong())
        assertEquals(49L, PulseWaveConfidence.percent(0.499).toLong())
        assertEquals(50L, PulseWaveConfidence.percent(0.5).toLong())
        assertEquals(74L, PulseWaveConfidence.percent(0.7499).toLong())
        for (c in listOf(0.0, 0.2, 0.495, 0.4999, 0.5, 0.62, 0.7499, 0.75, 1.0)) {
            assertEquals("$c", PulseWaveReliability.of(c), PulseWaveReliability.of(PulseWaveConfidence.percent(c) / 100.0))
        }
    }
}
