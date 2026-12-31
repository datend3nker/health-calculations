package tech.mmarca.healthcalculations.insights

import com.google.common.truth.Truth.assertThat
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Test
import tech.mmarca.healthcalculations.model.ExerciseSegment
import tech.mmarca.healthcalculations.signal.MovementRhythm

class SwimAnalysisTest {

    private val hz = MovementRhythm.HZ

    /**
     * A swim as a wrist sees it: lengths of [lengthSeconds] with a stroke every [period] seconds,
     * gravity along [gravity], separated by [glideSeconds] of a still wrist at the wall.
     */
    private fun swim(
        lengths: Int,
        gravity: Triple<Double, Double, Double>,
        amplitude: Double = 0.8,
        period: Double = 2.0,
        lengthSeconds: Int = 30,
        glideSeconds: Int = 5,
    ): Triple<DoubleArray, DoubleArray, DoubleArray> {
        val random = Random(7)
        val x = ArrayList<Double>(); val y = ArrayList<Double>(); val z = ArrayList<Double>()
        repeat(lengths) { l ->
            if (l > 0) repeat(glideSeconds * hz) { x += gravity.first; y += gravity.second; z += gravity.third }
            repeat(lengthSeconds * hz) { i ->
                val swing = 1.0 + amplitude * sin(2 * PI * i / (period * hz)) + 0.02 * random.nextDouble(-1.0, 1.0)
                x += gravity.first * swing; y += gravity.second * swing; z += gravity.third * swing
            }
        }
        return Triple(x.toDoubleArray(), y.toDoubleArray(), z.toDoubleArray())
    }

    private fun analyse(axes: Triple<DoubleArray, DoubleArray, DoubleArray>, pool: Double? = null) =
        SwimAnalysis.analyse(axes.first, axes.second, axes.third, pool)

    @Test
    fun `each stretch of strokes between still glides is a length, with its strokes and rate`() {
        val summary = analyse(swim(4, Triple(-0.9, 0.1, 0.4)), pool = 25.0)
        assertThat(summary.lengths).hasSize(4)
        assertThat(summary.distanceMeters).isEqualTo(100.0)
        val first = summary.lengths.first()
        assertThat(first.strokeRate!!).isWithin(1.0).of(30.0)
        assertThat(first.strokes).isIn(14..16)
        assertThat(summary.mainStyle).isEqualTo(SwimStyle.FREESTYLE)
    }

    @Test
    fun `the forearm's gravity tells breaststroke and backstroke, on either wrist`() {
        assertThat(analyse(swim(2, Triple(-0.25, -0.5, 0.8), amplitude = 0.6)).mainStyle).isEqualTo(SwimStyle.BREASTSTROKE)
        assertThat(analyse(swim(2, Triple(-0.3, -0.9, -0.1))).mainStyle).isEqualTo(SwimStyle.BACKSTROKE)
        assertThat(analyse(swim(2, Triple(0.3, 0.9, -0.1))).mainStyle).isEqualTo(SwimStyle.BACKSTROKE)
    }

    @Test
    fun `the hardest stroke along the forearm is butterfly`() {
        assertThat(analyse(swim(2, Triple(-0.9, 0.1, 0.3), amplitude = 1.6, period = 1.8)).mainStyle).isEqualTo(SwimStyle.BUTTERFLY)
    }

    @Test
    fun `quieter strokes are lengths where the wrist is held as in a breaststroke, and not otherwise`() {
        val breaststroke = analyse(swim(3, Triple(-0.3, -0.3, 0.9), amplitude = 0.36))
        assertThat(breaststroke.lengths).hasSize(3)
        assertThat(breaststroke.mainStyle).isEqualTo(SwimStyle.BREASTSTROKE)

        assertThat(analyse(swim(3, Triple(-0.9, 0.1, 0.4), amplitude = 0.36)).lengths).isEmpty()
    }

