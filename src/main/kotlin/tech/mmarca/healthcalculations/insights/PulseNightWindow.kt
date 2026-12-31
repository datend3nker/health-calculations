package tech.mmarca.healthcalculations.insights

/**
 * The night's window from a pulse about once a minute and the steps, for [PulseNight].
 *
 * Every minute speaks for sleep or against it: a pulse under the middle of the wearer's own range for, one
 * over it against, by how far; steps against; a minute without a pulse hardly at all. The window is the
 * stretch whose minutes add up to the most (Kadane's maximum-sum stretch). So an hour the tracker lost the
 * pulse, a dream that raised it or a walk to the kitchen costs a night a little, and does not end it, as it
 * does where every minute must be low in itself ([SptWindowDetector.heartRateWindow], Posa and colleagues
 * 2022). A morning in bed with the pulse up again ends it all the same, and so do the steps of getting up.
 * Where the wearer is known to be awake, a minute speaks against as loud as one can, whatever the pulse:
 * in the first hour after an alarm, sitting still, it often stays as low as it was asleep.
 *
 * The method and its numbers are app heuristics, chosen on whole days with diaries (MMASH: Rossi and
 * colleagues 2020, doi:10.3390/data5040091) and on polysomnography nights with the day before (sleep-accel).
 * Pure and deterministic.
 */
object PulseNightWindow {

    data class Config(
        /** The wearer's range: from this share of the minutes with a pulse, sorted by it, to that one. */
        val lowQuantile: Float = 0.1f,
        val highQuantile: Float = 0.8f,
        /** Where in that range a pulse speaks neither for sleep nor against it. */
        val middle: Float = 0.5f,
        /** So many beats from there speak as loud as a minute can. */
        val fullBpm: Float = 4f,
        /** From so many steps a minute, over [stepMinutes], a minute speaks as loud as it can against. */
        val walkingSteps: Float = 1f,
        val stepMinutes: Int = 5,
        /** What a minute without a pulse adds: a tracker on its charger does not make the night longer. */
        val unknownMinute: Float = -0.05f,
        /** The pulse is a rolling median over so many minutes, drawn on a line across gaps up to [lineMinutes]. */
        val medianHalf: Int = 2,
        val lineMinutes: Int = 10,
        /** With fewer minutes with a pulse there is no range to speak of. */
        val minPulseMinutes: Int = 180,
        val minWindowMinutes: Int = 180,
    )

    /**
     * The window as indices `[first, last]` into [pulse], a rate a minute or NaN, with the [steps] of the same
     * minutes, and the minutes known to be [awake]. The night begins at [from] or later; what is before tells
     * the wearer's range. Null without one.
     */
    fun find(
        pulse: FloatArray,
        steps: FloatArray,
        from: Int,
        config: Config = Config(),
        awake: BooleanArray = BooleanArray(pulse.size),
    ): IntRange? {
        require(pulse.size == steps.size && pulse.size == awake.size) { "a pulse, steps and time awake for the same minutes" }
        val drawn = lined(pulse, config.lineMinutes)
        val rate = SptWindowDetector.rollingMedian(drawn, config.medianHalf).also { for (i in it.indices) if (drawn[i].isNaN()) it[i] = Float.NaN }
        if (rate.count { !it.isNaN() } < config.minPulseMinutes) return null
        val low = SptWindowDetector.percentile(rate, config.lowQuantile) ?: return null
        val high = SptWindowDetector.percentile(rate, config.highQuantile) ?: return null
        val middle = low + config.middle * (high - low)

        var best = 0f
        var found: IntRange? = null
        var sum = 0f
        var start = from
        for (index in from.coerceAtLeast(0) until pulse.size) {
            if (sum <= 0f) {
                sum = 0f
                start = index
            }
            sum += when {
                awake[index] -> -1f
                rate[index].isNaN() -> config.unknownMinute
                else -> ((middle - rate[index]) / config.fullBpm).coerceIn(-1f, 1f)
            }
            if (awake[index] || around(steps, index, config.stepMinutes) >= config.walkingSteps) sum -= 1f
            if (sum > best) {
                best = sum
                found = start..index
            }
        }
        return found?.takeIf { it.last - it.first + 1 >= config.minWindowMinutes }
    }

    /** [values] with the gaps of up to [longest] minutes between two of them drawn on a line. */
    private fun lined(values: FloatArray, longest: Int): FloatArray {
        val out = values.copyOf()
        var last = -1
        for (index in values.indices) {
            if (values[index].isNaN()) continue
            if (last >= 0 && index - last - 1 in 1..longest) {
                for (at in last + 1 until index) out[at] = values[last] + (values[index] - values[last]) * (at - last) / (index - last)
            }
            last = index
        }
        return out
    }

    /** The mean of [values] over the [span] minutes around [index]. */
    private fun around(values: FloatArray, index: Int, span: Int): Float {
        val minutes = maxOf(0, index - span / 2)..minOf(values.size - 1, index + span / 2)
        var sum = 0f
        for (at in minutes) sum += values[at]
        return sum / (minutes.last - minutes.first + 1)
    }
}
