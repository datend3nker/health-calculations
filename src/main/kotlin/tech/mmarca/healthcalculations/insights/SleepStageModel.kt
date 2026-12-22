package tech.mmarca.healthcalculations.insights

import java.nio.ByteBuffer
import java.util.Base64

/**
 * The stages of a night from gradient-boosted trees, in place of [SleepStageEstimator]'s rules.
 * The sleep window, sleep and wake, and the wear state stay the rules'; the trees decide, per
 * worn minute of the night, deep, light, REM or awake.
 *
 * Trained on polysomnography-labelled nights (sleep-accel: Walch et al. 2019, SLEEP 42(12),
 * doi:10.1093/sleep/zsz180; DREAMT: Wang, Yang, Shetty & Dunn, PhysioNet, version 2.2.0) whose
 * raw acceleration ran through the watch's own minute aggregation. Two models:
 * - [SleepStageTreesMotion]: movement, arm angle and heart rate, for a night with movement.
 * - [SleepStageTreesHeart]: heart rate alone, for a night without it.
 * Each heart rate feature is ranked within the night, so the trees read "high for this night",
 * not a pulse in beats per minute: that is what carries a model across people and devices.
 * Checked against Samsung Health's stages on one wearer's Galaxy Watch nights (Cohen's kappa
 * 0.48 with movement over 3 held-out nights, 0.40 heart rate only over 28, against 0.28-0.30 for the rules).
 * Evidence: Walch's data are Apple Watch (PSG, Sleep 2019;42:zsz180, PMID 31579900); the PSG labels distinguish wake, N1, N2, N3 and
 * REM, but the paper's classifier was evaluated on three classes (wake, NREM, REM), not the four here; heart-rate and autonomic features carry the 4-stage accuracy (Altini and Kinnunen, Sensors 2021;21:4302,
 * doi:10.3390/s21134302); consumer watches reach kappa 0.4-0.6 against PSG (Lee et al., JMIR mHealth uHealth
 * 2023;11:e50983, PMID 37917155), so the stages are estimates. The kappa above is agreement with Samsung Health, not accuracy.
 * The thresholds below (when a night counts as having movement or a pulse) are app heuristics.
 */
object SleepStageModel {

    /** At least this share of the night's worn minutes with accelerometer samples picks the movement model. App heuristic. */
    private const val MOTION_SHARE = 0.5

    /** Fewer worn minutes with a pulse than this share leaves the night to the rules. App heuristic. */
    private const val PULSE_SHARE = 0.3

    private val motion by lazy { Trees.decode(SleepStageTreesMotion.DATA) }
    private val heart by lazy { Trees.decode(SleepStageTreesHeart.DATA) }

    /**
     * The stage of each minute in `[onset, end)` of [grid]; a minute that is not [known] (not worn)
     * stays [EstimatedStage.UNKNOWN]; the trees' minutes run through [SleepStageSmoothing]. Null when the night has too little heart rate for the trees.
     */
    fun stages(grid: WearMinuteGrid, onset: Int, end: Int, known: BooleanArray): Array<EstimatedStage>? {
        require(end > onset && known.size == end - onset) { "known must cover the night" }
        val worn = known.count { it }
        if (worn == 0) return null
        var pulsed = 0
        var moved = 0
        for (offset in known.indices) {
            if (!known[offset]) continue
            if (grid.hasPulse(onset + offset)) pulsed++
            if (grid.sampleCount[onset + offset] > 0) moved++
        }
        if (pulsed < PULSE_SHARE * worn) return null
        val features = SleepStageFeatures.of(
            SleepStageFeatures.Input(
                movement = grid.movement,
                heartRate = grid.heartRate,
                heartRateSd = grid.heartRateSd,
                zAngleDelta = grid.zAngleDelta,
                zAngleMin = grid.zAngleMin,
                zAngleMax = grid.zAngleMax,
            ),
            onset,
            end,
            known,
        )
        val withMotion = moved >= MOTION_SHARE * worn
        return SleepStageSmoothing.smooth(classify(features, known, withMotion))
    }

