package tech.mmarca.healthcalculations.model

import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.preferences.SleepWindow

/** Two apps writing sleep for one person: invented times shaped like a watch app and a phone health app. */
class SleepTwoSourceScenarioTest {

    private val samsung = "samsung"
    private val watch = "openwatch"
    private val day = Instant.parse("2026-12-01T00:00:00Z")

    private fun at(hhmm: String, plusDays: Long = 0): Instant {
        val (h, m) = hhmm.split(":").map { it.toLong() }
        return day.plus(Duration.ofDays(plusDays)).plus(Duration.ofMinutes(h * 60 + m))
    }

    /** A session from [from] on day 0 to [to] (on day 1 when it is not later than [from]). */
    private fun night(
        id: String,
        source: String,
        from: String,
        to: String,
        stages: List<Pair<Int, Pair<String, String>>> = emptyList(),
        fromDay: Long = 0,
    ): SleepData {
        val start = at(from, fromDay)
        var end = at(to, fromDay)
        if (!end.isAfter(start)) end = at(to, fromDay + 1)
        return SleepData(
            id = id, startTime = start, endTime = end, durationMs = Duration.between(start, end).toMillis(), source = source,
            stages = stages.map { (type, span) ->
                val s = at(span.first, fromDay).let { if (it.isBefore(start)) at(span.first, fromDay + 1) else it }
                var e = at(span.second, fromDay).let { if (it.isBefore(start)) at(span.second, fromDay + 1) else it }
                if (!e.isAfter(s)) e = e.plus(Duration.ofDays(1))
                SleepStage(s, e, type)
            },
            startZoneOffset = ZoneOffset.UTC, endZoneOffset = ZoneOffset.UTC,
        )
    }

    private val light = SleepStage.STAGE_LIGHT
    private val deep = SleepStage.STAGE_DEEP
    private val rem = SleepStage.STAGE_REM
    private val awake = SleepStage.STAGE_AWAKE
    private val out = SleepStage.STAGE_OUT_OF_BED

    private fun samsungNight() = listOf(
        night("s1", samsung, "23:21", "04:01", listOf(light to ("23:21" to "01:00"), deep to ("01:00" to "02:00"), rem to ("02:00" to "04:01"))),
        night("s2", samsung, "06:51", "07:26", listOf(light to ("06:51" to "07:26")), fromDay = 1),
    )

    private fun watchNight() = night(
        "w1", watch, "23:36", "07:30",
        listOf(light to ("23:36" to "01:30"), deep to ("01:30" to "02:30"), rem to ("02:30" to "04:00"), light to ("04:00" to "07:30")),
    )

    @Test
    fun `a continuous night gives way neither order nor re-merging changes the result`() {
        val input = samsungNight() + watchNight()
        val once = mergeSleepSessions(input)
        assertEquals(listOf("w1"), once.map { it.id })
        assertEquals(once.map { it.id }, mergeSleepSessions(input.reversed()).map { it.id })
        assertEquals(once.map { it.id }, mergeSleepSessions(once).map { it.id })
    }

    @Test
    fun `the daily summary of two sources for one night counts the night once`() {
        val sessions = mergeSleepSessions(samsungNight() + watchNight())
        val summary = dailySleepSummary(sessions, java.time.LocalDate.parse("2026-12-02"), SleepWindow.Default, java.time.ZoneOffset.UTC)!!
        assertEquals(watch, summary.source)
        assertEquals(Duration.ofMinutes(7 * 60 + 54).toMillis(), summary.durationMs)
        assertEquals(Duration.ofMinutes(7 * 60 + 54).toMillis(), sleepDurationMsFromStages(summary.stages, summary.durationMs))
    }

