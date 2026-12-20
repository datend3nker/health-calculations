package tech.mmarca.healthcalculations.signal

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CuffEstimateValidationTest {

    private val minute = 60_000L
    private var nextAt = 1_000_000L

    private fun sample(
        interval: Double = 900.0,
        rise: Double? = 150.0,
        pulse: Int = 66,
        sys: Int = 120,
        dia: Int = 80,
        gap: Long = 3 * minute,
        beats: Int = 40,
        quality: Double = 0.9,
        motion: Double? = 0.1,
        at: Long = nextAt++,
    ) = CuffEstimateSample(at, gap, beats, quality, motion, interval, rise, 300.0, -0.5, -0.8, 9, pulse, sys, dia)

    /** Pressures that follow the interval and the rise time, plus a little noise. */
    private fun linked(n: Int, seed: Long = 7): List<CuffEstimateSample> {
        val random = Random(seed)
        return List(n) {
            val interval = 750.0 + random.nextDouble() * 300
            val rise = 100.0 + random.nextDouble() * 80
            val sys = 120 - 0.08 * (interval - 900) + 0.1 * (rise - 140) + random.nextGaussian() * 1.0
            val dia = 80 - 0.04 * (interval - 900) + random.nextGaussian() * 0.8
            sample(interval = interval, rise = rise, pulse = (60000 / interval).toInt(), sys = sys.toInt(), dia = dia.toInt())
        }
    }

    /** Features unrelated to the pressures. */
    private fun unrelated(n: Int, seed: Long = 11): List<CuffEstimateSample> {
        val random = Random(seed)
        return List(n) {
            sample(
                interval = 750.0 + random.nextDouble() * 300,
                rise = 100.0 + random.nextDouble() * 80,
                pulse = 55 + random.nextInt(25),
                sys = 110 + random.nextInt(25),
                dia = 70 + random.nextInt(20),
            )
        }
    }

    @Test
    fun `under ten pairs is not enough and gives no model`() {
        val result = CuffEstimateValidation.validate(linked(9))
        assertEquals(CuffEstimateStatus.NOT_ENOUGH_PAIRS, result.status)
        assertNull(result.systolic)
        assertNull(result.diastolic)
        assertEquals(9, result.validPairs)
    }

    @Test
    fun `pairs that fail the quality filter do not count`() {
        val bad = listOf(
            sample(gap = 16 * minute),
            sample(beats = 11),
            sample(quality = 0.4),
            sample(motion = 0.6),
        )
        val result = CuffEstimateValidation.validate(linked(8) + bad)
        assertEquals(12, result.inputPairs)
        assertEquals(8, result.validPairs)
        assertEquals(CuffEstimateStatus.NOT_ENOUGH_PAIRS, result.status)
    }

    @Test
    fun `a window without a motion reading is kept`() {
        assertTrue(CuffEstimateValidation.usable(sample(motion = null)))
        assertTrue(CuffEstimateValidation.usable(sample(gap = 15 * minute)))
    }

    @Test
    fun `pressures that follow the features are validated with an error range`() {
        val result = CuffEstimateValidation.validate(linked(30))
        assertEquals(CuffEstimateStatus.VALIDATED, result.status)
        val sys = checkNotNull(result.systolic)
        val dia = checkNotNull(result.diastolic)
        assertTrue(sys.improvement >= CuffEstimateValidation.MIN_IMPROVEMENT)
        assertTrue(sys.modelMae < sys.baselineMae)
        assertTrue(dia.modelMae < dia.baselineMae)
        assertTrue(sys.signStable && dia.signStable)
        assertEquals(1.96 * sys.modelSd, sys.rangeMmHg, 1e-9)
        assertTrue(sys.rangeMmHg < 10.0)
    }

    @Test
    fun `pressures unrelated to the features are not validated`() {
        val result = CuffEstimateValidation.validate(unrelated(30))
        assertEquals(CuffEstimateStatus.NOT_VALIDATED, result.status)
        assertTrue(result.systolic != null)
    }

    @Test
    fun `identical pressures leave nothing to improve on`() {
        val result = CuffEstimateValidation.validate(List(12) { sample(interval = 800.0 + it * 10, sys = 120, dia = 80) })
        assertEquals(CuffEstimateStatus.NOT_VALIDATED, result.status)
        assertFalse(checkNotNull(result.systolic).passes)
    }

    @Test
    fun `a feature missing in one pair is not a candidate`() {
        val samples = linked(30).toMutableList()
        samples[3] = sample(rise = null, interval = 900.0, sys = 120, dia = 80)
        val result = CuffEstimateValidation.validate(samples)
        val used = result.systolic!!.features + result.diastolic!!.features
        assertFalse(used.contains(CuffEstimateFeature.RISE))
    }

    @Test
    fun `the correlation of a feature with the pressures is Pearson r`() {
        val samples = List(10) { sample(interval = 700.0 + it * 20, sys = 100 + it * 2, dia = 90 - it) }
        val interval = CuffEstimateValidation.validate(samples).correlations.first { it.feature == CuffEstimateFeature.INTERVAL }
        assertEquals(1.0, interval.systolicR!!, 1e-9)
        assertEquals(-1.0, interval.diastolicR!!, 1e-9)
        assertEquals(10, interval.pairs)
    }

    @Test
    fun `a constant feature has no correlation`() {
        val samples = List(10) { sample(interval = 900.0, sys = 100 + it) }
        val interval = CuffEstimateValidation.validate(samples).correlations.first { it.feature == CuffEstimateFeature.INTERVAL }
        assertNull(interval.systolicR)
    }

    @Test
    fun `a cuff reading paired twice counts once`() {
        val one = linked(6)
        val twice = one + one.map { sample(interval = it.intervalMillis, sys = it.systolicMmHg, dia = it.diastolicMmHg, at = it.cuffAtMillis, gap = 5 * minute) }
        val result = CuffEstimateValidation.validate(twice)
        assertEquals(6, result.validPairs)
        assertEquals(CuffEstimateStatus.NOT_ENOUGH_PAIRS, result.status)
    }

    @Test
    fun `only the newest pairs are looked at`() {
        val result = CuffEstimateValidation.validate(linked(CuffEstimateValidation.MAX_PAIRS + 15))
        assertEquals(CuffEstimateValidation.MAX_PAIRS, result.validPairs)
    }

    @Test
    fun `a non-finite feature has no correlation and is no candidate`() {
        val samples = linked(12).mapIndexed { i, s -> if (i == 3) sample(interval = Double.NaN, sys = s.systolicMmHg, dia = s.diastolicMmHg) else s }
        val result = CuffEstimateValidation.validate(samples)
        assertFalse(result.systolic!!.features.contains(CuffEstimateFeature.INTERVAL))
    }
}
