package tech.mmarca.healthcalculations.insights

import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalTime
import java.util.Collections

/**
 * A fasting plan: a daily eating window, or low-energy days in a week.
 *
 * Intermittent fasting is offered as one way to eat less, not as a better one.
 * In a network meta-analysis of 99 trials, time-restricted eating did not
 * differ meaningfully from continuous energy restriction in body weight; only
 * alternate-day fasting did, by 1.29 kg (Semnani-Azad et al., BMJ 2025;389:e082007,
 * doi:10.1136/bmj-2024-082007; its erratum, doi:10.1136/bmj.r1737, corrects an
 * author's affiliation only). Alternate-day, water-only and multi-day fasts are
 * not offered.
 */
sealed interface FastingPlan {
    /**
     * Eating from [eatingStart] until [eatingEnd] on the local clock, every day; the end may be
     * on the next day. The fast between them lasts [MinFastingHours] to [MaxFastingHours] hours,
     * both app heuristics: less is not a fast, and longer windows are left out on purpose.
     */
    data class DailyWindow(val eatingStart: LocalTime, val eatingEnd: LocalTime) : FastingPlan {
        init {
            require(isValid(eatingStart, eatingEnd)) { "fasting window out of range" }
        }

        /** Hours and minutes of eating on a day without a clock change. */
        val eatingLength: Duration get() = eatingLength(eatingStart, eatingEnd)

        val fastingLength: Duration get() = Duration.ofDays(1) - eatingLength

        /**
         * True when the eating window is under 8 hours. An observational study of 19,831 adults
         * found higher cardiovascular (not all-cause) mortality with a usual eating duration
         * under 8 h, taken from two diet recalls; it cannot show cause (Chen M et al.,
         * Diabetes Metab Syndr 2025, doi:10.1016/j.dsx.2025.103278).
         */
        val shortEatingWindow: Boolean get() = eatingLength < Duration.ofHours(ShortEatingWindowHours)

        companion object {
            const val MinFastingHours = 8L
            const val MaxFastingHours = 18L
            const val ShortEatingWindowHours = 8L

            fun isValid(eatingStart: LocalTime, eatingEnd: LocalTime): Boolean {
                val fasting = Duration.ofDays(1) - eatingLength(eatingStart, eatingEnd)
                return fasting >= Duration.ofHours(MinFastingHours) &&
                    fasting <= Duration.ofHours(MaxFastingHours)
            }

            /** The window, or null when the user's two times are outside the allowed range. */
            fun of(eatingStart: LocalTime, eatingEnd: LocalTime): DailyWindow? =
                if (isValid(eatingStart, eatingEnd)) DailyWindow(eatingStart, eatingEnd) else null

            private fun eatingLength(start: LocalTime, end: LocalTime): Duration {
                val length = Duration.between(start, end)
                return if (length.isNegative) length.plusDays(1) else length
            }
        }
    }

    /**
     * 5:2: one or two low-energy days a week, the others eaten normally. A low-energy day is not
     * a fast from all food, see [lowDayEnergyKcal]. The two days may not follow each other, an
     * app heuristic (Harvie's trial used consecutive ones).
     */
    class WeeklyLowDays(lowDays: Set<DayOfWeek>) : FastingPlan {
        /** A copy the caller cannot change, so a plan stays as it was checked. */
        val lowDays: Set<DayOfWeek> = Collections.unmodifiableSet(HashSet(lowDays))

        init {
            require(isValid(this.lowDays)) { "low-energy days not allowed" }
        }

        override fun equals(other: Any?): Boolean = other is WeeklyLowDays && other.lowDays == lowDays

        override fun hashCode(): Int = lowDays.hashCode()

        override fun toString(): String = "WeeklyLowDays($lowDays)"

        companion object {
            const val MaxLowDays = 2

            /**
             * The share of maintenance energy eaten on a low-energy day: the 75 % restriction of
             * Harvie et al., Int J Obes 2011;35:714, doi:10.1038/ijo.2010.171.
             */
            const val LowDayEnergyShare = 0.25

            fun isValid(lowDays: Set<DayOfWeek>): Boolean =
                lowDays.size in 1..MaxLowDays && lowDays.none { it.plus(1) in lowDays }

            /** The plan, or null when the chosen days are not allowed. */
            fun of(lowDays: Set<DayOfWeek>): WeeklyLowDays? =
                if (isValid(lowDays)) WeeklyLowDays(lowDays) else null

            fun lowDayEnergyKcal(maintenanceKcal: Double): Double = maintenanceKcal * LowDayEnergyShare
        }
    }
}

/** The plans offered by name; each is a starting point the user may edit. */
enum class FastingPreset(private val fastingHours: Long?) {
    TWELVE_TWELVE(12),
    FOURTEEN_TEN(14),
    SIXTEEN_EIGHT(16),
    FIVE_TWO(null),
    ;

    /**
     * The preset as a plan. [eatingStart] places a daily window; [lowDays] picks the 5:2 days.
     * The default times and days are app heuristics. Null when [lowDays] are not allowed.
     */
    fun plan(
        eatingStart: LocalTime = DefaultEatingStart,
        lowDays: Set<DayOfWeek> = setOf(DayOfWeek.MONDAY, DayOfWeek.THURSDAY),
    ): FastingPlan? {
        val hours = fastingHours ?: return FastingPlan.WeeklyLowDays.of(lowDays)
        return FastingPlan.DailyWindow(eatingStart, eatingStart.plusHours(24 - hours))
    }

    companion object {
        val DefaultEatingStart: LocalTime = LocalTime.of(10, 0)
    }
}
