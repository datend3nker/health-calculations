package tech.mmarca.healthcalculations.model

import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartRateAggregatedSamplesTest {
    @Test
    fun `shouldUseAggregatedHeartRateSamples is true for day ranges`() {
        assertTrue(shouldUseAggregatedHeartRateSamples(Duration.ofHours(24)))
    }

    @Test
    fun `shouldUseAggregatedHeartRateSamples is false for workout-length ranges`() {
        assertFalse(shouldUseAggregatedHeartRateSamples(Duration.ofHours(2)))
        assertFalse(shouldUseAggregatedHeartRateSamples(HeartRateRawSampleMaxRange))
    }

    @Test
    fun `insight buckets are five minutes or finer`() {
        assertTrue(HeartRateInsightBucketDuration.toMinutes() <= 5)
    }

    @Test
    fun `a local day of insight buckets does not fit in one request`() {
        val bucketsInADay = Duration.ofDays(1).toMinutes() / HeartRateInsightBucketDuration.toMinutes()

        // A day has to be split: a whole day in one grouped-duration response is the parcel Health Connect refuses.
        assertTrue(bucketsInADay > MaxInsightAggregateBuckets)
    }

    @Test
    fun `a fortnight of heart-rate insight buckets is at most a dozen requests, each inside the parcel`() {
        val bucketsInAFortnight = Duration.ofDays(14).toMinutes() / HeartRateInsightBucketDuration.toMinutes()
        val requests = (bucketsInAFortnight + MaxHeartRateInsightAggregateBuckets - 1) / MaxHeartRateInsightAggregateBuckets

        // The dashboard's weekly cardio walk is the dearest read on a cold install; it must not cost thirty calls.
        assertTrue(requests <= 12)
        // 360 buckets of four metrics were measured safe for the Binder parcel; a heart-rate insight bucket carries one.
        assertTrue(MaxHeartRateInsightAggregateBuckets <= 360L)
    }

    @Test
    fun `heartRateSampleFromAggregateBucket maps bucket start and average bpm`() {
        val start = Instant.parse("2026-06-01T08:00:00Z")

        val sample = heartRateSampleFromAggregateBucket(startTime = start, avgBpm = 72)

        assertTrue(sample.time == start)
        assertTrue(sample.beatsPerMinute == 72L)
    }

    @Test
    fun `raw samples become five minute means at the bucket starts`() {
        val from = java.time.Instant.parse("2027-01-02T00:00:00Z")
        fun at(seconds: Long, bpm: Long) = HeartRateSample(from.plusSeconds(seconds), bpm, source = "x")
        val buckets = insightHeartRate(listOf(at(-1, 200), at(10, 60), at(299, 71), at(900, 90)), from)
        assertEquals(listOf(from to 66L, from.plusSeconds(900) to 90L), buckets.map { it.time to it.beatsPerMinute })
    }
}
