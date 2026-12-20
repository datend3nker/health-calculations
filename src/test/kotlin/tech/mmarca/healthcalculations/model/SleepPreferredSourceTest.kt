package tech.mmarca.healthcalculations.model

import java.time.Duration
import java.time.Instant
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The preferred sleep source: invented sessions of a watch app (preferred) and a phone health app. */
class SleepPreferredSourceTest {

    private val samsung = "samsung"
    private val watch = "openwatch"
    private val prefer = setOf(watch)
    private val day = Instant.parse("2026-12-01T00:00:00Z")
    private val light = SleepStage.STAGE_LIGHT
    private val deep = SleepStage.STAGE_DEEP
    private val awake = SleepStage.STAGE_AWAKE

    private fun at(minutes: Int): Instant = day.plus(Duration.ofMinutes(minutes.toLong()))

    private fun session(id: String, source: String, from: Int, to: Int, stages: List<Triple<Int, Int, Int>> = emptyList()): SleepData {
        val st = stages.map { (type, a, b) -> SleepStage(at(a), at(b), type) }
        val durationMs = if (st.isEmpty()) (to - from) * 60_000L else sleepDurationMsFromStages(st, 0L)
        return SleepData(id = id, startTime = at(from), endTime = at(to), durationMs = durationMs, source = source, stages = st)
    }

    private fun ids(list: List<SleepData>) = list.map { it.id }.sorted()

    @Test
    fun `the preferred source wins over a longer and richer session of another source`() {
        val phone = session("p", samsung, 0, 480, List(40) { Triple(if (it % 2 == 0) light else deep, it * 12, (it + 1) * 12) })
        val wrist = session("w", watch, 20, 470)
        assertEquals(listOf("p"), mergeSleepSessions(listOf(phone, wrist)).map { it.id })
        assertEquals(listOf("w"), mergeSleepSessions(listOf(phone, wrist), preferredSources = prefer).map { it.id })
        assertEquals(listOf("w"), mergeSleepSessions(listOf(wrist, phone), preferredSources = prefer).map { it.id })
    }

    @Test
    fun `a preferred session that is a partial night still stands over the whole night of another source`() {
        val phone = session("p", samsung, 0, 480)
        val wrist = session("w", watch, 0, 300)
        assertEquals(listOf("p"), mergeSleepSessions(listOf(phone, wrist)).map { it.id })
        assertEquals(listOf("w"), mergeSleepSessions(listOf(phone, wrist), preferredSources = prefer).map { it.id })
    }

    @Test
    fun `without the preferred source in the data the other source is used`() {
        val phone = session("p", samsung, 0, 480)
        assertEquals(listOf("p"), mergeSleepSessions(listOf(phone), preferredSources = prefer).map { it.id })
        // A preferred source of another night does not take this one away.
        val otherNight = session("w", watch, 24 * 60, 24 * 60 + 400)
        assertEquals(listOf("p", "w"), ids(mergeSleepSessions(listOf(phone, otherNight), preferredSources = prefer)))
    }

    @Test
    fun `a nap of another source that overlaps no preferred session stays`() {
        val night = session("w", watch, 0, 480)
        val nap = session("nap", samsung, 14 * 60, 14 * 60 + 40)
        assertEquals(listOf("nap", "w"), ids(mergeSleepSessions(listOf(night, nap), preferredSources = prefer)))
    }

    @Test
    fun `nothing of another source fills a stretch the preferred session marks awake`() {
        val wrist = session("w", watch, 0, 480, listOf(Triple(light, 0, 200), Triple(awake, 200, 290), Triple(deep, 290, 480)))
        val phone = session("p", samsung, 0, 480)
        val merged = mergeSleepSessions(listOf(phone, wrist), preferredSources = prefer)
        assertEquals(listOf("w"), merged.map { it.id })
        assertEquals(wrist.durationMs, sleepSessionsUnionMs(merged))
        // The phone's session of just that awake stretch is a duplicate of the span and goes too.
        val fill = session("f", samsung, 205, 285)
        assertEquals(listOf("w"), mergeSleepSessions(listOf(wrist, fill), preferredSources = prefer).map { it.id })
    }

    @Test
    fun `a short wake in the preferred source stays one session`() {
        val a = session("w1", watch, 0, 200)
        val b = session("w2", watch, 240, 480)
        val phone = session("p", samsung, 0, 480)
        val merged = mergeSleepSessions(listOf(a, b, phone), preferredSources = prefer)
        assertEquals(1, merged.size)
        assertEquals(watch, merged.single().source)
        assertEquals(0L, merged.single().startTime.toEpochMilli() - at(0).toEpochMilli())
        assertEquals(at(480), merged.single().endTime)
        assertEquals(Duration.ofMinutes(440).toMillis(), merged.single().durationMs)
    }

