package tech.mmarca.healthcalculations.insights

import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.util.Collections
import java.util.Objects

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
    /** The two clock times of one day's eating window; the end may be on the next day. */
    data class EatingTimes(val start: LocalTime, val end: LocalTime)

    /**
     * Eating from [eatingStart] until [eatingEnd] on the local clock; the end may be on the next
     * day. A weekday in [days] has its own times instead. The fast a window leaves lasts
     * [MinFastingHours] to [MaxFastingHours] hours, both app heuristics: less is not a fast, and
     * longer windows are left out on purpose. Between two different days' windows see [isValidWeek].
     */
    class DailyWindow(
        val eatingStart: LocalTime,
        val eatingEnd: LocalTime,
        days: Map<DayOfWeek, EatingTimes> = emptyMap(),
    ) : FastingPlan {
        /** A copy the caller cannot change, so a plan stays as it was checked. */
        val days: Map<DayOfWeek, EatingTimes> = Collections.unmodifiableMap(HashMap(days))

        init {
            require(isValid(eatingStart, eatingEnd)) { "fasting window out of range" }
            require(isValidWeek(eatingStart, eatingEnd, this.days)) { "fasting week out of range" }
        }

        override fun equals(other: Any?): Boolean = other is DailyWindow &&
            other.eatingStart == eatingStart && other.eatingEnd == eatingEnd && other.days == days

        override fun hashCode(): Int = Objects.hash(eatingStart, eatingEnd, days)

        override fun toString(): String = "DailyWindow($eatingStart, $eatingEnd, $days)"

        /** The window that opens on [day]. */
        fun timesOn(day: DayOfWeek): EatingTimes = days[day] ?: EatingTimes(eatingStart, eatingEnd)

        /** The fast that [day]'s window leaves in a 24-hour day. */
        fun fastingLengthOn(day: DayOfWeek): Duration =
            timesOn(day).let { Duration.ofDays(1) - eatingLength(it.start, it.end) }

        /** Hours and minutes of eating on a day with the usual times and no clock change. */
        val eatingLength: Duration get() = eatingLength(eatingStart, eatingEnd)

        val fastingLength: Duration get() = Duration.ofDays(1) - eatingLength

        /**
         * True when the eating window is under 8 hours. An observational study of 19,831 adults
         * found higher cardiovascular (not all-cause) mortality with a usual eating duration
         * under 8 h, taken from two diet recalls; it cannot show cause (Chen M et al.,
         * Diabetes Metab Syndr 2025, doi:10.1016/j.dsx.2025.103278).
         */
        val shortEatingWindow: Boolean
            get() = DayOfWeek.entries.any {
                fastingLengthOn(it) > Duration.ofHours(24 - ShortEatingWindowHours)
            }

        companion object {
            const val MinFastingHours = 8L
            const val MaxFastingHours = 18L
            const val ShortEatingWindowHours = 8L

            fun isValid(eatingStart: LocalTime, eatingEnd: LocalTime): Boolean {
                val fasting = Duration.ofDays(1) - eatingLength(eatingStart, eatingEnd)
                return fasting >= Duration.ofHours(MinFastingHours) &&
                    fasting <= Duration.ofHours(MaxFastingHours)
            }

            /**
             * True when every day's window is [isValid], and from each day's closing to the next
             * day's opening the windows neither overlap nor leave more than [MaxFastingHours].
             * A shorter gap is allowed: it only comes from a later day opening earlier.
             */
            fun isValidWeek(
                eatingStart: LocalTime,
                eatingEnd: LocalTime,
                days: Map<DayOfWeek, EatingTimes>,
            ): Boolean {
                val usual = EatingTimes(eatingStart, eatingEnd)
                return DayOfWeek.entries.all { day ->
                    val today = days[day] ?: usual
                    val next = days[day.plus(1)] ?: usual
                    val opens = LocalDate.EPOCH.atTime(today.start)
                    val closes = opens + eatingLength(today.start, today.end)
                    val gap = Duration.between(closes, LocalDate.EPOCH.plusDays(1).atTime(next.start))
                    isValid(today.start, today.end) &&
                        gap > Duration.ZERO && gap <= Duration.ofHours(MaxFastingHours)
                }
            }

            /** The plan, or null when its times are outside the allowed range. */
            fun of(
                eatingStart: LocalTime,
                eatingEnd: LocalTime,
                days: Map<DayOfWeek, EatingTimes> = emptyMap(),
            ): DailyWindow? =
                if (isValid(eatingStart, eatingEnd) && isValidWeek(eatingStart, eatingEnd, days)) {
                    DailyWindow(eatingStart, eatingEnd, days)
                } else {
                    null
                }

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
