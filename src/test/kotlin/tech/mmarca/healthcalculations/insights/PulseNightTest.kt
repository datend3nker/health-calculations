package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.model.HeartRateSample

/** A tracker's recording: a pulse every 70 seconds, and the steps of every five minutes. */
class PulseNightTest {

    private val offset = ZoneOffset.ofHours(1)
    private val night = LocalDate.parse("2026-12-27")

    private fun at(local: String): Instant = LocalDateTime.parse(local).toInstant(offset)

    /** The pulse from [from] to [to], around [bpm]; asleep it falls and rises with the cycles of the night. */
    private fun pulse(from: String, to: String, bpm: Int, swing: Int = 2): List<HeartRateSample> =
        generateSequence(at(from)) { it.plusSeconds(70) }.takeWhile { it < at(to) }.mapIndexed { index, time ->
            HeartRateSample(time, bpm + Math.round(swing * sin(index / 12.0)) + index % 3 - 1, "tracker")
        }.toList()

    private fun walk(from: String, minutes: Long, steps: Long) = PulseNight.Walked(at(from), at(from) + Duration.ofMinutes(minutes), steps)

    /** A day about, an evening on the sofa from 20:30, in bed at 23:30 and up at 07:30. */
    private val day = pulse("2026-12-26T08:00", "2026-12-26T20:30", 76, swing = 8)
    private val sofa = pulse("2026-12-26T20:30", "2026-12-26T23:30", 66)
    private val asleep = pulse("2026-12-26T23:30", "2026-12-27T07:30", 52, swing = 4)
    private val morning = pulse("2026-12-27T07:30", "2026-12-27T10:00", 76, swing = 8)

    private fun used(from: String, to: String) = PhoneUse.Use(at(from), at(to))

    private fun estimate(
        pulses: List<HeartRateSample>,
        now: String,
        walked: List<PulseNight.Walked> = emptyList(),
        uses: List<PhoneUse.Use> = emptyList(),
    ) = PulseNight.estimate(pulses, walked, night, offset, at(now), uses = uses)

    private fun found(
        pulses: List<HeartRateSample>,
        now: String,
        walked: List<PulseNight.Walked> = emptyList(),
        uses: List<PhoneUse.Use> = emptyList(),
    ): PulseNight.Result.Found {
        val result = estimate(pulses, now, walked, uses)
        assertTrue("$result", result is PulseNight.Result.Found)
        return result as PulseNight.Result.Found
    }

    /**
     * In minutes. A window opens before its wearer sleeps, so the model calls its first minutes awake: a night
     * whose pulse drops at once, as here, begins too late for it.
     */
    private val fallingAsleep = 30L

    private fun assertNear(local: String, time: Instant, minutes: Long) =
        assertTrue("$time is not near $local", abs(Duration.between(at(local), time).toMinutes()) <= minutes)

    private fun assertNone(reason: PulseNight.Reason, result: PulseNight.Result) = assertEquals(PulseNight.Result.None(reason), result)

    @Test
    fun `the night is found, the evening on the sofa is not in it, and its lowest half hour is the resting heart rate`() {
        val result = found(day + sofa + asleep + morning, now = "2026-12-27T10:00")

        assertNear("2026-12-26T23:30", result.session.onset, fallingAsleep)
        assertNear("2026-12-27T07:30", result.session.end, 20)
        assertTrue("${result.restingHeartRate}", result.restingHeartRate in 47..51)
    }

    @Test
    fun `the night begins and ends asleep, and its stages fill it`() {
        val session = found(day + sofa + asleep + morning, now = "2026-12-27T10:00").session
        val sleeping = setOf(EstimatedStage.LIGHT, EstimatedStage.DEEP, EstimatedStage.REM)

        assertTrue(session.stages.first().stage in sleeping && session.stages.last().stage in sleeping)
        assertEquals(session.onset, session.stages.first().start)
        assertEquals(session.end, session.stages.last().end)
        session.stages.zipWithNext { one, next ->
            assertEquals(one.end, next.start)
            assertTrue(one.stage != next.stage)
        }
        assertEquals(Duration.between(session.onset, session.end).toMinutes().toInt(), session.sleepMinutes + session.awakeMinutes + session.unknownMinutes)
    }

    @Test
    fun `with a pulse in half its minutes only, the night is there all the same`() {
        val sparse = asleep.filterIndexed { index, _ -> index % 2 == 0 }

        assertNear("2026-12-27T07:30", found(day + sofa + sparse + morning, now = "2026-12-27T10:00").session.end, 20)
    }

    @Test
    fun `a night runs on until the wearer has been up a while, or has taken the tracker off`() {
        assertNone(PulseNight.Reason.RUNS_ON, estimate(day + sofa + asleep.filter { it.time < at("2026-12-27T06:00") }, now = "2026-12-27T06:00"))
        assertNone(PulseNight.Reason.RUNS_ON, estimate(day + sofa + asleep, now = "2026-12-27T07:50"))

        assertNear("2026-12-27T07:30", found(day + sofa + asleep, now = "2026-12-27T08:40").session.end, 20)
    }

