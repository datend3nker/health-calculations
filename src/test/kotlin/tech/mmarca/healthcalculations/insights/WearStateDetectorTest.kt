package tech.mmarca.healthcalculations.insights

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.minutes
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.table
import tech.mmarca.healthcalculations.insights.WearSleepFixtures.worn
import tech.mmarca.healthcalculations.model.WearMinuteFlags

class WearStateDetectorTest {

    private val start: Instant = Instant.parse("2026-10-07T21:00:00Z")

    private fun detect(rows: List<tech.mmarca.healthcalculations.model.WearSleepMinute>) =
        WearStateDetector.detect(WearMinuteGrid.of(rows)!!)

    @Test
    fun `a worn night is worn throughout`() {
        val states = detect(WearSleepFixtures.wornNight(start))

        assertEquals(0, states.notWornMinutes)
    }

    @Test
    fun `charging and off-body are not worn whatever the pulse says`() {
        val rows = minutes(start, 240) { index, time ->
            when {
                index < 60 -> worn(time, 0f, 55f, flags = WearMinuteFlags.HR_RECORDING or WearMinuteFlags.CHARGING)
                index < 120 -> worn(time, 0f, 55f, flags = WearMinuteFlags.HR_RECORDING or WearMinuteFlags.OFF_BODY)
                else -> worn(time, 0f, 55f)
            }
        }

        val states = detect(rows)

        assertEquals(mapOf(NotWornReason.CHARGING to 60, NotWornReason.OFF_BODY to 60), states.reasonCounts)
        assertTrue((120 until 240).all { states.isWorn(it) })
    }

    @Test
    fun `a short pulse dropout is tolerated, a longer one is a bare wrist`() {
        val rows = minutes(start, 120) { index, time ->
            when (index) {
                in 30..31 -> table(time)
                in 60..69 -> table(time)
                else -> worn(time, 0f, 55f)
            }
        }

        val states = detect(rows)

        assertTrue(states.isWorn(30) && states.isWorn(31))
        assertEquals(10, states.reasonCounts[NotWornReason.NO_PULSE])
    }

    @Test
    fun `hours of stillness without any pulse are not worn even when the grant is missing`() {
        val rows = minutes(start, 180) { _, time -> table(time, heartRateRecording = false) }

        val states = detect(rows)

        assertEquals(180, states.reasonCounts[NotWornReason.STILL_NO_PULSE])
    }

    @Test
    fun `a sleeper without a pulse who turns every ninety minutes stays worn`() {
        // No grant, as on a watch saving power: deep-sleep stillness alone must not make a table.
        // A turn spreads about 0.3 g per axis on a Galaxy Watch7.
        val rows = minutes(start, 480) { index, time ->
            if (index % 90 < 2) worn(time, 4f, 0f, flags = 0, sdG = 0.3f).copy(heartRate = null, heartRateSamples = 0)
            else table(time, heartRateRecording = false)
        }

        assertEquals(0, detect(rows).notWornMinutes)
    }

    @Test
    fun `an hour without a pulse and a movement could be a table, a shorter one or one with a pulse could not`() {
        fun motionless(rows: List<tech.mmarca.healthcalculations.model.WearSleepMinute>): Int {
            val grid = WearMinuteGrid.of(rows)!!
            return WearStateDetector.motionlessWithoutPulse(grid, WearStateDetector.detect(grid)).count { it }
        }
        // Still for 59, 60 and 90 minutes, a turn after each.
        val turns = setOf(59, 120, 211)
        val rows = minutes(start, 212) { index, time ->
            if (index in turns) worn(time, 4f, 0f, flags = 0, sdG = 0.3f).copy(heartRate = null, heartRateSamples = 0)
            else table(time, heartRateRecording = false)
        }

        assertEquals(60 + 90, motionless(rows))
        assertEquals(0, motionless(minutes(start, 90) { _, time -> worn(time, 0f, 50f, sdG = 0.002f, zAngleDelta = 0f) }))
        // Most of its minutes not measured: nothing says it lay still.
        assertEquals(0, motionless(rows.mapIndexed { index, row -> if (index % 3 == 0) row else row.copy(sampleCount = 0) }))
    }

    @Test
    fun `a still hour with a pulse is a sleeper, not a table`() {
        val rows = minutes(start, 180) { _, time -> worn(time, 0f, 50f, sdG = 0.002f, zAngleDelta = 0f) }

        assertEquals(0, detect(rows).notWornMinutes)
    }

    @Test
    fun `a restless watch without a pulse is worn by the accelerometer rule`() {
        // No grant, no pulse, but the wrist moves: the rule cannot call it a table.
        val rows = minutes(start, 180) { index, time -> worn(time, 3f, 0f, flags = 0, sdG = 0.05f).copy(heartRate = null, heartRateSamples = 0) }

        assertEquals(0, detect(rows).notWornMinutes)
    }

    @Test
    fun `a missing minute is absent and a watch that stops recording is a gap`() {
        val rows = minutes(start, 60) { _, time -> worn(time, 0f, 55f) } +
            minutes(start.plusSeconds(90 * 60), 60) { _, time -> worn(time, 0f, 55f) }

        val states = detect(rows)

        assertEquals(30, states.reasonCounts[NotWornReason.ABSENT])
        assertEquals(120, states.wornMinutes)
    }
}