    @Test
    fun `partly overlapping sessions of two sources count their union once, never the sum`() {
        val a = night("s", samsung, "23:00", "03:00", listOf(deep to ("23:00" to "03:00")))
        val b = night("w", watch, "01:00", "07:00", listOf(light to ("01:00" to "07:00")), fromDay = 1)
        val merged = mergeSleepSessions(listOf(a, b))
        assertEquals(2, merged.size) // half of the shorter overlaps: both are kept
        val union = sleepSessionsUnionMs(merged)
        assertEquals(Duration.ofHours(8).toMillis(), union)
        val summary = dailySleepSummary(merged, java.time.LocalDate.parse("2026-12-02"), SleepWindow.Default, ZoneOffset.UTC)!!
        assertEquals(union, summary.durationMs)
        assertTrue(sleepDurationMsFromStages(summary.stages, summary.durationMs) <= union)
        assertTrue(summary.stages.totalStageMs() <= union)
    }

    @Test
    fun `a session of only out of bed stages does not outrank a hypnogram by stage count`() {
        val outOfBed = night(
            "s", samsung, "23:00", "07:00",
            List(6) { i -> out to ("%02d:00".format(23 + i).let { if (23 + i >= 24) "%02d:00".format(23 + i - 24) else it } to "%02d:30".format((23 + i) % 24)) },
        )
        val hypnogram = night("w", watch, "23:10", "07:00", listOf(light to ("23:10" to "03:00"), deep to ("03:00" to "04:00"), rem to ("04:00" to "07:00")))
        assertEquals("w", mergeSleepSessions(listOf(outOfBed, hypnogram)).single().id)
        assertEquals("w", mergeSleepSessions(listOf(hypnogram, outOfBed)).single().id)
    }

    @Test
    fun `a nap of one source and a nap of both sources`() {
        val napWatch = night("nw", watch, "14:00", "14:40", listOf(light to ("14:00" to "14:40")), fromDay = 1)
        assertEquals(listOf("nw"), mergeSleepSessions(listOf(napWatch)).map { it.id })
        val napSamsung = night("ns", samsung, "14:05", "14:38", fromDay = 1)
        val both = mergeSleepSessions(listOf(napWatch, napSamsung))
        assertEquals(listOf("nw"), both.map { it.id }) // the span is similar, the hypnogram wins
    }

    @Test
    fun `an estimate replaced by a later write of the same night leaves one session`() {
        // The estimate written before the night was over, then the whole night under the same source.
        val early = night("est", watch, "23:36", "05:00", listOf(light to ("23:36" to "05:00")))
        val full = night("est", watch, "23:36", "07:30", listOf(light to ("23:36" to "07:30")))
        // The same record id is one record in Health Connect (an upsert): only the later write is read back.
        assertEquals(full.endTime, mergeSleepSessions(listOf(full)).single().endTime)
        // With the early estimate under another id, still one night, and the other source's does not add one.
        val earlyOther = early.copy(id = "est-early")
        val merged = mergeSleepSessions(listOf(earlyOther, full.copy(id = "est-full"), samsungNight()[0]))
        assertEquals(1, merged.size)
        assertEquals(full.endTime, merged.single().endTime)
    }

    @Test
    fun `random mixes give the same sessions in any order and when merged again`() {
        val rnd = Random(7)
        repeat(1500) { n ->
            val list = List(rnd.nextInt(2, 6)) { i ->
                val s = rnd.nextInt(0, 600)
                val len = rnd.nextInt(20, 500)
                val src = listOf(samsung, watch, "third")[rnd.nextInt(if (n % 2 == 0) 2 else 3)]
                val start = day.plus(Duration.ofMinutes(s.toLong()))
                val end = start.plus(Duration.ofMinutes(len.toLong()))
                SleepData(
                    id = "$src$i", startTime = start, endTime = end, durationMs = len * 60_000L, source = src,
                    stages = if (rnd.nextBoolean()) listOf(SleepStage(start, end, light)) else emptyList(),
                )
            }
            fun key(l: List<SleepData>) = l.map { it.startTime to it.endTime }
            val a = mergeSleepSessions(list)
            assertEquals("order, case $n", key(a), key(mergeSleepSessions(list.shuffled(rnd))))
            assertEquals("again, case $n", key(a), key(mergeSleepSessions(a)))
        }
    }
}