    /** Per-minute stages from [features] (rows `[0, end - onset)`), the movement model or the heart rate one. */
    internal fun classify(features: SleepStageFeatures, known: BooleanArray, withMotion: Boolean): Array<EstimatedStage> {
        val trees = if (withMotion) motion else heart
        val columns = if (withMotion) SleepStageFeatures.MOTION_COLUMNS else SleepStageFeatures.HEART_COLUMNS
        val row = DoubleArray(columns.size)
        return Array(known.size) { offset ->
            if (!known[offset]) return@Array EstimatedStage.UNKNOWN
            for (i in columns.indices) row[i] = features.value(columns[i], offset)
            CLASSES[argmax(trees.raw(row))]
        }
    }

    /** The trees' raw scores for one row, for the parity test. */
    internal fun raw(features: SleepStageFeatures, offset: Int, withMotion: Boolean): DoubleArray {
        val columns = if (withMotion) SleepStageFeatures.MOTION_COLUMNS else SleepStageFeatures.HEART_COLUMNS
        val row = DoubleArray(columns.size) { features.value(columns[it], offset) }
        return (if (withMotion) motion else heart).raw(row)
    }

    private fun argmax(values: DoubleArray): Int {
        var best = 0
        for (i in 1 until values.size) if (values[i] > values[best]) best = i
        return best
    }

    /** The classes in the trees' order. */
    private val CLASSES = arrayOf(EstimatedStage.DEEP, EstimatedStage.LIGHT, EstimatedStage.REM, EstimatedStage.AWAKE)

    /**
     * The decoded trees: per class a baseline, then rounds of one tree per class. A node is inner
     * (a feature, a threshold, where a missing value goes, the right child; the left child is the
     * next node) or a leaf (a value), as scikit-learn's HistGradientBoostingClassifier keeps them.
     */
    private class Trees(
        private val classes: Int,
        private val baseline: DoubleArray,
        private val roots: IntArray,
        private val feature: IntArray,
        private val missingLeft: BooleanArray,
        private val value: DoubleArray,
        private val right: IntArray,
    ) {
        fun raw(row: DoubleArray): DoubleArray {
            val scores = baseline.copyOf()
            for ((tree, root) in roots.withIndex()) {
                var node = root
                while (feature[node] >= 0) {
                    val x = row[feature[node]]
                    val left = if (x.isNaN()) missingLeft[node] else x <= value[node]
                    node = if (left) node + 1 else root + right[node]
                }
                scores[tree % classes] += value[node]
            }
            return scores
        }

        companion object {
            private const val LEAF = 0xFF

            fun decode(data: String): Trees {
                val buffer = ByteBuffer.wrap(Base64.getDecoder().decode(data))
                val classes = buffer.get().toInt() and 0xFF
                val rounds = buffer.short.toInt() and 0xFFFF
                buffer.get() // feature count, checked by the parity test
                val baseline = DoubleArray(classes) { buffer.double }
                val roots = IntArray(rounds * classes)
                val feature = ArrayList<Int>()
                val missingLeft = ArrayList<Boolean>()
                val value = ArrayList<Double>()
                val right = ArrayList<Int>()
                for (tree in roots.indices) {
                    roots[tree] = feature.size
                    var open = 1 // nodes of this tree still to read: a tree is complete when none are
                    while (open > 0) {
                        val kind = buffer.get().toInt() and 0xFF
                        open--
                        if (kind == LEAF) {
                            feature += -1
                            missingLeft += false
                            value += buffer.double
                            right += 0
                        } else {
                            feature += kind
                            missingLeft += buffer.get().toInt() != 0
                            value += buffer.double
                            right += buffer.short.toInt() and 0xFFFF
                            open += 2
                        }
                    }
                }
                return Trees(
                    classes,
                    baseline,
                    roots,
                    feature.toIntArray(),
                    missingLeft.toBooleanArray(),
                    value.toDoubleArray(),
                    right.toIntArray(),
                )
            }
        }
    }
}
