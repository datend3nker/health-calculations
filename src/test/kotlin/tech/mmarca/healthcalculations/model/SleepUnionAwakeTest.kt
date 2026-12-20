package tech.mmarca.healthcalculations.model

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Test

/** A night's duration leaves out the time a source recorded as awake, and counts shared time once. */
class SleepUnionAwakeTest {

    private val zone = ZoneOffset.UTC
    private val date = LocalDate.of(2026, 7, 15)

    private fun t(day: Int, hour: Int, minute: Int): Instant =
        LocalDateTime.of(2026, 7, day, hour, minute).atZone(zone).toInstant()

    private fun stage(from: Instant, to: Instant, type: Int) = SleepStage(from, to, type)

    private fun session(
        id: String,
        source: String,
        start: Instant,
        end: Instant,
        stages: List<SleepStage> = emptyList(),
    ) = SleepData(
        id = id,
        startTime = start,
        endTime = end,
        durationMs = Duration.between(start, end).toMillis(),
        source = source,
        stages = stages,
    )

    private fun hm(hours: Long, minutes: Long) = Duration.ofHours(hours).plusMinutes(minutes).toMillis()

    // One session 23:36-07:30 with an awake stretch 04:01-06:51.
    private fun watchNight() = session(
        "watch", "watch", t(14, 23, 36), t(15, 7, 30),
        listOf(
            stage(t(14, 23, 36), t(15, 4, 1), SleepStage.STAGE_LIGHT),
            stage(t(15, 4, 1), t(15, 6, 51), SleepStage.STAGE_AWAKE),
            stage(t(15, 6, 51), t(15, 7, 30), SleepStage.STAGE_LIGHT),
        ),
    )

    private fun phoneNight() = listOf(
        session(
            "phone-a", "phone", t(14, 23, 21), t(15, 4, 1),
            listOf(stage(t(14, 23, 21), t(15, 4, 1), SleepStage.STAGE_LIGHT)),
        ),
        session(
            "phone-b", "phone", t(15, 6, 51), t(15, 7, 26),
            listOf(stage(t(15, 6, 51), t(15, 7, 26), SleepStage.STAGE_LIGHT)),
        ),
    )

    @Test fun `a single session with an awake stretch leaves the stretch out`() {
        assertEquals(hm(4, 25) + hm(0, 39), sleepSessionsUnionMs(listOf(watchNight())))
        assertEquals(
            hm(5, 4),
            dailySleepSummary(listOf(watchNight()), date, zone = zone)!!.durationMs,
        )
    }

    @Test fun `out of bed and awake in bed stages are not slept either`() {
        val night = session(
            "n", "watch", t(14, 23, 0), t(15, 5, 0),
            listOf(
                stage(t(14, 23, 0), t(15, 1, 0), SleepStage.STAGE_DEEP),
                stage(t(15, 1, 0), t(15, 2, 0), SleepStage.STAGE_OUT_OF_BED),
                stage(t(15, 2, 0), t(15, 3, 0), SleepStage.STAGE_AWAKE_IN_BED),
                stage(t(15, 3, 0), t(15, 5, 0), SleepStage.STAGE_REM),
            ),
        )
        assertEquals(hm(4, 0), sleepSessionsUnionMs(listOf(night)))
    }

    @Test fun `two phone sessions around the wake gap do not count the gap`() {
        assertEquals(hm(4, 40) + hm(0, 35), sleepSessionsUnionMs(phoneNight()))
    }

    @Test fun `phone sessions plus the watch session count shared time once and not the gap`() {
        val all = phoneNight() + watchNight()
        // 23:21-04:01 and 06:51-07:30, nothing in between.
        assertEquals(hm(4, 40) + hm(0, 39), sleepSessionsUnionMs(all))
        assertEquals(hm(5, 19), dailySleepSummary(all, date, zone = zone)!!.durationMs)
    }

