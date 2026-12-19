package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.model.WearSleepMinute

class WearNapsTest {

    private val offset = WearSleepFixtures.zone
    private val date = LocalDate.of(2026, 11, 3)

    /** 08:00 local. */
    private val morning = date.atTime(8, 0).toInstant(offset)

    private fun awake(index: Int, time: java.time.Instant, bpm: Float = 74f) =
        WearSleepFixtures.worn(time, movement = 9f + (index * 5) % 7, heartRate = bpm + (index * 7) % 5 - 2)

    private fun nap(index: Int, time: java.time.Instant) =
        WearSleepFixtures.worn(time, movement = 0f, heartRate = 58f + (if (index < 8) (8 - index) * 1.5f else 0f) + (index * 7) % 3 * 0.4f)

    private fun still(index: Int, time: java.time.Instant, bpm: Float) =
        WearSleepFixtures.worn(time, movement = 0f, heartRate = bpm + (index * 7) % 3 * 0.4f)

    /** Walking until 10:00, a 45 minute nap, then the day goes on for [after] minutes made by [rest]. */
    private fun day(after: Int, rest: (Int, java.time.Instant) -> WearSleepMinute): List<WearSleepMinute> =
        WearSleepFixtures.minutes(morning, 120) { i, t -> awake(i, t) } +
            WearSleepFixtures.minutes(morning.plusSeconds(120 * 60L), 45) { i, t -> nap(i, t) } +
            WearSleepFixtures.minutes(morning.plusSeconds(165 * 60L), after, rest)

    @Test
    fun `a still period with a clear heart rate drop is a nap`() {
        val rows = day(240) { i, t -> awake(i, t) }

        val naps = WearNaps.ofDay(rows, date, offset)

        assertEquals(1, naps.size)
        val nap = naps.single()
        // The pulse starts to fall at 10:00, the median needs a few minutes of it. The model's features look a few
        // minutes ahead (the next burst of movement, an 11-minute smoothing), so it calls the last minutes before
        // the walk wake a little early.
        assertTrue("onset ${nap.onset}", nap.onset in morning.plusSeconds(120 * 60L)..morning.plusSeconds(130 * 60L))
        assertTrue("end ${nap.end}", nap.end in morning.plusSeconds(150 * 60L)..morning.plusSeconds(168 * 60L))
        assertTrue(nap.session.sleepMinutes in 30..45)
    }

    /** A moving arm: counts from 3 to 9 a minute, which the scorer rated wake whatever the pulse did. */
    private fun restless(index: Int, time: java.time.Instant, bpm: Float) =
        WearSleepFixtures.worn(time, movement = 3f + (index * 5) % 7, heartRate = bpm + (index * 7) % 3 * 0.4f, sdG = 0.025f, zAngleDelta = 1f)

    @Test
    fun `a restless nap with a moving arm and a low pulse is found`() {
        val rows = WearSleepFixtures.minutes(morning, 240) { i, t -> awake(i, t) } +
            WearSleepFixtures.minutes(morning.plusSeconds(240 * 60L), 60) { i, t -> restless(i, t, 50f) } +
            WearSleepFixtures.minutes(morning.plusSeconds(300 * 60L), 120) { i, t -> awake(i, t) }

        val naps = WearNaps.ofDay(rows, date, offset)

        assertEquals(1, naps.size)
        assertTrue(naps.single().session.sleepMinutes >= 20)
    }

    @Test
    fun `sitting with a moving arm and a normal pulse is not a nap`() {
        val rows = WearSleepFixtures.minutes(morning, 240) { i, t -> awake(i, t) } +
            WearSleepFixtures.minutes(morning.plusSeconds(240 * 60L), 60) { i, t -> restless(i, t, 72f) } +
            WearSleepFixtures.minutes(morning.plusSeconds(300 * 60L), 120) { i, t -> awake(i, t) }

        assertEquals(emptyList<WearNap>(), WearNaps.ofDay(rows, date, offset))
    }

    /** Sitting at a desk: a still wrist, a pulse that hovers about 10 under the waking level and comes back above it. */
    private fun desk(index: Int, time: java.time.Instant) =
        WearSleepFixtures.worn(time, movement = 0f, heartRate = (if (index % 12 < 7) 59f else 66f) + (index * 7) % 3 * 0.4f)

    private fun deskDay() = WearSleepFixtures.minutes(morning, 240) { i, t -> awake(i, t) } +
        WearSleepFixtures.minutes(morning.plusSeconds(240 * 60L), 45) { i, t -> desk(i, t) } +
        WearSleepFixtures.minutes(morning.plusSeconds(285 * 60L), 120) { i, t -> awake(i, t) }

