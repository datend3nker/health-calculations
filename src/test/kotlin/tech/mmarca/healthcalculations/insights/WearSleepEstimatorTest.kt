package tech.mmarca.healthcalculations.insights

import java.time.Instant
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.minutes
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.table
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.worn
import tech.mmarca.healthcalculations.model.SleepMinuteKind
import tech.mmarca.healthcalculations.model.WearSleepMinute

/**
 * The nights that must never exist (a watch on a table, on the charger,
 * off the wrist) and the one that must: the wear state in front of the
 * estimator is what tells them apart.
 */
class WearSleepEstimatorTest {

    private val start: Instant = Instant.parse("2026-10-07T20:30:00Z")

    @Test
    fun `a worn night is one session`() {
        val night = WearSleepEstimator.estimate(WearSleepFixtures.wornNight(start))

        assertNotNull(night)
        night!!
        assertTrue("sleep ${night.session.sleepMinutes}", night.session.sleepMinutes > 360)
        // Thirty restless minutes precede the sleep; the window and the onset rules may trail it by the settling hour.
        assertTrue("onset ${night.session.onset}", !night.session.onset.isBefore(start.plusSeconds(30 * 60)) && night.session.onset.isBefore(start.plusSeconds(100 * 60)))
        assertEquals(0, night.notWornMinutes)
        assertTrue(night.summary(), night.summary().contains("worn=540"))
    }

    @Test
    fun `minutes with the screen on stay awake whatever the stage network says`() {
        val rows = WearSleepFixtures.wornNight(start).mapIndexed { i, r -> if (i in 200 until 220) r.copy(kind = SleepMinuteKind.AWAKE) else r }
        val night = WearSleepEstimator.estimate(rows)!!
        for (i in 200 until 220) {
            val stage = night.session.stages.first { !rows[i].time.isBefore(it.start) && rows[i].time.isBefore(it.end) }.stage
            assertEquals("minute $i", EstimatedStage.AWAKE, stage)
        }
    }

    @Test
    fun `a watch on the table all night is no session, with or without the heart rate grant`() {
        assertNull(WearSleepEstimator.estimate(minutes(start, 600) { _, time -> table(time) }))
        assertNull(WearSleepEstimator.estimate(minutes(start, 600) { _, time -> table(time, heartRateRecording = false) }))
    }

    @Test
    fun `a watch on the charger all night is no session`() {
        assertNull(WearSleepEstimator.estimate(minutes(start, 600) { _, time -> table(time, charging = true) }))
    }

    @Test
    fun `a watch off the wrist all night is no session`() {
        assertNull(WearSleepEstimator.estimate(minutes(start, 600) { _, time -> table(time, offBody = true) }))
    }

    @Test
    fun `two hours on the charger before bed do not pull the night forward`() {
        val rows = minutes(start, 120) { _, time -> table(time, charging = true) } +
            WearSleepFixtures.wornNight(start.plusSeconds(120 * 60))

        val night = WearSleepEstimator.estimate(rows)

        assertNotNull(night)
        assertTrue(!night!!.session.onset.isBefore(start.plusSeconds(120 * 60)))
        assertEquals(120, night.notWornReasons[NotWornReason.CHARGING])
    }

    @Test
    fun `too few worn minutes is no session`() {
        val rows = minutes(start, 100) { _, time -> worn(time, 0f, 50f) } +
            minutes(start.plusSeconds(100 * 60), 500) { _, time -> table(time) }

        assertNull(WearSleepEstimator.estimate(rows))
    }

    @Test
    fun `an evening of fidgeting is no night, however alike its minutes are`() {
        assertNull(WearSleepEstimator.estimate(minutes(start, 600) { _, time -> worn(time, movement = 12f, heartRate = 75f) }))
    }

