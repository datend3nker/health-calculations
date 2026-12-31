package tech.mmarca.healthcalculations.insights

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Holds the Kotlin to what the training computed: `night-stage-parity.csv` is a made-up night it scored. */
class NightStageModelTest {

    private val lines = checkNotNull(javaClass.getResource("/night-stage-parity.csv")).readText().lines().filter { it.isNotEmpty() }.map { it.split(',') }
    private val header = lines.first()
    private val rows = lines.drop(1)
    private val pulse = floats("bpm")
    private val movement = floats("movement")
    private val onset = column("both stage").indexOfFirst { it.isNotEmpty() }
    private val end = column("both stage").indexOfLast { it.isNotEmpty() } + 1

    private fun column(name: String) = header.indexOf(name).let { at -> rows.map { it[at] } }
    private fun floats(name: String) = column(name).map { it.toFloatOrNull() ?: Float.NaN }.toFloatArray()

    @Test
    fun `the networks give what they gave in training, from a pulse and movement`() = assertParity("both", movement)

    @Test
    fun `and from a pulse alone`() = assertParity("pulse", null)

    private fun assertParity(of: String, given: FloatArray?) {
        val probabilities = checkNotNull(NightStageModel.probabilities(pulse, given, onset, end))
        for ((c, name) in listOf("deep", "light", "rem", "awake").withIndex()) {
            val wanted = column("$of $name")
            for ((row, said) in probabilities.withIndex()) assertEquals("minute $row, $name", wanted[onset + row].toDouble(), said[c], 1e-3)
        }
        val letters = mapOf("D" to EstimatedStage.DEEP, "L" to EstimatedStage.LIGHT, "R" to EstimatedStage.REM, "W" to EstimatedStage.AWAKE)
        assertEquals(column("$of stage").subList(onset, end).map { letters.getValue(it) }, NightStageModel.stages(pulse, given, onset, end))
    }

    @Test
    fun `neither beats per minute nor the unit of the movement matter, only where they stand in the night`() {
        val quicker = FloatArray(pulse.size) { pulse[it] + 20f }
        val tenfold = FloatArray(movement.size) { movement[it] * 10f }

        assertEquals(NightStageModel.stages(pulse, movement, onset, end), NightStageModel.stages(quicker, tenfold, onset, end))
    }

    @Test
    fun `the movement has its say`() {
        assertNotEquals(NightStageModel.stages(pulse, null, onset, end), NightStageModel.stages(pulse, movement, onset, end))
    }

    @Test
    fun `a night without a single movement is one whose movement is not known`() {
        assertEquals(NightStageModel.stages(pulse, null, onset, end), NightStageModel.stages(pulse, FloatArray(pulse.size), onset, end))
    }

    @Test
    fun `without a pulse there are no stages`() {
        assertNull(NightStageModel.stages(FloatArray(300) { Float.NaN }, FloatArray(300), 0, 300))
    }
}