    private fun sofaDay() = WearSleepFixtures.minutes(morning, 240) { i, t -> awake(i, t) } +
        WearSleepFixtures.minutes(morning.plusSeconds(240 * 60L), 40) { i, t -> nap(i, t) } +
        WearSleepFixtures.minutes(morning.plusSeconds(280 * 60L), 120) { i, t -> awake(i, t) }

    @Test
    fun `a desk episode is a candidate with a low deep share, a nap with a deep drop has a high one`() {
        val deskCandidate = WearNaps.ofDayWithReasons(deskDay(), date, offset).naps.single()
        val sofaCandidate = WearNaps.ofDayWithReasons(sofaDay(), date, offset).naps.single()

        assertTrue("desk ${deskCandidate.deepShare}", deskCandidate.deepShare < 0.7f)
        assertTrue("sofa ${sofaCandidate.deepShare}", sofaCandidate.deepShare >= 0.7f)
        assertEquals(3, deskCandidate.wakeProbability.size)
        assertTrue(deskCandidate.wakeProbability.all { it in 0f..1f })
        assertTrue(sofaCandidate.sleepVoteShare > 0.5f)
        assertTrue(sofaCandidate.meanPulseDrop > deskCandidate.meanPulseDrop)
        assertEquals(false, deskCandidate.confirmed)
    }

    @Test
    fun `the deep share filter drops the desk episode when it is switched on`() {
        assertEquals(emptyList<WearNap>(), WearNaps.ofDay(deskDay(), date, offset, WearNaps.Config(minDeepShare = 0.7f)))
    }

    @Test
    fun `answers drop a no, mark a yes and leave the unanswered, matching by overlap`() {
        val candidates = WearNaps.ofDayWithReasons(sofaDay(), date, offset).naps
        val nap = candidates.single().nap
        // The answer was given for the onset an earlier estimate had, a few minutes off.
        val shifted = WearNaps.NapAnswer(nap.onset.minusSeconds(4 * 60L), nap.end.minusSeconds(3 * 60L), slept = true)
        val elsewhere = WearNaps.NapAnswer(nap.end.plusSeconds(60 * 60L), nap.end.plusSeconds(90 * 60L), slept = false)

        assertEquals(true, WearNaps.resolve(candidates, listOf(shifted)).single().confirmed)
        assertEquals(false, WearNaps.resolve(candidates, listOf(elsewhere)).single().confirmed)
        assertEquals(emptyList<WearNaps.NapReason>(), WearNaps.resolve(candidates, listOf(shifted.copy(slept = false))))
        assertEquals(emptyList<WearNaps.NapReason>(), WearNaps.resolve(candidates, listOf(shifted, shifted.copy(slept = false))))
    }

    private fun at(base: WearNaps.NapReason, fromMin: Long, toMin: Long, confirmedBy: List<WearNaps.NapAnswer> = emptyList()): WearNaps.NapReason {
        val t0 = base.nap.onset
        return base.copy(
            nap = WearNap(base.nap.session.copy(onset = t0.plusSeconds(fromMin * 60L), end = t0.plusSeconds(toMin * 60L))),
            yesIntervals = confirmedBy,
        )
    }

    private fun yes(base: WearNaps.NapReason, fromMin: Long, toMin: Long, slept: Boolean = true) =
        WearNaps.NapAnswer(base.nap.onset.plusSeconds(fromMin * 60L), base.nap.onset.plusSeconds(toMin * 60L), slept)

    private fun base() = WearNaps.ofDayWithReasons(sofaDay(), date, offset).naps.single()

    @Test
    fun `a re-estimate replaces the candidate it overlaps, a lost one is kept and a separate fresh one is added`() {
        val candidate = base()
        val moved = at(candidate, -5, 35)
        val other = at(candidate, 120, 150)

        assertEquals(listOf(moved.nap.onset), WearNaps.merge(listOf(candidate), listOf(moved)).map { it.nap.onset })
        assertEquals(listOf(candidate.nap.onset), WearNaps.merge(listOf(candidate), emptyList()).map { it.nap.onset })
        assertEquals(listOf(candidate.nap.onset, other.nap.onset), WearNaps.merge(listOf(candidate), listOf(other)).map { it.nap.onset })
    }

    @Test
    fun `a shifted estimate of the same confirmed episode keeps its confirmation`() {
        val candidate = base()
        val answered = yes(candidate, 0, 40)
        val known = WearNaps.resolve(listOf(candidate), listOf(answered))
        assertEquals(true, known.single().confirmed)

        val shifted = WearNaps.update(known, listOf(at(candidate, -4, 38)), listOf(answered))

        assertEquals(true, shifted.single().confirmed)
    }

