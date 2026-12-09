package tech.mmarca.healthcalculations.insights

import java.time.Instant
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.powerSaveNight
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.pulseOnlyNight
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.table
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.wornNight

class SleepWakeModelTest {

    /**
     * The trees give the probabilities LightGBM gave for the same feature rows: the fixture is
     * written beside the trees by the training script (`tools/sleep-model`), each line the
     * features and LightGBM's probability last. `parity_pulse.txt` is the pulse-only forest's
     * fixture: the same night with the movement columns NaN, as a night without accelerometer.
     */
    @Test
    fun `the trees match the trained model`() {
        parity("/sleepwake/parity.txt") { features, _ ->
            SleepWakeModel.wakeProbabilities(arrayOf(features))[0]
        }
    }

    @Test
    fun `the pulse-only forest matches the trained model`() {
        parity("/sleepwake/parity_pulse.txt") { features, _ ->
            SleepWakeModel.wakeProbabilities(arrayOf(features), SleepWakeModel.Regime.PulseOnly)[0]
        }
    }

    private fun parity(resource: String, score: (FloatArray, Float) -> Float) {
        val lines = requireNotNull(javaClass.getResourceAsStream(resource)) { "fixture missing" }
            .bufferedReader().readLines().filter { it.isNotBlank() }
        assertTrue("$resource has ${lines.size} rows", lines.size > 100)
        for (line in lines) {
            val values = line.split(' ').map { if (it == "nan") Float.NaN else it.toFloat() }
            val features = values.dropLast(1).toFloatArray()
            assertEquals(SleepWakeFeatures.names.size, features.size)
            val expected = values.last()
            val actual = score(features, expected)
            assertTrue("expected $expected, got $actual for $line", abs(expected - actual) < 1e-4f)
        }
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

    @Test
    fun `a night whose accelerometer never delivered is still read, by the pulse-only forest`() {
        val start = Instant.parse("2026-03-01T22:00:00Z")
        val grid = requireNotNull(WearMinuteGrid.of(pulseOnlyNight(start)))
        assertEquals(SleepWakeModel.Regime.PulseOnly, SleepWakeModel.regime(grid))
        val wear = WearStateDetector.detect(grid, WearStateDetector.Config())
        val labels = SleepWakeModel.labels(grid, wear, SptWindowDetector.detect(grid, wear, SptWindowDetector.Config()))
        val asleep = (100 until 400).count { labels[it] == SleepLabels.Sleep }
        assertTrue("asleep $asleep of 300", asleep > 200)
    }

    @Test
    fun `a power-save night is still read by the full forest`() {
        val start = Instant.parse("2026-03-01T22:00:00Z")
        val sparse = requireNotNull(WearMinuteGrid.of(powerSaveNight(start)))
        assertEquals(SleepWakeModel.Regime.Full, SleepWakeModel.regime(sparse))
        val wear = WearStateDetector.detect(sparse, WearStateDetector.Config())
        val labels = SleepWakeModel.labels(sparse, wear, SptWindowDetector.detect(sparse, wear, SptWindowDetector.Config()))
        val asleep = (100 until 400).count { labels[it] == SleepLabels.Sleep }
        assertTrue("asleep $asleep of 300", asleep > 200)
    }
}