    @Test
    fun `a length swum harder and then quieter, with no glide between, is one`() {
        val held = Triple(-0.3, -0.3, 0.9)
        val hard = swim(1, held, amplitude = 0.6, lengthSeconds = 20)
        val quiet = swim(1, held, amplitude = 0.36, lengthSeconds = 24)
        val still = swim(1, held, amplitude = 0.0, lengthSeconds = 5)
        fun joined(vararg parts: Triple<DoubleArray, DoubleArray, DoubleArray>) = analyse(
            Triple(
                parts.fold(DoubleArray(0)) { all, part -> all + part.first },
                parts.fold(DoubleArray(0)) { all, part -> all + part.second },
                parts.fold(DoubleArray(0)) { all, part -> all + part.third },
            ),
        ).lengths

        assertThat(joined(hard, quiet)).hasSize(1)
        assertThat(joined(quiet, hard)).hasSize(1)
        assertThat(joined(hard, still, quiet)).hasSize(2)
        assertThat(joined(quiet, still, hard)).hasSize(2)
    }

    @Test
    fun `a short burst is no length, and no swim gives no distance`() {
        val summary = analyse(swim(1, Triple(-0.9, 0.1, 0.4), lengthSeconds = 8))
        assertThat(summary.lengths).isEmpty()
        assertThat(summary.mainStyle).isNull()
        assertThat(summary.meanSwolf).isNull()
        assertThat(summary.distanceMeters).isNull()
    }

    @Test
    fun `a pool length with no length swum gives no distance, not zero`() {
        assertThat(analyse(swim(1, Triple(-0.9, 0.1, 0.4), lengthSeconds = 8), pool = 25.0).distanceMeters).isNull()
    }

    @Test
    fun `a slow stroke is counted at its own period`() {
        // 2.6 s a stroke over 30 s: 11 strokes, not the 125 a 0.24 s lag would give.
        val first = analyse(swim(2, Triple(-0.9, 0.1, 0.4), period = 2.6)).lengths.first()
        assertThat(first.strokes).isIn(10..13)
    }

    @Test
    fun `a length without a stroke count has no rate and no swolf, and the totals leave it out`() {
        val lengths = listOf(SwimLength(0.0, 30.0, SwimStyle.FREESTYLE, 16), SwimLength(35.0, 65.0, SwimStyle.FREESTYLE, null))
        val summary = SwimSummary.of(lengths, 25.0)

        assertThat(lengths[1].strokeRate).isNull()
        assertThat(lengths[1].swolf).isNull()
        assertThat(summary.strokes).isEqualTo(16)
        assertThat(summary.meanSwolf).isWithin(1e-9).of(46.0)
        assertThat(summary.distanceMeters).isEqualTo(50.0)
        assertThat(SwimSummary.of(listOf(lengths[1])).strokes).isNull()
    }

    @Test
    fun `lengths sent elsewhere give the same totals, the main style by time`() {
        val lengths = listOf(
            SwimLength(0.0, 30.0, SwimStyle.FREESTYLE, 16),
            SwimLength(35.0, 65.0, SwimStyle.FREESTYLE, 18),
            SwimLength(70.0, 140.0, SwimStyle.BREASTSTROKE, 12),
        )
        val summary = SwimSummary.of(lengths, 25.0)

        assertThat(summary.strokes).isEqualTo(46)
        assertThat(summary.distanceMeters).isEqualTo(75.0)
        assertThat(summary.mainStyle).isEqualTo(SwimStyle.BREASTSTROKE)
        assertThat(summary.meanSwolf).isWithin(1e-9).of((46.0 + 48.0 + 82.0) / 3)
        assertThat(lengths.first().strokeRate!!).isWithin(1e-9).of(32.0)
    }

    @Test
    fun `a style comes back from its Health Connect segment, and no other segment is one`() {
        for (style in SwimStyle.entries) assertThat(SwimStyle.ofSegmentType(style.segmentType)).isEqualTo(style)
        assertThat(SwimStyle.ofSegmentType(ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE)).isNull()
    }
}