    @Test
    fun `a wearer up with the phone and a pulse still low has slept, and the night stays over`() {
        val still = day + sofa + asleep + pulse("2026-12-27T07:30", "2026-12-27T09:30", 52, swing = 4)
        val uses = listOf(used("2026-12-27T07:37", "2026-12-27T07:39"), used("2026-12-27T07:40", "2026-12-27T08:00"), used("2026-12-27T08:11", "2026-12-27T08:27"))

        assertNone(PulseNight.Reason.RUNS_ON, estimate(still, now = "2026-12-27T08:30"))
        assertNone(PulseNight.Reason.RUNS_ON, estimate(still, now = "2026-12-27T08:10", uses = uses.take(2)))
        for (now in listOf("2026-12-27T08:30", "2026-12-27T09:00", "2026-12-27T09:30")) {
            assertNear("2026-12-27T07:37", found(still, now, uses = uses).session.end, 10)
        }
    }

    @Test
    fun `the phone in use in the night does not end it, and one in use all night is not the wearer's`() {
        val pulses = day + sofa + asleep + morning
        val alone = found(pulses, now = "2026-12-27T10:00").session

        val woken = found(pulses, now = "2026-12-27T10:00", uses = listOf(used("2026-12-27T03:00", "2026-12-27T03:25"))).session
        assertEquals(alone.onset to alone.end, woken.onset to woken.end)

        val anothers = (0..7).map { used("2026-12-27T0$it:00", "2026-12-27T0$it:50") }
        val beside = found(pulses, now = "2026-12-27T10:00", uses = anothers).session
        assertEquals(alone.onset to alone.end, beside.onset to beside.end)
    }

    @Test
    fun `a pulse the tracker was not sure of for some minutes does not break the night`() {
        val gaps = listOf("2026-12-27T01:10", "2026-12-27T03:00", "2026-12-27T05:40").map { at(it) }
        val broken = asleep.filter { beat -> gaps.none { beat.time >= it && beat.time < it.plusSeconds(480) } }

        val result = found(day + sofa + broken + morning, now = "2026-12-27T10:00")

        assertNear("2026-12-26T23:30", result.session.onset, fallingAsleep)
        assertNear("2026-12-27T07:30", result.session.end, 20)
    }

    @Test
    fun `an hour without a pulse is a gap in the night, not its end`() {
        val broken = asleep.filter { it.time < at("2026-12-27T02:30") || it.time >= at("2026-12-27T03:30") }

        val session = found(day + sofa + broken + morning, now = "2026-12-27T10:00").session

        assertNear("2026-12-26T23:30", session.onset, fallingAsleep)
        assertNear("2026-12-27T07:30", session.end, 20)
        assertTrue("${session.unknownMinutes}", session.unknownMinutes in 45..70)
    }

    @Test
    fun `steps in the night are minutes awake, with the few around them`() {
        val still = found(day + sofa + asleep + morning, now = "2026-12-27T10:00").session
        val up = found(day + sofa + asleep + morning, now = "2026-12-27T10:00", walked = listOf(walk("2026-12-27T03:00", 5, 60))).session

        val awakeAtThree = { night: EstimatedSleepSession -> night.stages.any { it.stage == EstimatedStage.AWAKE && it.start <= at("2026-12-27T03:02") && it.end > at("2026-12-27T03:02") } }
        assertTrue(!awakeAtThree(still) && awakeAtThree(up))
        assertTrue("${up.awakeMinutes}", up.awakeMinutes - still.awakeMinutes in 5..15)
        // The same steps over a long time out of reach say nothing of any one minute.
        val apart = found(day + sofa + asleep + morning, now = "2026-12-27T10:00", walked = listOf(walk("2026-12-27T01:00", 120, 60))).session
        assertEquals(still.awakeMinutes, apart.awakeMinutes)
    }

    @Test
    fun `a tracker on its charger all night gives no night, however still the evening or the morning was`() {
        assertNone(PulseNight.Reason.EVENING, estimate(day + pulse("2026-12-26T18:00", "2026-12-26T23:30", 62), now = "2026-12-27T10:00"))
        assertNone(PulseNight.Reason.NO_DROP, estimate(day + pulse("2026-12-27T08:00", "2026-12-27T13:30", 72), now = "2026-12-27T14:30"))
    }

    @Test
    fun `without the wearer's waking pulse nothing says the night's is low`() {
        assertNone(PulseNight.Reason.NO_WINDOW, estimate(asleep, now = "2026-12-27T09:00"))
        assertNone(PulseNight.Reason.NO_WAKING_LEVEL, estimate(pulse("2026-12-26T22:00", "2026-12-26T23:30", 66) + asleep, now = "2026-12-27T09:00"))
        // The first night recorded: the morning after it is enough.
        assertNear("2026-12-27T07:30", found(asleep + morning, now = "2026-12-27T10:00").session.end, 20)
    }

    @Test
    fun `no pulse is no night, and neither is one of another day`() {
        assertNone(PulseNight.Reason.NO_PULSE, estimate(emptyList(), now = "2026-12-27T10:00"))
        assertNone(PulseNight.Reason.NO_PULSE, estimate(day.filter { it.time < at("2026-12-26T18:00") }, now = "2026-12-27T10:00"))
        assertNone(PulseNight.Reason.NO_WINDOW, estimate(day + morning, now = "2026-12-27T10:00"))
    }
}
