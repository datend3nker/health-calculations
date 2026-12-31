package tech.mmarca.healthcalculations.insights

import java.time.Instant
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.table
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.wornNight

class SleepWakeModelTest {

    /**
     * The trees give the probabilities LightGBM gave for the same feature rows: the fixture is
     * written beside the trees by the training script (`sleep-wake` of Hale-MTU/sleep-models), each line the
     * features and LightGBM's probability last.
     */
    @Test
    fun `the trees match the trained model`() {
        val lines = requireNotNull(javaClass.getResourceAsStream("/sleepwake/parity.txt")) { "fixture missing" }
            .bufferedReader().readLines().filter { it.isNotBlank() }
        assertTrue(lines.size > 100)
        for (line in lines) {
            val values = line.split(' ').map { if (it == "nan") Float.NaN else it.toFloat() }
            val features = values.dropLast(1).toFloatArray()
            assertEquals(SleepWakeFeatures.names.size, features.size)
            val expected = values.last()
            val actual = SleepWakeModel.wakeProbabilities(arrayOf(features))[0]
            assertTrue("expected $expected, got $actual for $line", abs(expected - actual) < 1e-4f)
        }
    }

    /** The reference values are scipy's median_filter(size=11, mode="nearest") on the same twelve values. */
    @Test
    fun `the wake probabilities are a centred median over eleven minutes, the ends repeated`() {
        val input = floatArrayOf(0.9f, 0.1f, 0.8f, 0.2f, 0.7f, 0.3f, 0.6f, 0.4f, 0.5f, 0.95f, 0.05f, 0.85f)
        val expected = floatArrayOf(0.9f, 0.8f, 0.7f, 0.6f, 0.6f, 0.5f, 0.5f, 0.6f, 0.6f, 0.7f, 0.85f, 0.85f)
        val actual = SleepWakeModel.smooth(input)
        for (i in expected.indices) assertEquals("minute $i", expected[i], actual[i], 1e-6f)
    }

    @Test
    fun `a worn night is sleep inside, and the charger is never sleep whatever the signals`() {
        val start = Instant.parse("2026-03-01T22:00:00Z")
        val night = wornNight(start)
        val rows = night + List(60) { table(night.last().time.plusSeconds(60L * (it + 1)), charging = true) }
        val grid = requireNotNull(WearMinuteGrid.of(rows))
        val wear = WearStateDetector.detect(grid, WearStateDetector.Config())
        val labels = SleepWakeModel.labels(grid, wear, SptWindowDetector.detect(grid, wear, SptWindowDetector.Config()))
        val asleep = (100 until 400).count { labels[it] == SleepLabels.Sleep }
        assertTrue("asleep $asleep of 300", asleep > 270)
        assertTrue((grid.size - 60 until grid.size).all { labels[it] == SleepLabels.Gap })
    }
}
