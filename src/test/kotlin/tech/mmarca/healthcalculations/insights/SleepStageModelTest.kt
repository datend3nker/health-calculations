package tech.mmarca.healthcalculations.insights

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The Kotlin features and trees give what the Python that trained them gave, on a synthetic
 * night (`sleep-stage-parity.csv`, written by the training script with the trees): a gap in
 * the grid, missing pulses and a not-worn stretch inside the night included.
 */
class SleepStageModelTest {

    private val rows = requireNotNull(javaClass.getResourceAsStream("/sleep-stage-parity.csv")).bufferedReader().readLines()
    private val header = rows.first().split(',')
    private val cells = rows.drop(1).map { it.split(',') }

    private fun column(name: String): List<String> = header.indexOf(name).let { i -> cells.map { it[i] } }
    private fun floats(name: String) = column(name).map { it.toFloatOrNull() ?: Float.NaN }.toFloatArray()

    private val onset = 120
    private val end = 660
    private val known = column("known").subList(onset, end).map { it == "True" }.toBooleanArray()
    private val features = SleepStageFeatures.of(
        SleepStageFeatures.Input(
            movement = floats("movement"),
            heartRate = floats("bpm"),
            heartRateSd = floats("hrSd"),
            zAngleDelta = floats("zDelta"),
            zAngleMin = floats("zMin"),
            zAngleMax = floats("zMax"),
        ),
        onset,
        end,
        known,
    )

    @Test
    fun `the movement model gives Python's stages and scores`() = assertParity(withMotion = true, prefix = "motion")

    @Test
    fun `the heart rate model gives Python's stages and scores`() = assertParity(withMotion = false, prefix = "heart")

    private fun assertParity(withMotion: Boolean, prefix: String) {
        val stages = SleepStageModel.classify(features, known, withMotion)
        val expected = column(prefix).subList(onset, end)
        var compared = 0
        for (offset in known.indices) {
            if (!known[offset]) {
                assertThat(stages[offset]).isEqualTo(EstimatedStage.UNKNOWN)
                continue
            }
            val want = when (expected[offset]) {
                "D" -> EstimatedStage.DEEP
                "L" -> EstimatedStage.LIGHT
                "R" -> EstimatedStage.REM
                else -> EstimatedStage.AWAKE
            }
            assertThat(stages[offset]).isEqualTo(want)
            val raw = SleepStageModel.raw(features, offset, withMotion)
            for (c in 0 until 4) {
                assertThat(raw[c]).isWithin(1e-5).of(column("${prefix}_raw$c")[onset + offset].toDouble())
            }
            compared++
        }
        assertThat(compared).isEqualTo(known.count { it })
    }

    @Test
    fun `ranks are percentiles among the known rows, ties averaged`() {
        val ranks = SleepStageFeatures.rankWithin(doubleArrayOf(3.0, 1.0, 1.0, 9.0, Double.NaN), booleanArrayOf(true, true, true, false, true))
        assertThat(ranks.take(3)).containsExactly(1.0, 0.5, 0.5).inOrder()
        assertThat(ranks[3].isNaN()).isTrue()
        assertThat(ranks[4].isNaN()).isTrue()
    }

    @Test
    fun `interpolation fills between pulses and holds the ends`() {
        val out = SleepStageFeatures.interpolate(doubleArrayOf(Double.NaN, 60.0, Double.NaN, 64.0, Double.NaN))
        assertThat(out.toList()).containsExactly(60.0, 60.0, 62.0, 64.0, 64.0).inOrder()
    }
}