    @Test
    fun `a bridge of a confirmed and an unanswered candidate stays unconfirmed`() {
        val candidate = base()
        val answered = yes(candidate, 0, 40)
        val confirmed = WearNaps.resolve(listOf(candidate), listOf(answered)).single()
        val unanswered = at(candidate, 50, 100)
        val bridge = at(candidate, 0, 100)

        val updated = WearNaps.update(listOf(confirmed, unanswered), listOf(bridge), listOf(answered))

        assertEquals(1, updated.size)
        assertEquals(false, updated.single().confirmed)
        // Applying the same answer again does not confirm the widened part either.
        assertEquals(false, WearNaps.resolve(updated, listOf(answered)).single().confirmed)
    }

    @Test
    fun `after a split a yes confirms only what it covers`() {
        val candidate = base()
        val answered = yes(candidate, 0, 40)
        val known = WearNaps.resolve(listOf(candidate), listOf(answered))
        val head = at(candidate, 0, 40)
        val tail = at(candidate, 60, 100)

        val updated = WearNaps.update(known, listOf(head, tail), listOf(answered))

        assertEquals(listOf(true, false), updated.map { it.confirmed })
    }

    @Test
    fun `a no wins over an earlier confirmed known candidate, also after the merge`() {
        val candidate = base()
        val answered = yes(candidate, 0, 40)
        val known = WearNaps.resolve(listOf(candidate), listOf(answered))
        val no = yes(candidate, 10, 30, slept = false)

        assertEquals(emptyList<WearNaps.NapReason>(), WearNaps.update(known, listOf(at(candidate, -2, 41)), listOf(answered, no)))
        assertEquals(emptyList<WearNaps.NapReason>(), WearNaps.update(known, emptyList(), listOf(answered, no)))
    }

    @Test
    fun `a still sofa nap with a deep pulse drop is found`() {
        val rows = WearSleepFixtures.minutes(morning, 240) { i, t -> awake(i, t) } +
            WearSleepFixtures.minutes(morning.plusSeconds(240 * 60L), 40) { i, t -> nap(i, t) } +
            WearSleepFixtures.minutes(morning.plusSeconds(280 * 60L), 120) { i, t -> awake(i, t) }

        assertEquals(1, WearNaps.ofDay(rows, date, offset).size)
    }

    @Test
    fun `the same minutes give the same nap identity as the day fills in`() {
        val full = day(240) { i, t -> awake(i, t) }
        // The trees look ahead (time to the next movement burst), so the onset only holds once the day has gone on
        // for a while after the nap.
        val early = full.filter { it.time < morning.plusSeconds(240 * 60L) }

        assertEquals(WearNaps.ofDay(full, date, offset).single().onset, WearNaps.ofDay(early, date, offset).single().onset)
    }

    @Test
    fun `sitting still with a steady heart rate is not a nap`() {
        val rows = WearSleepFixtures.minutes(morning, 120) { i, t -> awake(i, t) } +
            WearSleepFixtures.minutes(morning.plusSeconds(120 * 60L), 90) { i, t -> still(i, t, 72f) } +
            WearSleepFixtures.minutes(morning.plusSeconds(210 * 60L), 120) { i, t -> awake(i, t) }

        assertEquals(emptyList<WearNap>(), WearNaps.ofDay(rows, date, offset))
    }

    @Test
    fun `resting on the sofa after an active day is not a nap`() {
        // A busy day lifts the median pulse to 100; sitting at 62 is far under it, but it is the wearer's rest, not sleep.
        val rows = WearSleepFixtures.minutes(morning, 120) { i, t -> awake(i, t, bpm = 100f) } +
            WearSleepFixtures.minutes(morning.plusSeconds(120 * 60L), 90) { i, t -> still(i, t, 62f) } +
            WearSleepFixtures.minutes(morning.plusSeconds(210 * 60L), 120) { i, t -> awake(i, t, bpm = 100f) }

        assertEquals(emptyList<WearNap>(), WearNaps.ofDay(rows, date, offset))
    }

    @Test
    fun `a still period with a small drop is not a nap by day`() {
        val rows = WearSleepFixtures.minutes(morning, 120) { i, t -> awake(i, t) } +
            WearSleepFixtures.minutes(morning.plusSeconds(120 * 60L), 60) { i, t -> still(i, t, 67f) } +
            WearSleepFixtures.minutes(morning.plusSeconds(180 * 60L), 120) { i, t -> awake(i, t) }

        assertEquals(emptyList<WearNap>(), WearNaps.ofDay(rows, date, offset))
    }

    @Test
    fun `a short quiet period is not a nap`() {
        val rows = WearSleepFixtures.minutes(morning, 120) { i, t -> awake(i, t) } +
            WearSleepFixtures.minutes(morning.plusSeconds(120 * 60L), 14) { i, t -> still(i, t, 56f) } +
            WearSleepFixtures.minutes(morning.plusSeconds(134 * 60L), 120) { i, t -> awake(i, t) }

        assertEquals(emptyList<WearNap>(), WearNaps.ofDay(rows, date, offset))
    }

