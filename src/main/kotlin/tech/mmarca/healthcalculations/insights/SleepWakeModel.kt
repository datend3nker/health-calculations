package tech.mmarca.healthcalculations.insights

import kotlin.math.abs
import kotlin.math.exp
import tech.mmarca.healthcalculations.model.SleepMinuteKind

/**
 * Sleep or wake per minute of a Wear OS night: gradient-boosted trees over
 * [SleepWakeFeatures], trained on polysomnography nights of several devices
 * ([SleepWakeModelTrees] names the sets) and on copies of them with the heart rate, the
 * accelerometer or both thinned the way a Wear OS watch thins them in power
 * saving or without a grant. It replaced [SleepWakeScorer] in
 * [WearSleepEstimator]: with every sensor it agrees a little better with
 * the sleep lab, and it keeps working when the pulse has gaps or the
 * accelerometer drops minutes (power saving), where the Cole-Kripke scorer
 * loses the night. A night with no pulse at all is kept as long as the sleeper
 * turns now and then: only two hours still by [WearStateDetector]'s rule read as
 * a table.
 *
 * The watch's own evidence wins over the trees: a minute that was not worn
 * (absent, charging, off the body, or not worn by [WearStateDetector]) is a
 * gap, one with the screen in use is wake ([forcedAwake]).
 *
 * The trees are generated ([SleepWakeModelTrees]); how they are trained and
 * checked is in `sleep-wake` of Hale-MTU/sleep-models.
 */
object SleepWakeModel {

    /** A minute is wake when the trees give wake at least this probability. */
    const val WakeProbability = 0.5f

    /**
     * The wake probabilities are smoothed over this many minutes (a centred median, the night's
     * ends repeated) before the threshold. Sleep comes in long runs, so a lone flip is noise: on
     * the training sets' held-out nights this lifted the mean of per-night kappa from 0.530 to 0.554.
     */
    const val SmoothingMinutes = 11

    /** A centred running median of [SmoothingMinutes] values, the first and last values repeated at the ends. */
    internal fun smooth(probabilities: FloatArray): FloatArray {
        val half = SmoothingMinutes / 2
        val window = FloatArray(SmoothingMinutes)
        return FloatArray(probabilities.size) { index ->
            for (k in 0 until SmoothingMinutes) {
                window[k] = probabilities[(index + k - half).coerceIn(0, probabilities.lastIndex)]
            }
            window.sort()
            window[half]
        }
    }

    /** The watch's own evidence of wake: the screen in use, or the watch off the wrist or charging. */
    fun forcedAwake(grid: WearMinuteGrid, index: Int): Boolean =
        !grid.present[index] || grid.flags[index].isCharging || grid.flags[index].isOffBody ||
            grid.kinds[index] == SleepMinuteKind.AWAKE

    /** The probability of wake for each feature row ([SleepWakeFeatures.of]). */
    fun wakeProbabilities(features: Array<FloatArray>): FloatArray =
        FloatArray(features.size) { sigmoid(Forest.raw(features[it])) }

    /**
     * Sleep, wake or gap per grid minute, as [SleepWakeScorer.score] gives
     * them. [window] feeds the features that place a minute in the night.
     */
    fun labels(grid: WearMinuteGrid, wear: WearStates, window: SptWindowDetector.SptWindow?): CharArray {
        return labels(grid, wear, smoothedWake(grid, window))
    }

    /** The smoothed probability of wake per grid minute. */
    fun smoothedWake(grid: WearMinuteGrid, window: SptWindowDetector.SptWindow?): FloatArray =
        smooth(wakeProbabilities(SleepWakeFeatures.of(grid, window)))

    /** [smoothedWake] by the trees the naps are fitted to ([NapWakeModelTrees]). */
    internal fun napWake(grid: WearMinuteGrid): FloatArray = smooth(
        SleepWakeFeatures.of(grid, null).let { rows -> FloatArray(rows.size) { sigmoid(NapForest.raw(rows[it])) } },
    )

    /** [labels] from a [wake] series [smoothedWake] gave, for a caller that wants the probabilities too. */
    fun labels(grid: WearMinuteGrid, wear: WearStates, wake: FloatArray): CharArray {
        return CharArray(grid.size) { index ->
            when {
                !wear.isWorn(index) -> SleepLabels.Gap
                forcedAwake(grid, index) || wake[index] >= WakeProbability -> SleepLabels.Wake
                else -> SleepLabels.Sleep
            }
        }
    }

    private fun sigmoid(x: Double): Float = (1.0 / (1.0 + exp(-x))).toFloat()

    /** One LightGBM tree: internal nodes, then leaves; a child below zero is the leaf `-child - 1`. */
    internal class Tree(
        private val feature: IntArray,
        private val threshold: DoubleArray,
        private val decision: IntArray,
        private val left: IntArray,
        private val right: IntArray,
        private val leaf: DoubleArray,
    ) {
        fun value(row: FloatArray): Double {
            if (feature.isEmpty()) return leaf[0]
            var node = 0
            while (node >= 0) {
                node = if (goesLeft(node, row[feature[node]])) left[node] else right[node]
            }
            return leaf[-node - 1]
        }

        /** LightGBM's numerical decision, missing values included (`tree.h`, `NumericalDecision`). */
        private fun goesLeft(node: Int, raw: Float): Boolean {
            val type = decision[node]
            val missing = (type shr 2) and 3
            val defaultLeft = type and 2 != 0
            var value = raw.toDouble()
            if (value.isNaN() && missing != MissingNaN) value = 0.0
            if ((missing == MissingZero && abs(value) <= ZeroThreshold) || (missing == MissingNaN && value.isNaN())) {
                return defaultLeft
            }
            return value <= threshold[node]
        }

        private companion object {
            const val MissingZero = 1
            const val MissingNaN = 2
            const val ZeroThreshold = 1e-35
        }
    }

    /** The trees, parsed once from [SleepWakeModelTrees]. */
    internal object Forest : Trees(SleepWakeModelTrees.Trees.joinToString(""))

    internal object NapForest : Trees(NapWakeModelTrees.Trees.joinToString(""))

    internal open class Trees(text: String) {
        private val trees: List<Tree> = parse(text)

        fun raw(row: FloatArray): Double {
            require(row.size == SleepWakeFeatures.names.size) { "a row has ${row.size} features, the model ${SleepWakeFeatures.names.size}" }
            var sum = 0.0
            for (tree in trees) sum += tree.value(row)
            return sum
        }

        /** `tree;tree;...`, a tree `f,f,..|t,t,..|d,d,..|l,l,..|r,r,..|leaf,leaf,..` (empty node lists for a stump). */
        private fun parse(text: String): List<Tree> = text.split(';').filter { it.isNotEmpty() }.map { tree ->
            val part = tree.split('|')
            fun ints(at: Int) = if (part[at].isEmpty()) IntArray(0) else part[at].split(',').map { it.toInt() }.toIntArray()
            fun doubles(at: Int) = if (part[at].isEmpty()) DoubleArray(0) else part[at].split(',').map { it.toDouble() }.toDoubleArray()
            Tree(ints(0), doubles(1), ints(2), ints(3), ints(4), doubles(5))
        }
    }
}
