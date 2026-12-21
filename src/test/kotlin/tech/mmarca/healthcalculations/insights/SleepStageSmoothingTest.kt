package tech.mmarca.healthcalculations.insights

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepStageSmoothingTest {
    @Test
    fun `smoothing is off, every minute stays as the trees gave it`() {
        val random = java.util.Random(3)
        val stages = Array(500) { listOf(light, deep, rem, awake, unknown, light)[random.nextInt(6)] }

        assertTrue(!SleepStageSmoothing.ENABLED)
        assertEquals(stages.toList(), SleepStageSmoothing.smooth(stages).toList())
        assertEquals(listOf(light to 15, awake to 1, light to 15), runs(SleepStageSmoothing.smooth(night(light to 15, awake to 1, light to 15))))
        assertEquals(listOf(light to 15, awake to 3, light to 15), runs(SleepStageSmoothing.smooth(night(light to 15, awake to 3, light to 15))))
    }

    private val light = EstimatedStage.LIGHT
    private val deep = EstimatedStage.DEEP
    private val rem = EstimatedStage.REM
    private val awake = EstimatedStage.AWAKE
    private val unknown = EstimatedStage.UNKNOWN

    private fun night(vararg parts: Pair<EstimatedStage, Int>): Array<EstimatedStage> =
        parts.flatMap { (stage, minutes) -> List(minutes) { stage } }.toTypedArray()

    private fun runs(stages: Array<EstimatedStage>): List<Pair<EstimatedStage, Int>> {
        val out = mutableListOf<Pair<EstimatedStage, Int>>()
        for (stage in stages) {
            if (out.isNotEmpty() && out.last().first == stage) out[out.size - 1] = stage to out.last().second + 1 else out += stage to 1
        }
        return out
    }

    @Test
    fun `a night of long stretches is left as it is`() {
        val stages = night(light to 30, deep to 25, light to 20, rem to 15, awake to 6, light to 30)

        assertEquals(runs(stages), runs(SleepStageSmoothing.smoothed(stages)))
    }

    @Test
    fun `a flickering stretch becomes one stage`() {
        // Light with single minutes of deep and awake in it, each minute decided alone by the trees.
        val stages = night(light to 10, deep to 1, light to 3, deep to 1, light to 2, awake to 1, light to 12)

        assertEquals(listOf(light to 30), runs(SleepStageSmoothing.smoothed(stages)))
    }

    @Test
    fun `no run is shorter than its stage's minimum afterwards`() {
        val random = java.util.Random(7)
        val stages = Array(600) { listOf(light, deep, rem, awake, light, light, deep)[random.nextInt(7)] }

        val smoothed = runs(SleepStageSmoothing.smoothed(stages))

        assertTrue("far fewer runs: ${smoothed.size} of ${runs(stages).size}", smoothed.size < runs(stages).size / 4)
        for ((position, run) in smoothed.withIndex()) {
            val minimum = when (run.first) {
                deep -> SleepStageSmoothing.MIN_DEEP_MINUTES
                rem -> SleepStageSmoothing.MIN_REM_MINUTES
                light -> SleepStageSmoothing.MIN_LIGHT_MINUTES
                else -> SleepStageSmoothing.MIN_AWAKE_MINUTES
            }
            // The first and the last run have one neighbour; a short one there still joined it.
            assertTrue("run $position of ${run.first} is ${run.second} minutes", run.second >= minimum)
        }
    }

    @Test
    fun `a minute with no stage stays and a run does not join across it`() {
        val stages = night(deep to 10, unknown to 5, rem to 2, unknown to 5, light to 10)

        val smoothed = SleepStageSmoothing.smoothed(stages)

        assertEquals(stages.indices.filter { stages[it] == unknown }, smoothed.indices.filter { smoothed[it] == unknown })
        // A run of two between gaps has no neighbour with a stage: it stays what it was.
        assertEquals(listOf(deep to 10, unknown to 5, rem to 2, unknown to 5, light to 10), runs(smoothed))
    }

    @Test
    fun `the same minutes always give the same night`() {
        val random = java.util.Random(3)
        val stages = Array(400) { listOf(light, deep, rem, awake)[random.nextInt(4)] }

        assertEquals(runs(SleepStageSmoothing.smoothed(stages)), runs(SleepStageSmoothing.smoothed(stages.copyOf())))
    }

    @Test
    fun `an awakening of under five minutes is joined, one of five stays`() {
        val short = night(light to 20, awake to 4, light to 20)
        val long = night(light to 20, awake to 5, light to 20)

        assertEquals(listOf(light to 44), runs(SleepStageSmoothing.smoothed(short)))
        assertEquals(listOf(light to 20, awake to 5, light to 20), runs(SleepStageSmoothing.smoothed(long)))
    }

    @Test
    fun `an empty night is empty`() {
        assertEquals(0, SleepStageSmoothing.smoothed(emptyArray()).size)
    }
}