    @Test
    fun `without a waking level there is no nap`() {
        val rows = WearSleepFixtures.minutes(morning, 40) { i, t -> awake(i, t) } +
            WearSleepFixtures.minutes(morning.plusSeconds(40 * 60L), 45) { i, t -> nap(i, t) }

        assertEquals(emptyList<WearNap>(), WearNaps.ofDay(rows, date, offset))
    }

    @Test
    fun `the main night is not a nap and the night estimate does not change`() {
        val night = date.plusDays(1)
        val evening = date.atTime(15, 0).toInstant(offset)
        val dayRows = WearSleepFixtures.minutes(morning, 7 * 60) { i, t -> awake(i, t) }
        val nightStart = date.atTime(22, 30).toInstant(offset)
        val nightRows = WearSleepFixtures.wornNight(nightStart)
        val withDay = dayRows + nightRows

        val alone = WearNight.estimate(nightRows, night, offset)
        val together = WearNight.estimate(withDay, night, offset)

        assertNotNull(alone)
        assertEquals(alone!!.session.onset, together!!.session.onset)
        assertEquals(alone.session.end, together.session.end)
        assertEquals(alone.session.sleepMinutes, together.session.sleepMinutes)
        assertEquals(emptyList<WearNap>(), WearNaps.detectAll(withDay, offset))
        assertTrue(evening.isBefore(nightStart))
    }

    @Test
    fun `the first hours of a night not estimated yet are not a nap`() {
        val nightStart = date.atTime(23, 0).toInstant(offset)
        val rows = WearSleepFixtures.minutes(morning, 7 * 60) { i, t -> awake(i, t) } +
            WearSleepFixtures.minutes(nightStart, 90) { i, t -> WearSleepFixtures.worn(t, movement = 0f, heartRate = 56f + i % 2) }

        assertEquals(emptyList<WearNap>(), WearNaps.detectAll(rows, offset))
    }

    @Test
    fun `a nap before the night is found next to the night`() {
        val dayRows = day(8 * 60) { i, t -> awake(i, t) }
        val nightStart = date.atTime(22, 30).toInstant(offset)
        val rows = dayRows + WearSleepFixtures.wornNight(nightStart)

        val naps = WearNaps.detectAll(rows, offset)

        assertEquals(1, naps.size)
        assertTrue(naps.single().end.isBefore(nightStart))
    }

    @Test
    fun `the reasons describe the same naps detect returns`() {
        val rows = day(240) { i, t -> awake(i, t) }

        val report = WearNaps.detectAllWithReasons(rows, offset)

        assertEquals(WearNaps.detectAll(rows, offset), report.naps.map { it.nap })
        val reason = report.naps.single()
        assertEquals(report.wakingLevel, reason.wakingLevel)
        // The waking level is the median of the minutes outside the nap, around 74 bpm.
        assertEquals(74f, reason.wakingLevel, 3f)
        assertEquals(WearNaps.Config().dayDropBpm.coerceAtLeast(WearNaps.Config().dayDropShare * reason.wakingLevel), reason.requiredDrop, 0.001f)
        assertTrue(reason.daytime)
        // The nap's pulse is at least the required drop under the waking level.
        assertTrue("median ${reason.medianHeartRate}", reason.medianHeartRate!! <= reason.wakingLevel - reason.requiredDrop + 0.5f)
        assertTrue(reason.sleepShare in 0.5f..1f)
        assertEquals(0f, reason.meanMovement, 0.001f)
        assertTrue(report.baselineMinutes >= WearNaps.Config().minBaselineMinutes)
    }

    @Test
    fun `without enough waking minutes the report has no level and says how many it had`() {
        val rows = WearSleepFixtures.minutes(morning, 40) { i, t -> awake(i, t) } +
            WearSleepFixtures.minutes(morning.plusSeconds(40 * 60L), 45) { i, t -> nap(i, t) }

        val report = WearNaps.ofDayWithReasons(rows, date, offset)

        assertEquals(null, report.wakingLevel)
        assertEquals(emptyList<WearNaps.NapReason>(), report.naps)
        assertTrue(report.baselineMinutes in 1 until WearNaps.Config().minBaselineMinutes)
    }

    @Test
    fun `the day filter of the reasons matches ofDay`() {
        val rows = day(240) { i, t -> awake(i, t) }

        assertEquals(WearNaps.ofDay(rows, date, offset), WearNaps.ofDayWithReasons(rows, date, offset).naps.map { it.nap })
        assertEquals(emptyList<WearNaps.NapReason>(), WearNaps.ofDayWithReasons(rows, date.plusDays(1), offset).naps)
    }
}