    /** A day awake with a pulse now and then: movement in half the minutes, few of them measured (power saving). */
    private fun dayAwake(seed: Long): List<WearSleepMinute> {
        val random = Random(seed)
        return minutes(start, 1200) { index, time ->
            val moving = random.nextBoolean()
            val row = worn(
                time,
                movement = if (moving) 1f + random.nextInt(12) else 0f,
                heartRate = 74f + random.nextInt(9) - 4,
                flags = 0,
                sdG = if (moving) 0.08f else 0.02f,
                zAngleDelta = if (moving) 4f + 6f * random.nextFloat() else 1f + 2f * random.nextFloat(),
            )
            val measured = if (random.nextFloat() < 0.15f) row else row.copy(sampleCount = 0, movement = 0f, zAngleMin = null, zAngleMax = null, zAngleDelta = null)
            if (index % 40 == 0) measured else measured.withoutPulse()
        }
    }

    private fun WearSleepMinute.withoutPulse() = copy(heartRate = null, heartRateSd = null, heartRateSamples = 0)

    @Test
    fun `the quiet stretches of a day awake are no night when a pulse shows none`() {
        for (seed in 1L..40L) assertNull("day $seed", WearSleepEstimator.estimate(dayAwake(seed)))
    }

    @Test
    fun `without the grant, hours on a table between short wears are no night`() {
        for ((table, wear) in listOf(110 to 20, 110 to 5, 70 to 5)) {
            val rows = minutes(start, 5 * (table + wear)) { index, time ->
                if (index % (table + wear) < table) table(time, heartRateRecording = false)
                else worn(time, 6f, 0f, flags = 0, sdG = 0.1f).withoutPulse()
            }
            assertNull("$table on the table, $wear worn", WearSleepEstimator.estimate(rows))
        }
    }

    @Test
    fun `without a pulse, a sleeper who turns is a night`() {
        // Awake for an hour and a half, seven and a half hours asleep with a turn every 25 minutes, up again.
        val rows = minutes(start, 90 + 450 + 60) { index, time ->
            val asleep = index in 90 until 540
            val moving = if (asleep) (index - 90) % 25 == 24 else index % 3 != 0
            worn(time, if (moving) 6f else 0f, 0f, flags = 0, sdG = if (moving) 0.1f else if (asleep) 0.004f else 0.02f, zAngleDelta = if (moving) 6f else if (asleep) 0.2f else 2f)
                .withoutPulse()
        }

        val night = WearSleepEstimator.estimate(rows)

        assertNotNull(night)
        assertTrue(night!!.summary(), night.session.sleepMinutes in 390..470)
    }

    @Test
    fun `a pulseless night that no detector finds is the model's own sleep, hours without a turn a gap in it`() {
        // Two hours asleep with a turn every 12 minutes, 200 minutes without one (a table to the wear state), two more with turns.
        val rows = minutes(start, 60 + 440 + 60) { index, time ->
            val asleep = index in 60 until 500
            val still = index in 180 until 380
            val moving = if (asleep) !still && index % 12 == 0 else index % 3 != 0
            worn(time, if (moving) 6f else 0f, 0f, flags = 0, sdG = if (moving) 0.1f else if (asleep) 0.004f else 0.02f, zAngleDelta = if (moving) 6f else if (asleep) 0.2f else 2f)
                .withoutPulse()
        }

        val night = WearSleepEstimator.estimate(rows)

        assertNotNull(night)
        assertEquals(night!!.summary(), SptWindowDetector.Source.SLEEP_WAKE, night.window.source)
        assertTrue(night.summary(), night.window.length in 400..460)
        assertTrue(night.summary(), night.session.unknownMinutes in 140..180)
    }

    @Test
    fun `order and duplicates do not change the night`() {
        val rows = WearSleepFixtures.wornNight(start)
        val shuffled = rows.shuffled(Random(7)) + rows.take(50)

        assertEquals(WearSleepEstimator.estimate(rows), WearSleepEstimator.estimate(shuffled))
    }
}
