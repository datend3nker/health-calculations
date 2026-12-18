package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import kotlin.math.roundToInt
import tech.mmarca.healthcalculations.model.WearSleepMinute

/** The window a night is estimated from: the evening before through the next early afternoon. */
fun sleepNightWindow(night: LocalDate, offset: ZoneOffset): Pair<Instant, Instant> = Pair(
    night.minusDays(1).atTime(NightWindowStart).toInstant(offset),
    night.atTime(NightWindowEnd).toInstant(offset),
)

/**
 * One night from the watch's minutes, as the phone and the watch both
 * compute it: the minutes in the night's window, the estimated session and
 * the resting heart rate. Pure.
 */
object WearNight {

    /** The rows inside the window of [night]. */
    fun minutesOf(minutes: List<WearSleepMinute>, night: LocalDate, offset: ZoneOffset): List<WearSleepMinute> {
        val (from, to) = sleepNightWindow(night, offset)
        return minutes.filter { !it.time.isBefore(from) && it.time.isBefore(to) }
    }

    /** The estimated night for [night], or null when the minutes hold no night. */
    fun estimate(minutes: List<WearSleepMinute>, night: LocalDate, offset: ZoneOffset): WearSleepEstimator.Night? =
        WearSleepEstimator.estimate(minutesOf(minutes, night, offset))

    /**
     * The numbers behind [night], as key and value in a fixed order: what the log of a
     * debug run shows. The same numbers [WearSleepEstimator.Night] holds, nothing recomputed.
     */
    fun reasons(night: WearSleepEstimator.Night): List<Pair<String, Any>> {
        val session = night.session
        return listOf(
            "bedTime" to night.bedTime.toEpochMilli(),
            "onset" to session.onset.toEpochMilli(),
            "end" to session.end.toEpochMilli(),
            "inProgress" to session.inProgress,
            "sleepMin" to session.sleepMinutes,
            "awakeMin" to session.awakeMinutes,
            "unknownMin" to session.unknownMinutes,
            "windowMin" to night.window.length,
            "windowSource" to night.window.source,
            "wornMin" to night.wornMinutes,
            "notWornMin" to night.notWornMinutes,
            "notWorn" to night.notWornReasons.entries.sortedByDescending { it.value }.joinToString(",") { "${it.key}:${it.value}" },
        )
    }

    /**
     * How much the watch recorded of the estimated session: the evidence behind the night, so a
     * number can later be weighed against it. A record of a night carries [DataQuality.describe].
     */
    fun dataQuality(minutes: List<WearSleepMinute>, night: WearSleepEstimator.Night): DataQuality {
        val session = night.session
        val inSession = minutes.filter { !it.time.isBefore(session.onset) && it.time.isBefore(session.end) }
        val span = maxOf(1, Duration.between(session.onset, session.end).toMinutes().toInt())
        val moving = inSession.count { it.sampleCount > 0 && !it.flags.isSparse }
        val pulse = inSession.count { it.heartRate != null }
        return DataQuality(
            sessionMinutes = span,
            movementShare = (moving.toFloat() / span).coerceAtMost(1f),
            pulseShare = (pulse.toFloat() / span).coerceAtMost(1f),
            pulseEveryMinutes = if (pulse == 0) null else (span.toFloat() / pulse).coerceAtLeast(1f),
            windowSource = night.window.source,
        )
    }

    /** The recording behind one night. Shares are of the session's minutes, 0 to 1. */
    data class DataQuality(
        val sessionMinutes: Int,
        val movementShare: Float,
        val pulseShare: Float,
        /** The spacing of the pulse samples over the session, or null with none. */
        val pulseEveryMinutes: Float?,
        val windowSource: SptWindowDetector.Source,
    ) {
        val level: Level
            get() = when {
                movementShare >= FULL_SHARE && pulseShare >= FULL_SHARE -> Level.FULL
                movementShare < THIN_MOVEMENT_SHARE || pulseShare < THIN_PULSE_SHARE -> Level.THIN
                else -> Level.REDUCED
            }

        /** One sentence for a record's notes: the level, what was recorded and what found the night. */
        fun describe(): String {
            val pulse = pulseEveryMinutes?.let { "a pulse about every ${it.roundToInt()} min" } ?: "no pulse"
            val found = when (windowSource) {
                SptWindowDetector.Source.ANGLE -> "the arm's movement"
                SptWindowDetector.Source.HEART_RATE -> "the heart rate"
                SptWindowDetector.Source.BOTH -> "the arm's movement and the heart rate"
                SptWindowDetector.Source.SLEEP_WAKE -> "the minutes scored as sleep"
            }
            return "Recording behind this estimate: ${level.name.lowercase()}; movement in ${(movementShare * 100).roundToInt()}% " +
                "of the minutes, $pulse; the night was found from $found."
        }
    }

    enum class Level { FULL, REDUCED, THIN }

    /** The resting heart rate of a finished night, or null while it runs or when too few minutes count. */
    fun restingHeartRate(minutes: List<WearSleepMinute>, night: WearSleepEstimator.Night): Int? {
        val session = night.session
        if (session.inProgress) return null
        return NocturnalRestingHeartRate.of(minutes, session.onset, session.end)
    }
}

private const val FULL_SHARE = 0.8f
/** Under a fifth of the minutes with movement, or a pulse less often than every half hour: thin. */
private const val THIN_MOVEMENT_SHARE = 0.2f
private const val THIN_PULSE_SHARE = 1f / 30

private val NightWindowStart: LocalTime = LocalTime.of(18, 0)
private val NightWindowEnd: LocalTime = LocalTime.of(14, 0)
