package tech.mmarca.healthcalculations.insights

import kotlin.math.abs
import kotlin.math.exp
import tech.mmarca.healthcalculations.model.SleepMinuteKind

/**
 * Sleep or wake per minute of a Wear OS night: gradient-boosted trees over
 * [SleepWakeFeatures], trained on polysomnography nights of several devices
 * (DREAMT's Empatica E4, the Apple Watch of Walch 2019 and BIDSleep, the
 * GENEActiv of the Newcastle 2015 set) and on copies of them with the heart
 * rate, the accelerometer or both thinned the way a Wear OS watch thins them
 * in power saving or without a grant. It replaced [SleepWakeScorer] in
 * [WearSleepEstimator]: with every sensor it agrees a little better with the
 * sleep lab, and it keeps working when the pulse has gaps or the
 * accelerometer drops minutes (power saving), where the Cole-Kripke scorer
 * loses the night. A night with no pulse at all is still lost, but to
 * [WearStateDetector]: a still wrist without a pulse reads as a table.
 *
 * There is a forest per signal regime, chosen by what the night has: the
 * full one when the night has any accelerometer, and a pulse-only one when
 * it has none at all (a sensor that never delivered, not the holes of power
 * saving — a dedicated sparse forest for those was measured, trained on
 * degraded power-save copies, and did not beat the full forest's routing,
 * so it does not exist). Trained on the same features
 * with the movement columns missing, the pulse-only forest reads a
 * pulse-only night better than the full forest does; a movement-only
 * forest was measured and did not beat the full one's missing-pulse
 * routing, so it does not exist.
 * [SleepWakeFeatures] computes the same rows for every regime; the absent
 * signal's columns are NaN.
 *
 * The watch's own evidence wins over the trees: a minute that was not worn
 * (absent, charging, off the body, or not worn by [WearStateDetector]) is a
 * gap, one with the screen in use is wake ([forcedAwake]).
 *
 * The trees are generated ([SleepWakeModelTrees]); how they are trained and
 * checked is in `tools/sleep-model/README.md`.
 */
object SleepWakeModel {

    /** A minute is wake when the trees give wake at least this probability. */
    const val WakeProbability = 0.5f

    /** Which forest reads the night, by what its signals are. */
    enum class Regime { Full, PulseOnly }

    /** The watch's own evidence of wake: the screen in use, or the watch off the wrist or charging. */
    fun forcedAwake(grid: WearMinuteGrid, index: Int): Boolean =
        !grid.present[index] || grid.flags[index].isCharging || grid.flags[index].isOffBody ||
            grid.kinds[index] == SleepMinuteKind.AWAKE

    /** The regime for [grid]: whether its worn minutes carry accelerometer samples at all. */
    fun regime(grid: WearMinuteGrid): Regime {
        for (index in 0 until grid.size) {
            if (grid.present[index] && !grid.flags[index].isCharging && !grid.flags[index].isOffBody &&
                grid.sampleCount[index] > 0
            ) return Regime.Full
        }
        return Regime.PulseOnly
    }

    /** The probability of wake for each feature row ([SleepWakeFeatures.of]), read by [regime]'s forest. */
    fun wakeProbabilities(features: Array<FloatArray>, regime: Regime = Regime.Full): FloatArray =
        FloatArray(features.size) { sigmoid(forest(regime).raw(features[it])) }

    /**
     * Sleep, wake or gap per grid minute, as [SleepWakeScorer.score] gives
     * them. [window] feeds the features that place a minute in the night.
     */
    fun labels(grid: WearMinuteGrid, wear: WearStates, window: SptWindowDetector.SptWindow?): CharArray {
        val wake = wakeProbabilities(SleepWakeFeatures.of(grid, window), regime(grid))
        return CharArray(grid.size) { index ->
            when {
                !wear.isWorn(index) || !grid.present[index] || grid.flags[index].isCharging || grid.flags[index].isOffBody ->
                    SleepLabels.Gap
                grid.kinds[index] == SleepMinuteKind.AWAKE || wake[index] >= WakeProbability -> SleepLabels.Wake
                else -> SleepLabels.Sleep
            }
        }
    }

    private fun sigmoid(x: Double): Float = (1.0 / (1.0 + exp(-x))).toFloat()

    private fun forest(regime: Regime) = when (regime) {
        Regime.Full -> forest
        Regime.PulseOnly -> pulseOnlyForest
    }

    private val forest = Forest(SleepWakeModelTrees.Trees)

    /** The pulse-only forest, [forest]'s twin over the same features with the movement columns NaN. */
    private val pulseOnlyForest = Forest(SleepWakeModelTrees.TreesPulseOnly)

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

    /** One LightGBM forest: the trees, parsed once from a generated array ([SleepWakeModelTrees]). */
    private class Forest(treesText: Array<String>) {
        private val trees: List<Tree> = parse(treesText.joinToString(""))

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
