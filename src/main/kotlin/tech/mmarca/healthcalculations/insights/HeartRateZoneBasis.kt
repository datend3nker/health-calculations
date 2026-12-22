package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import tech.mmarca.healthcalculations.preferences.BodyProfile

/**
 * The maximum and the resting heart rate the [HeartRateZones] rest on.
 *
 * Maximum: the one the user entered (a measured maximum is what the ACSM
 * prefers over any formula); else [observedMaxBpm] when it is a real maximum
 * ([isObservedMaxHeartRateTrustworthy], which needs a resting rate); else the
 * age-predicted one ([ageMaxHeartRate]). Without any of them there is no basis.
 *
 * Resting: the one the user entered; else the measured [nightRestingBpm]. Either
 * makes the zones shares of the heart rate reserve (Karvonen et al. 1957, PMID 13470504), which the ACSM
 * prefers whenever a real resting rate is known, and lets a workout's VO2max
 * and training load be figured without one entered.
 */
object HeartRateZoneBasis {
    fun of(
        profile: BodyProfile,
        today: LocalDate = LocalDate.now(),
        observedMaxBpm: Int? = null,
        nightRestingBpm: Int? = null,
    ): HeartRateZones.Basis? {
        val normalized = profile.normalized(today)
        val resting = normalized.restingHeartRateBpm ?: nightRestingBpm
        val observed = observedMaxBpm?.takeIf { max ->
            resting != null && isObservedMaxHeartRateTrustworthy(max, resting)
        }
        val predicted = normalized.ageYears(today)?.let { age -> ageMaxHeartRate(age, normalized.sex).toInt() }
        val max = normalized.maxHeartRateBpm ?: observed ?: predicted ?: return null
        return HeartRateZones.Basis(max, resting)
    }
}
