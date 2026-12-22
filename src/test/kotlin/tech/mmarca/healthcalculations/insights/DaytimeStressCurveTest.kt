package tech.mmarca.healthcalculations.insights

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.model.HrvSample

class DaytimeStressCurveTest {
    private fun sample(time: String, rmssdMs: Double) = HrvSample(Instant.parse(time), rmssdMs, "test")

    @Test
    fun `windows become percent from the baseline, oldest first, without non-positive ones`() {
        val curve = daytimeStressCurve(
            listOf(
                sample("2026-11-10T12:00:00Z", 50.0),
                sample("2026-11-10T09:00:00Z", 30.0),
                sample("2026-11-10T10:00:00Z", 0.0),
            ),
            daytimeBaselineRmssdMs = 40.0,
        )

        assertEquals(listOf(Instant.parse("2026-11-10T09:00:00Z"), Instant.parse("2026-11-10T12:00:00Z")), curve.map { it.time })
        assertEquals(listOf(-25.0, 25.0), curve.map { it.percentFromBaseline })
    }

    @Test
    fun `no baseline gives no curve`() {
        assertTrue(daytimeStressCurve(listOf(sample("2026-11-10T09:00:00Z", 30.0)), null).isEmpty())
        assertTrue(daytimeStressCurve(listOf(sample("2026-11-10T09:00:00Z", 30.0)), 0.0).isEmpty())
    }

    @Test
    fun `mean NN curve drops moving windows and reads percent from the baseline`() {
        val t = Instant.parse("2026-11-10T09:00:00Z")
        val curve = daytimeMeanNnStressCurve(
            listOf(
                HrvSample(t.plusSeconds(120), 20.0, "t", meanNnMs = 900.0),
                HrvSample(t, 20.0, "t", meanNnMs = 720.0),
                HrvSample(t.plusSeconds(60), 20.0, "t", meanNnMs = 500.0, moving = true),
                HrvSample(t.plusSeconds(180), 20.0, "t"),
            ),
            800.0,
        )
        assertEquals(2, curve.size)
        assertEquals(-10.0, curve[0].percentFromBaseline, 1e-9)
        assertEquals(12.5, curve[1].percentFromBaseline, 1e-9)
        assertTrue(daytimeMeanNnStressCurve(emptyList(), null).isEmpty())
    }
}