    @Test
    fun `a long wake in the preferred source is not filled by another source's session`() {
        val a = session("w1", watch, 0, 200)
        val b = session("w2", watch, 290, 480)
        val phone = session("p", samsung, 0, 480)
        val merged = mergeSleepSessions(listOf(phone, a, b), preferredSources = prefer)
        assertEquals(listOf("w1", "w2"), ids(merged))
        assertEquals(Duration.ofMinutes(390).toMillis(), sleepSessionsUnionMs(merged))
    }

    @Test
    fun `no preferred source changes nothing`() {
        val phone = session("p", samsung, 0, 480)
        val wrist = session("w", watch, 20, 470, listOf(Triple(light, 20, 470)))
        assertEquals(mergeSleepSessions(listOf(phone, wrist)), mergeSleepSessions(listOf(phone, wrist), preferredSources = emptySet()))
        assertEquals(mergeSleepSessions(listOf(phone, wrist)), mergeSleepSessions(listOf(phone, wrist), preferredSources = setOf("absent")))
    }

    @Test
    fun `random mixes with a preferred source are order independent and idempotent, and keep a preferred session`() {
        val rnd = Random(11)
        repeat(1500) { n ->
            val list = List(rnd.nextInt(2, 6)) { i ->
                val start = rnd.nextInt(0, 600)
                val len = rnd.nextInt(20, 500)
                val src = listOf(samsung, watch, "third")[rnd.nextInt(if (n % 2 == 0) 2 else 3)]
                session(
                    "$src$i", src, start, start + len,
                    if (rnd.nextBoolean()) listOf(Triple(light, start, start + len)) else emptyList(),
                )
            }
            fun key(l: List<SleepData>) = l.map { it.startTime to it.endTime to it.source }
            val a = mergeSleepSessions(list, preferredSources = prefer)
            assertEquals("order, case $n", key(a), key(mergeSleepSessions(list.shuffled(rnd), preferredSources = prefer)))
            assertEquals("again, case $n", key(a), key(mergeSleepSessions(a, preferredSources = prefer)))
            // A preferred session that nothing else of the preferred source covers is never dropped for another source.
            list.filter { it.source == watch }.forEach { w ->
                assertTrue(
                    "kept, case $n",
                    a.any { it.source == watch && it.startTime <= w.startTime && it.endTime >= w.endTime },
                )
            }
        }
    }

    private val night2 = 24 * 60

    private fun twoNights(): List<SleepData> = listOf(
        session("p1", samsung, 0, 480, List(40) { Triple(if (it % 2 == 0) light else deep, it * 12, (it + 1) * 12) }),
        session("w1", watch, 20, 470),
        session("p2", samsung, night2, night2 + 480),
        session("w2", watch, night2 + 20, night2 + 470),
    )

    @Test
    fun `a night's own choice overrides the default for that night only`() {
        // Default: the watch; the second night alone follows the phone.
        val at = { end: Instant -> if (end >= at(night2)) setOf(samsung) else prefer }
        val merged = mergeSleepSessions(twoNights(), preferredSources = prefer, preferredSourcesAt = at)
        assertEquals(listOf("p2", "w1"), ids(merged))
        // Without the per-night function the default holds for both.
        assertEquals(listOf("w1", "w2"), ids(mergeSleepSessions(twoNights(), preferredSources = prefer)))
    }

    @Test
    fun `no per-night function or one that answers the default changes nothing`() {
        val base = mergeSleepSessions(twoNights(), preferredSources = prefer)
        assertEquals(base, mergeSleepSessions(twoNights(), preferredSources = prefer, preferredSourcesAt = null))
        assertEquals(base, mergeSleepSessions(twoNights(), preferredSources = emptySet(), preferredSourcesAt = { prefer }))
        // A night reset to automatic is the richest session again, the others stay on the watch.
        val auto = mergeSleepSessions(twoNights(), preferredSourcesAt = { end -> if (end >= at(night2)) emptySet() else prefer })
        assertEquals(listOf("p2", "w1"), ids(auto))
    }

    @Test
    fun `per-night choices are order independent and idempotent`() {
        val rnd = Random(5)
        repeat(500) { n ->
            val list = List(rnd.nextInt(2, 6)) { i ->
                val start = rnd.nextInt(0, 3 * 24 * 60)
                val src = listOf(samsung, watch)[rnd.nextInt(2)]
                session("$src$i", src, start, start + rnd.nextInt(60, 500))
            }
            val at = { end: Instant -> if ((end.toEpochMilli() / 60_000 / 1440) % 2 == 0L) prefer else setOf(samsung) }
            fun key(l: List<SleepData>) = l.map { it.startTime to it.endTime to it.source }
            val a = mergeSleepSessions(list, preferredSourcesAt = at)
            assertEquals("order, case $n", key(a), key(mergeSleepSessions(list.shuffled(rnd), preferredSourcesAt = at)))
            assertEquals("again, case $n", key(a), key(mergeSleepSessions(a, preferredSourcesAt = at)))
        }
    }
}
