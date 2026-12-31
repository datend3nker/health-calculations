package tech.mmarca.healthcalculations.insights

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PhoneUseTest {

    private val start = Instant.parse("2026-01-10T23:00:00Z")

    private fun at(minute: Int, second: Int = 0) = start.plusSeconds(minute * 60L + second)

    private fun use(from: Int, to: Int) = PhoneUse.Use(at(from), at(to))

    /** Stages one after the other, each so many minutes long. */
    private fun night(vararg stages: Pair<EstimatedStage, Int>): EstimatedSleepSession {
        var minute = 0
        val spans = stages.map { (stage, length) -> EstimatedStageSpan(at(minute), at(minute + length), stage).also { minute += length } }
        fun of(vararg counted: EstimatedStage) = stages.filter { it.first in counted }.sumOf { it.second }
        return EstimatedSleepSession(
            onset = start, end = at(minute), inProgress = false, stages = spans,
            sleepMinutes = of(EstimatedStage.LIGHT, EstimatedStage.DEEP, EstimatedStage.REM),
            awakeMinutes = of(EstimatedStage.AWAKE), unknownMinutes = of(EstimatedStage.UNKNOWN),
            deepThreshold = 0.6f, remThreshold = 0.6f,
        )
    }

    private val plain = night(EstimatedStage.LIGHT to 100, EstimatedStage.DEEP to 100, EstimatedStage.REM to 200)

    @Test
    fun `a night without a use stays as it was`() {
        assertSame(plain, PhoneUse.applied(plain, emptyList()))
        assertSame(plain, PhoneUse.applied(plain, listOf(use(-60, -5), use(400, 420), use(50, 50))))
    }

    @Test
    fun `a use in the middle of the night is time awake`() {
        val found = PhoneUse.applied(plain, listOf(PhoneUse.Use(at(150, 20), at(154, 10))))
        assertEquals(
            listOf(
                EstimatedStageSpan(at(0), at(100), EstimatedStage.LIGHT),
                EstimatedStageSpan(at(100), at(150), EstimatedStage.DEEP),
                EstimatedStageSpan(at(150), at(155), EstimatedStage.AWAKE),
                EstimatedStageSpan(at(155), at(200), EstimatedStage.DEEP),
                EstimatedStageSpan(at(200), at(400), EstimatedStage.REM),
            ),
            found.stages,
        )
        assertEquals(395, found.sleepMinutes)
        assertEquals(5, found.awakeMinutes)
        assertEquals(plain.onset to plain.end, found.onset to found.end)
    }

    @Test
    fun `the night begins after the last of the uses that follow close on its beginning`() {
        val found = PhoneUse.applied(plain, listOf(use(5, 10), use(35, 40), use(90, 92)))
        assertEquals(at(40), found.onset)
        assertEquals(at(40), found.stages.first().start)
        assertEquals(360 - 2, found.sleepMinutes)
        assertEquals(2, found.awakeMinutes)
    }

    @Test
    fun `a use under way when the night began moves its beginning`() {
        assertEquals(at(7), PhoneUse.applied(plain, listOf(use(-10, 7))).onset)
    }

    @Test
    fun `the night ends where the phone was picked up shortly before its end`() {
        val found = PhoneUse.applied(plain, listOf(use(355, 357), use(380, 390)))
        assertEquals(at(355), found.end)
        assertEquals(at(355), found.stages.last().end)
        assertEquals(355, found.sleepMinutes)
        assertEquals(0, found.awakeMinutes)
    }

    @Test
    fun `the night does not begin or end awake`() {
        val night = night(EstimatedStage.LIGHT to 20, EstimatedStage.AWAKE to 10, EstimatedStage.LIGHT to 300, EstimatedStage.UNKNOWN to 10, EstimatedStage.REM to 20)
        val found = PhoneUse.applied(night, listOf(use(18, 20), use(340, 345)))
        assertEquals(at(30), found.onset)
        assertEquals(at(330), found.end)
        assertEquals(300, found.sleepMinutes)
    }

    @Test
    fun `time awake at an edge no use came near is left alone`() {
        val night = night(EstimatedStage.AWAKE to 20, EstimatedStage.LIGHT to 300, EstimatedStage.AWAKE to 10)
        val found = PhoneUse.applied(night, listOf(use(150, 155)))
        assertEquals(night.onset to night.end, found.onset to found.end)
        assertEquals(35, found.awakeMinutes)
        assertEquals(295, found.sleepMinutes)
    }

    @Test
    fun `only the beginning of a very long use counts`() {
        val found = PhoneUse.applied(plain, listOf(use(120, 300)))
        assertEquals(30, found.awakeMinutes)
        assertEquals(370, found.sleepMinutes)
    }

    @Test
    fun `minutes without a watch on the wrist stay unknown`() {
        val found = PhoneUse.applied(night(EstimatedStage.LIGHT to 100, EstimatedStage.UNKNOWN to 60, EstimatedStage.LIGHT to 100), listOf(use(95, 110)))
        assertEquals(60, found.unknownMinutes)
        assertEquals(5, found.awakeMinutes)
    }

    @Test
    fun `a phone in use through most of the night is someone else's`() {
        val uses = (0 until 400 step 20).map { use(it, it + 5) }
        assertSame(plain, PhoneUse.applied(plain, uses))
    }

    @Test
    fun `uses that overlap count once`() {
        val found = PhoneUse.applied(plain, listOf(use(150, 160), use(155, 165), use(152, 154)))
        assertEquals(15, found.awakeMinutes)
        assertEquals(385, found.sleepMinutes)
    }
}
