package tech.mmarca.healthcalculations.signal

import kotlin.math.abs

/**
 * One cuff reading as the pairing needs it: when it was taken, in epoch milliseconds, and what the cuff
 * said. Collected for a later offline comparison with the pulse-wave features; nothing here estimates a
 * blood pressure.
 */
data class CuffReading(
    val atMillis: Long,
    val systolicMmHg: Int,
    val diastolicMmHg: Int,
    val pulseBpm: Int,
)

/**
 * One pulse-wave window as the pairing needs it: when it started, whether the wearer asked for it
 * ([onDemand], a 60 s window taken sitting still) or the watch's daytime log took it, and an [id] the
 * caller knows it by.
 */
data class PulseWaveSlot(
    val startMillis: Long,
    val onDemand: Boolean,
    val id: Long = startMillis,
) {
    /** The middle of the window, which is what a cuff reading's time is compared with. */
    val midMillis: Long
        get() = startMillis + (if (onDemand) CuffPulseWavePairing.ON_DEMAND_WINDOW_MILLIS else CuffPulseWavePairing.AUTOMATIC_WINDOW_MILLIS) / 2
}

/** A [cuff] reading and the [window] chosen for it, [distanceMillis] from its time. */
data class CuffPulseWavePair(
    val cuff: CuffReading,
    val window: PulseWaveSlot,
    val distanceMillis: Long,
)

/**
 * Where a calibration stands: how many pairs the newest calibration set holds, whether that is enough and
 * until when it holds. See [CuffPulseWavePairing.status].
 */
data class CalibrationStatus(
    val pairs: Int,
    val required: Int,
    val complete: Boolean,
    /** Thirty days after the newest pair, null with no pair. */
    val validUntilMillis: Long?,
    /** A complete set whose [validUntilMillis] has passed: new pairs are needed. */
    val expired: Boolean,
)

/**
 * Pairs a cuff reading with the pulse-wave window nearest to it in time, and says when a set of pairs is a
 * calibration. Pure; the thresholds are app heuristics, kept here in one place.
 *
 * A cuff reading takes the on-demand window within [ON_DEMAND_TOLERANCE_MILLIS] of it when there is one,
 * otherwise the automatic window within [AUTOMATIC_TOLERANCE_MILLIS]; the nearest in each case, by the
 * distance of the window's middle from the reading's time. A window pairs with one reading only, and the
 * readings are served oldest first, so a series of readings in a row each take their own window.
 *
 * A calibration point is 3 cuff readings (Lee et al. 2021, Clin Hypertens 27:4, doi:10.1186/s40885-020-00158-8:
 * "measure BP three times at least 2 min apart" during calibration). It is complete with [REQUIRED_PAIRS] pairs
 * inside [VALID_MILLIS] of the newest and holds for [VALID_MILLIS] after the newest pair; the 30 days and the
 * tolerances are app heuristics. The status checks only how far the pairs lie from the newest; it does not
 * enforce the 2 minutes between readings, so a complete status does not confirm that procedure was followed. The 10 pairs [CuffEstimateValidation.MIN_PAIRS] asks for are the validation's, not a calibration's.
 */
object CuffPulseWavePairing {

    /** The raw windows' lengths ([PulseWaveSlot.midMillis]). */
    const val AUTOMATIC_WINDOW_MILLIS = 30_000L
    const val ON_DEMAND_WINDOW_MILLIS = 60_000L

    const val ON_DEMAND_TOLERANCE_MILLIS = 10L * 60 * 1000
    const val AUTOMATIC_TOLERANCE_MILLIS = 30L * 60 * 1000

    const val REQUIRED_PAIRS = 3
    const val VALID_MILLIS = 30L * 24 * 60 * 60 * 1000

    /**
     * The pairs of the [cuffs] that have a window among [windows], oldest cuff first. A window in
     * [usedWindowIds] is taken already (by an earlier pairing) and is not offered; a cuff reading with
     * no window near enough is left out, to be paired when the window arrives.
     */
    fun pair(
        cuffs: List<CuffReading>,
        windows: List<PulseWaveSlot>,
        usedWindowIds: Set<Long> = emptySet(),
    ): List<CuffPulseWavePair> {
        val free = windows.filter { it.id !in usedWindowIds }.toMutableList()
        val pairs = ArrayList<CuffPulseWavePair>()
        for (cuff in cuffs.sortedBy { it.atMillis }) {
            val chosen = nearest(cuff, free, onDemand = true, ON_DEMAND_TOLERANCE_MILLIS)
                ?: nearest(cuff, free, onDemand = false, AUTOMATIC_TOLERANCE_MILLIS)
                ?: continue
            free.remove(chosen)
            pairs += CuffPulseWavePair(cuff, chosen, abs(chosen.midMillis - cuff.atMillis))
        }
        return pairs
    }

    private fun nearest(cuff: CuffReading, windows: List<PulseWaveSlot>, onDemand: Boolean, tolerance: Long): PulseWaveSlot? =
        windows.filter { it.onDemand == onDemand && abs(it.midMillis - cuff.atMillis) <= tolerance }
            .minByOrNull { abs(it.midMillis - cuff.atMillis) }

    /**
     * The status of [pairs] at [nowMillis]: the set is the pairs whose cuff time is within [VALID_MILLIS]
     * of the newest one; it is complete at [REQUIRED_PAIRS] and holds until the newest pair is [VALID_MILLIS] old.
     */
    fun status(pairs: List<CuffPulseWavePair>, nowMillis: Long): CalibrationStatus {
        val newest = pairs.maxOfOrNull { it.cuff.atMillis }
            ?: return CalibrationStatus(0, REQUIRED_PAIRS, complete = false, validUntilMillis = null, expired = false)
        val set = pairs.count { newest - it.cuff.atMillis <= VALID_MILLIS }
        val validUntil = newest + VALID_MILLIS
        val complete = set >= REQUIRED_PAIRS
        return CalibrationStatus(set, REQUIRED_PAIRS, complete, validUntil, expired = complete && nowMillis > validUntil)
    }
}
