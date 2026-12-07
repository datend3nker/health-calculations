package tech.mmarca.healthcalculations.insights

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.signal.MovementRhythm

class StrengthAnalysisTest {
    private val hz = MovementRhythm.HZ
    private val random = Random(7)

    /** Seconds of rest, then [reps] repetitions of [period] seconds along a tilted axis, then rest. */
    private fun recording(vararg sets: Pair<Int, Double>, restSeconds: Int = 40): Triple<DoubleArray, DoubleArray, DoubleArray> {
        val x = ArrayList<Double>()
        val y = ArrayList<Double>()
        val z = ArrayList<Double>()
        fun rest() = repeat(restSeconds * hz) {
            x += 0.002 * random.nextDouble(-1.0, 1.0); y += 0.002 * random.nextDouble(-1.0, 1.0); z += 1.0
        }
        rest()
        for ((reps, period) in sets) {
            val n = (reps * period * hz).toInt()
            repeat(n) {
                val s = 0.4 * sin(2 * PI * it / (period * hz))
                x += 0.6 * s + 0.01 * random.nextDouble(-1.0, 1.0)
                y += 0.8 * s + 0.01 * random.nextDouble(-1.0, 1.0)
                z += 1.0 + 0.2 * s
            }
            rest()
        }
        return Triple(x.toDoubleArray(), y.toDoubleArray(), z.toDoubleArray())
    }

    private fun analyse(axes: Triple<DoubleArray, DoubleArray, DoubleArray>) =
        StrengthAnalysis.analyse(axes.first, axes.second, axes.third)

    @Test
    fun `counts each set and its repetitions`() {
        val summary = analyse(recording(12 to 2.5, 15 to 2.0, 10 to 3.0))
        assertEquals(3, summary.sets.size)
        val counts = summary.sets.map { it.repetitions }
        listOf(12, 15, 10).zip(counts).forEach { (truth, counted) -> assertTrue("$truth vs $counted", counted in truth - 2..truth + 2) }
        assertEquals(counts.sum(), summary.repetitions)
    }

    @Test
    fun `a set sits where it was done`() {
        val set = analyse(recording(12 to 2.5)).sets.single()
        assertTrue(set.startSeconds in 36.0..44.0)
        assertTrue(set.endSeconds in 66.0..74.0)
    }

    @Test
    fun `a still wrist has no set`() {
        assertTrue(analyse(recording()).sets.isEmpty())
    }

    @Test
    fun `a few repetitions are not a set`() {
        assertTrue(analyse(recording(3 to 2.0)).sets.isEmpty())
    }

    @Test
    fun `noise is not a set`() {
        val n = 120 * hz
        val x = DoubleArray(n) { 0.2 * random.nextDouble(-1.0, 1.0) }
        val y = DoubleArray(n) { 0.2 * random.nextDouble(-1.0, 1.0) }
        val z = DoubleArray(n) { 1.0 + 0.2 * random.nextDouble(-1.0, 1.0) }
        assertTrue(StrengthAnalysis.analyse(x, y, z).sets.isEmpty())
    }

    @Test
    fun `the first eigenvector of a diagonal-dominant matrix`() {
        val v = StrengthAnalysis.firstEigenvector(arrayOf(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, 4.0, 2.0), doubleArrayOf(0.0, 2.0, 1.0)))
        // eigenvalue 5 along (0, 2, 1)/√5
        assertEquals(0.0, v[0], 1e-9)
        assertEquals(2.0, v[1] / v[2], 1e-9)
    }
}
