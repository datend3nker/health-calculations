package tech.mmarca.healthcalculations.insights

import com.google.common.truth.Truth.assertThat
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Test
import tech.mmarca.healthcalculations.model.ExerciseSessionRecord
import tech.mmarca.healthcalculations.signal.MovementRhythm

class MachineAnalysisTest {

    private val hz = MovementRhythm.HZ

    /**
     * [seconds] of a wrist on a machine, gravity along z: a repeat every [period] seconds, and with
     * [every2nd] a second harmonic, so every other half period looks a little different.
     */
    private fun wrist(seconds: Int, period: Double, amplitude: Double = 0.2, every2nd: Double = 0.0): Triple<DoubleArray, DoubleArray, DoubleArray> {
        val random = Random(3)
        val n = seconds * hz
        val z = DoubleArray(n) {
            val t = it.toDouble() / hz
            1.0 + amplitude * sin(2 * PI * t / (period / 2)) + every2nd * sin(2 * PI * t / period) + 0.01 * random.nextDouble(-1.0, 1.0)
        }
        return Triple(DoubleArray(n), DoubleArray(n), z)
    }

    private fun still(seconds: Int) = Triple(DoubleArray(seconds * hz), DoubleArray(seconds * hz), DoubleArray(seconds * hz) { 1.0 })

    private operator fun Triple<DoubleArray, DoubleArray, DoubleArray>.plus(other: Triple<DoubleArray, DoubleArray, DoubleArray>) =
        Triple(first + other.first, second + other.second, third + other.third)

    private fun analyse(axes: Triple<DoubleArray, DoubleArray, DoubleArray>, machine: CardioMachine) =
        MachineAnalysis.analyse(axes.first, axes.second, axes.third, machine)

    private fun rowing(seconds: Int, period: Double): Triple<DoubleArray, DoubleArray, DoubleArray> {
        // A stroke as a wrist sees it: the pull's surge, then the slow slide back.
        val n = seconds * hz
        val z = DoubleArray(n) {
            val phase = (it.toDouble() / hz % period) / period
            1.0 + if (phase < 0.35) 0.3 * sin(PI * phase / 0.35) else -0.08 * sin(PI * (phase - 0.35) / 0.65)
        }
        return Triple(DoubleArray(n), DoubleArray(n), z)
    }

    @Test
    fun `a rowing machine counts a stroke every period, a slow one too`() {
        val summary = analyse(rowing(300, 2.5), CardioMachine.ROWING_MACHINE)
        assertThat(summary.meanRate!!).isWithin(0.5).of(24.0)
        assertThat(summary.count).isIn(118..122)

        assertThat(analyse(rowing(120, 4.0), CardioMachine.ROWING_MACHINE).meanRate!!).isWithin(0.5).of(15.0)
    }

    @Test
    fun `an elliptical's handles go round once a stride, which is two steps`() {
        val summary = analyse(wrist(120, 1.2, amplitude = 0.0, every2nd = 0.2), CardioMachine.ELLIPTICAL)
        assertThat(summary.meanRate!!).isWithin(1.0).of(100.0)
    }

    @Test
    fun `a stepper's rail counts every step, though it repeats only every second one`() {
        val summary = analyse(wrist(120, 1.5, amplitude = 0.1, every2nd = 0.03), CardioMachine.STAIR_CLIMBING_MACHINE)
        assertThat(summary.meanRate!!).isWithin(1.0).of(80.0)
    }

    @Test
    fun `a still minute counts nothing, and its time is no moving time`() {
        val summary = analyse(rowing(60, 2.5) + still(60) + rowing(60, 2.5), CardioMachine.ROWING_MACHINE)
        assertThat(summary.minutes.map { it.startSeconds }).containsExactly(0.0, 120.0)
        assertThat(summary.meanRate!!).isWithin(0.5).of(24.0)
        assertThat(analyse(still(120), CardioMachine.ELLIPTICAL).meanRate).isNull()
    }

    @Test
    fun `a short last minute is read from the recording's last window`() {
        val summary = analyse(rowing(70, 2.5), CardioMachine.ROWING_MACHINE)
        assertThat(summary.minutes).hasSize(2)
        assertThat(summary.minutes.last().rate).isWithin(0.5).of(24.0)
        assertThat(summary.minutes.last().count).isEqualTo(4)
    }

    @Test
    fun `a machine comes from its Health Connect exercise, nothing else does`() {
        for (machine in CardioMachine.entries) assertThat(CardioMachine.ofExerciseType(machine.exerciseType)).isEqualTo(machine)
        assertThat(CardioMachine.ofExerciseType(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING)).isNull()
    }
}