    @Test fun `overlapping staged sessions of two sources count once`() {
        val a = session(
            "a", "x", t(15, 1, 0), t(15, 5, 0),
            listOf(stage(t(15, 1, 0), t(15, 5, 0), SleepStage.STAGE_LIGHT)),
        )
        val b = session(
            "b", "y", t(15, 2, 0), t(15, 6, 0),
            listOf(stage(t(15, 2, 0), t(15, 6, 0), SleepStage.STAGE_DEEP)),
        )
        assertEquals(hm(5, 0), sleepSessionsUnionMs(listOf(a, b)))
    }

    @Test fun `an unstaged session keeps its whole span`() {
        val plain = session("p", "x", t(15, 1, 0), t(15, 6, 30))
        assertEquals(hm(5, 30), sleepSessionsUnionMs(listOf(plain)))
        assertEquals(hm(5, 30), dailySleepSummary(listOf(plain), date, zone = zone)!!.durationMs)
    }

    @Test fun `a session whose stages hold no sleep keeps its whole span`() {
        val onlyAwake = session(
            "w", "x", t(15, 1, 0), t(15, 2, 0),
            listOf(stage(t(15, 1, 0), t(15, 2, 0), SleepStage.STAGE_AWAKE)),
        )
        assertEquals(hm(1, 0), sleepSessionsUnionMs(listOf(onlyAwake)))
    }

    @Test fun `a merged same-source session with a gap and no stages still spans both parts`() {
        val parts = listOf(
            session("a", "x", t(15, 1, 0), t(15, 3, 0)),
            session("b", "x", t(15, 4, 0), t(15, 5, 0)),
        )
        assertEquals(hm(3, 0), sleepSessionsUnionMs(parts))
    }

    @Test fun `a short wake in one session stays one session and only leaves the duration`() {
        val night = session(
            "n", "watch", t(14, 23, 0), t(15, 6, 0),
            listOf(
                stage(t(14, 23, 0), t(15, 2, 0), SleepStage.STAGE_LIGHT),
                stage(t(15, 2, 0), t(15, 2, 10), SleepStage.STAGE_AWAKE),
                stage(t(15, 2, 10), t(15, 6, 0), SleepStage.STAGE_DEEP),
            ),
        )
        assertEquals(1, mergeSleepSessions(listOf(night)).size)
        assertEquals(1, splitNightAndNaps(listOf(night)).night.size)
        assertEquals(0, splitNightAndNaps(listOf(night)).naps.size)
        assertEquals(hm(6, 50), sleepSessionsUnionMs(listOf(night)))
        assertEquals(hm(6, 50), dailySleepSummary(listOf(night), date, zone = zone)!!.durationMs)
    }

    @Test fun `a short wake between two same-source segments still merges into one session`() {
        val a = session(
            "a", "watch", t(14, 23, 0), t(15, 2, 0),
            listOf(stage(t(14, 23, 0), t(15, 2, 0), SleepStage.STAGE_LIGHT)),
        )
        val b = session(
            "b", "watch", t(15, 2, 10), t(15, 6, 0),
            listOf(stage(t(15, 2, 10), t(15, 6, 0), SleepStage.STAGE_DEEP)),
        )
        val merged = mergeSleepSessions(listOf(a, b))
        assertEquals(1, merged.size)
        assertEquals(hm(6, 50), merged.single().durationMs)
        assertEquals(0, splitNightAndNaps(listOf(a, b)).naps.size)
    }

    @Test fun `merging an unstaged part with a staged one keeps both in the night`() {
        val a = session("a", "x", t(15, 0, 0), t(15, 4, 0))
        val b = session(
            "b", "x", t(15, 4, 0), t(15, 8, 0),
            listOf(stage(t(15, 4, 0), t(15, 8, 0), SleepStage.STAGE_LIGHT)),
        )
        val merged = mergeSleepSessions(listOf(a, b)).single()
        assertEquals(hm(8, 0), merged.durationMs)
        assertEquals(hm(8, 0), sleepSessionsUnionMs(listOf(merged)))
        assertEquals(hm(8, 0), dailySleepSummary(listOf(merged), date, zone = zone)!!.durationMs)
        assertEquals(hm(8, 0), dailySleepSummary(listOf(a, b), date, zone = zone)!!.durationMs)
    }
}
