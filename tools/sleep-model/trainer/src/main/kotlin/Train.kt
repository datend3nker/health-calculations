import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.random.Random
import tech.mmarca.healthcalculations.insights.EstimatedStage
import tech.mmarca.healthcalculations.insights.SleepEstimatorConfig
import tech.mmarca.healthcalculations.insights.SleepStageEstimator
import tech.mmarca.healthcalculations.insights.SleepWakeFeatures
import tech.mmarca.healthcalculations.insights.SleepWakeModel
import tech.mmarca.healthcalculations.insights.SleepWakeScorer
import tech.mmarca.healthcalculations.insights.WearStateDetector
import tech.mmarca.healthcalculations.insights.SptWindowDetector
import tech.mmarca.healthcalculations.insights.WearSleepEstimator
import tech.mmarca.healthcalculations.insights.WearMinuteGrid
import tech.mmarca.healthcalculations.model.SleepMinute
import tech.mmarca.healthcalculations.model.SleepMinuteKind
import tech.mmarca.healthcalculations.model.WearMinuteFlags
import tech.mmarca.healthcalculations.model.WearSleepMinute

// Truth / prediction classes: 0 wake, 1 light, 2 deep, 3 rem, -1 unscored
class Subject(val id: String, val rows: List<WearSleepMinute>, val truth: Map<Long, Int>)

fun opt(s: String): Int? = if (s == "-") null else s.toInt()

fun parseRow(line: String): WearSleepMinute {
    val f = line.split(' ')
    val bpm = opt(f[7]); val hsd = opt(f[8]); val zmin = opt(f[16]); val zmax = opt(f[17]); val zd = opt(f[18])
    return WearSleepMinute(
        time = Instant.ofEpochMilli(f[1].toLong()),
        zoneOffset = ZoneOffset.ofTotalSeconds(f[3].toInt()),
        kind = when (f[2]) { "R" -> SleepMinuteKind.RAW; "A" -> SleepMinuteKind.AWAKE; else -> SleepMinuteKind.UNMEASURABLE },
        flags = WearMinuteFlags(f[4].toInt()),
        sampleCount = f[5].toInt(),
        movement = f[6].toInt() / 10f,
        heartRate = bpm?.toFloat(),
        heartRateSd = hsd?.let { it / 10f },
        heartRateSamples = f[9].toInt(),
        meanG = FloatArray(3) { f[10 + it].toInt() / 1000f },
        sdG = FloatArray(3) { f[13 + it].toInt() / 1000f },
        zAngleMin = zmin?.toFloat(), zAngleMax = zmax?.toFloat(), zAngleDelta = zd?.let { it / 10f },
    )
}

fun truthOf(s: String) = when (s) { "W", "P" -> 0; "N1", "N2" -> 1; "N3" -> 2; "R" -> 3; else -> -1 }

fun load(dir: File): List<Subject> = dir.listFiles { f -> f.name.endsWith(".sm") }!!.sorted().mapNotNull { sm ->
    val lab = File(sm.path.removeSuffix(".sm") + ".lab")
    if (!lab.exists()) return@mapNotNull null
    val rows = sm.readLines().filter { it.startsWith("SM ") }.map(::parseRow)
    val truth = lab.readLines().filter { it.isNotBlank() }.associate { l -> l.split(' ').let { it[0].toLong() to truthOf(it[1]) } }
    Subject(sm.name.removeSuffix(".sm"), rows, truth)
}

class Result(val swKappa: Double, val stageKappa: Double, val acc: Double, val sens: Double, val spec: Double, val tstErr: Double, val found: Boolean)

fun kappa(cm: Array<LongArray>): Double {
    val k = cm.size; var n = 0L; var agree = 0L
    val row = LongArray(k); val col = LongArray(k)
    for (i in 0 until k) for (j in 0 until k) { n += cm[i][j]; row[i] += cm[i][j]; col[j] += cm[i][j]; if (i == j) agree += cm[i][j] }
    if (n == 0L) return 0.0
    val po = agree.toDouble() / n
    val pe = (0 until k).sumOf { row[it].toDouble() * col[it] } / n.toDouble() / n
    return if (pe >= 1.0) 0.0 else (po - pe) / (1 - pe)
}

fun evaluate(s: Subject, cfg: WearSleepEstimator.Config): Result {
    val night = runCatching { WearSleepEstimator.estimate(s.rows, cfg) }.getOrNull()
    val pred = HashMap<Long, Int>()
    night?.session?.stages?.forEach { span ->
        val c = when (span.stage) { EstimatedStage.AWAKE -> 0; EstimatedStage.LIGHT -> 1; EstimatedStage.DEEP -> 2; EstimatedStage.REM -> 3; EstimatedStage.UNKNOWN -> 1 }
        var m = span.start.toEpochMilli() / 60000 * 60000
        while (m < span.end.toEpochMilli()) { pred[m] = c; m += 60000 }
    }
    val sw = Array(2) { LongArray(2) }; val st = Array(4) { LongArray(4) }
    for ((m, t) in s.truth) {
        if (t < 0) continue
        val p = pred[m] ?: 0
        sw[if (t == 0) 0 else 1][if (p == 0) 0 else 1]++
        st[t][p]++
    }
    val n = sw.sumOf { it.sum() }.toDouble()
    val trueSleep = (sw[1][0] + sw[1][1]).toDouble(); val trueWake = (sw[0][0] + sw[0][1]).toDouble()
    return Result(
        kappa(sw), kappa(st), (sw[0][0] + sw[1][1]) / n,
        if (trueSleep > 0) sw[1][1] / trueSleep else 1.0, if (trueWake > 0) sw[0][0] / trueWake else 1.0,
        abs((sw[0][1] + sw[1][1]) - trueSleep), night != null,
    )
}

// ---- parameter space ----
class P(val name: String, val lo: Double, val hi: Double, val int: Boolean, val get: (WearSleepEstimator.Config) -> Double,
        val set: (WearSleepEstimator.Config, Double) -> WearSleepEstimator.Config)

fun wi(c: WearSleepEstimator.Config, f: (SptWindowDetector.Config) -> SptWindowDetector.Config) = c.copy(window = f(c.window))
fun sg(c: WearSleepEstimator.Config, f: (SleepEstimatorConfig) -> SleepEstimatorConfig) = c.copy(stages = f(c.stages))


val STAGE_PARAMS = listOf(
    P("stages.deviationScale", 0.5, 5.0, false, { it.stages.deviationScale.toDouble() }, { c, v -> sg(c) { it.copy(deviationScale = v.toFloat()) } }),
    P("stages.variabilityWeight", 0.0, 2.0, false, { it.stages.variabilityWeight.toDouble() }, { c, v -> sg(c) { it.copy(variabilityWeight = v.toFloat()) } }),
    P("stages.deepMovementPenalty", 0.0, 2.0, false, { it.stages.deepMovementPenalty.toDouble() }, { c, v -> sg(c) { it.copy(deepMovementPenalty = v.toFloat()) } }),
    P("stages.remMovementPenalty", 0.0, 2.0, false, { it.stages.remMovementPenalty.toDouble() }, { c, v -> sg(c) { it.copy(remMovementPenalty = v.toFloat()) } }),
    P("stages.deepPriorStart", -1.5, 1.5, false, { it.stages.deepPriorStart.toDouble() }, { c, v -> sg(c) { it.copy(deepPriorStart = v.toFloat()) } }),
    P("stages.deepPriorSlope", -3.0, 1.0, false, { it.stages.deepPriorSlope.toDouble() }, { c, v -> sg(c) { it.copy(deepPriorSlope = v.toFloat()) } }),
    P("stages.remPriorStart", -2.0, 1.0, false, { it.stages.remPriorStart.toDouble() }, { c, v -> sg(c) { it.copy(remPriorStart = v.toFloat()) } }),
    P("stages.remPriorSlope", -1.0, 3.0, false, { it.stages.remPriorSlope.toDouble() }, { c, v -> sg(c) { it.copy(remPriorSlope = v.toFloat()) } }),
    P("stages.deepThreshold", 0.0, 2.0, false, { it.stages.deepThreshold.toDouble() }, { c, v -> sg(c) { it.copy(deepThreshold = v.toFloat()) } }),
    P("stages.remThreshold", 0.0, 2.0, false, { it.stages.remThreshold.toDouble() }, { c, v -> sg(c) { it.copy(remThreshold = v.toFloat()) } }),
    P("stages.remLatencyMinutes", 0.0, 120.0, true, { it.stages.remLatencyMinutes.toDouble() }, { c, v -> sg(c) { it.copy(remLatencyMinutes = v.toInt()) } }),
    P("stages.lidsWeight", 0.0, 1.5, false, { it.stages.lidsWeight.toDouble() }, { c, v -> sg(c) { it.copy(lidsWeight = v.toFloat()) } }),
    P("stages.baselineHalf", 10.0, 120.0, true, { it.stages.baselineHalf.toDouble() }, { c, v -> sg(c) { it.copy(baselineHalf = v.toInt()) } }),
    P("stages.deviationHalf", 1.0, 10.0, true, { it.stages.deviationHalf.toDouble() }, { c, v -> sg(c) { it.copy(deviationHalf = v.toInt()) } }),
)

fun apply(base: WearSleepEstimator.Config, ps: List<P>, x: DoubleArray): WearSleepEstimator.Config =
    ps.indices.fold(base) { c, i -> ps[i].set(c, if (ps[i].int) Math.round(x[i]).toDouble() else x[i]) }

val pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors())

fun evalAll(subjects: List<Subject>, cfg: WearSleepEstimator.Config): List<Result> =
    subjects.map { s -> pool.submit<Result> { evaluate(s, cfg) } }.map { it.get() }

fun objective(rs: List<Result>, stage: Boolean) = if (stage) rs.map { it.stageKappa }.average() else rs.map { it.swKappa }.average()

/** Evolution strategy, (mu, lambda) with step adaptation; candidates evaluated in parallel across subjects. */
fun fit(train: List<Subject>, base: WearSleepEstimator.Config, ps: List<P>, stage: Boolean, gens: Int, seed: Int): WearSleepEstimator.Config {
    val rnd = Random(seed)
    val lo = DoubleArray(ps.size) { ps[it].lo }; val hi = DoubleArray(ps.size) { ps[it].hi }
    var best = DoubleArray(ps.size) { ps[it].get(base).coerceIn(lo[it], hi[it]) }
    // all subject-candidate pairs in one flat job list, so 16 threads stay busy
    fun score(xs: List<DoubleArray>): List<Double> {
        val futs: List<List<Future<Result>>> = xs.map { x -> val c = apply(base, ps, x); train.map { s -> pool.submit<Result> { evaluate(s, c) } } }
        return futs.map { fl -> objective(fl.map { it.get() }, stage) }
    }
    var bestScore = score(listOf(best))[0]
    var sigma = 0.15
    val lambda = 48
    for (g in 0 until gens) {
        val cands = List(lambda) { DoubleArray(ps.size) { i ->
            val mutate = rnd.nextDouble() < 0.4
            if (!mutate) best[i] else (best[i] + rnd.nextGaussian() * sigma * (hi[i] - lo[i])).coerceIn(lo[i], hi[i])
        } }
        val scores = score(cands)
        val bi = scores.indices.maxBy { scores[it] }
        if (scores[bi] > bestScore) { bestScore = scores[bi]; best = cands[bi]; sigma = minOf(0.3, sigma * 1.2) } else sigma = maxOf(0.01, sigma * 0.8)
        if (g % 10 == 0 || g == gens - 1) System.err.println("  gen $g obj=%.4f sigma=%.3f".format(bestScore, sigma))
    }
    return apply(base, ps, best)
}

fun Random.nextGaussian(): Double {
    var u: Double; var v: Double; var s: Double
    do { u = nextDouble() * 2 - 1; v = nextDouble() * 2 - 1; s = u * u + v * v } while (s >= 1 || s == 0.0)
    return u * kotlin.math.sqrt(-2 * kotlin.math.ln(s) / s)
}

fun report(tag: String, rs: List<Result>) {
    println("%-22s n=%3d found=%3d  SWkappa=%.3f acc=%.3f sens=%.3f spec=%.3f TSTerr=%5.1fmin  4stageKappa=%.3f".format(
        tag, rs.size, rs.count { it.found }, rs.map { it.swKappa }.average(), rs.map { it.acc }.average(),
        rs.map { it.sens }.average(), rs.map { it.spec }.average(), rs.map { it.tstErr }.average(), rs.map { it.stageKappa }.average()))
}

fun dump(c: WearSleepEstimator.Config) = STAGE_PARAMS.joinToString("\n") { p -> "  %-40s %s".format(p.name, if (p.int) p.get(c).toInt().toString() else "%.3f".format(p.get(c))) }

fun export(subjects: List<Subject>, out: File) {
    out.mkdirs()
    val noWindow = System.getenv("EST_NOWIN") != null
    for (s in subjects) {
        val grid = WearMinuteGrid.of(s.rows)
        val night = runCatching {
            if (noWindow) estimateNoWindow(s.rows, WearSleepEstimator.Config(stageModel = false))
            else WearSleepEstimator.estimate(s.rows, WearSleepEstimator.Config(stageModel = System.getenv("STAGE_MODEL") != "0"))
        }.getOrNull()
        val pred = HashMap<Long, Int>()
        night?.session?.stages?.forEach { span ->
            val c = when (span.stage) { EstimatedStage.AWAKE -> 0; EstimatedStage.LIGHT -> 1; EstimatedStage.DEEP -> 2; EstimatedStage.REM -> 3; EstimatedStage.UNKNOWN -> 1 }
            var m = span.start.toEpochMilli() / 60000 * 60000
            while (m < span.end.toEpochMilli()) { pred[m] = c; m += 60000 }
        }
        val on = if (night != null && grid != null) grid.timeAt(night.window.onset).toEpochMilli() else -1L
        val end = if (night != null && grid != null) grid.timeAt(night.window.end).toEpochMilli() else -1L
        File(out, s.id + ".kt").printWriter().use { w ->
            w.println("WIN $on $end")
            for (r in s.rows) { val m = r.time.toEpochMilli() / 60000 * 60000; w.println("$m ${pred[m] ?: 0}") }
        }
    }
}

/**
 * The model's own labels per minute, no session or stage rules: where the production export loses
 * against them, the window or the session logic is at fault, not the trees.
 */
fun exportLabels(subjects: List<Subject>, out: File) {
    out.mkdirs()
    for (s in subjects) {
        val grid = WearMinuteGrid.of(s.rows) ?: continue
        val wear = WearStateDetector.detect(grid, WearStateDetector.Config())
        val window = SptWindowDetector.detect(grid, wear, SptWindowDetector.Config())
        val labels = SleepWakeModel.labels(grid, wear, window)
        File(out, s.id + ".kt").printWriter().use { w ->
            w.println("WIN -1 -1")
            for ((i, r) in s.rows.withIndex()) {
                val m = r.time.toEpochMilli() / 60000 * 60000
                w.println("$m ${if (labels[i] == 'W') 0 else 1}")
            }
        }
    }
}

/**
 * The production estimate with the detected window ignored: the model's own sleep block marks the
 * night, as the no-window path does. For the diagnosis of how much the window costs in power save,
 * where the angle behind it is sparse. The stage trees stay out; sleep or wake is the question.
 */
fun estimateNoWindow(rows: List<WearSleepMinute>, cfg: WearSleepEstimator.Config): WearSleepEstimator.Night? {
    val grid = WearMinuteGrid.of(rows) ?: return null
    val wear = WearStateDetector.detect(grid, cfg.wear)
    if (wear.wornMinutes < cfg.window.minWornMinutes) return null
    val labels = SleepWakeModel.labels(grid, wear, null)
    val minutes = List(grid.size) { index ->
        val kind = when {
            !wear.isWorn(index) -> SleepMinuteKind.UNMEASURABLE
            grid.kinds[index] == SleepMinuteKind.AWAKE -> SleepMinuteKind.AWAKE
            else -> SleepMinuteKind.RAW
        }
        val bpm = grid.heartRate[index]
        SleepMinute(grid.timeAt(index), kind, grid.movement[index], if (bpm.isNaN()) null else bpm)
    }
    val ruled = SleepStageEstimator.estimateWindow(minutes, labels, 0, grid.size, cfg.stages) ?: return null
    val window = SptWindowDetector.SptWindow(
        grid.indexOf(ruled.onset) ?: 0,
        grid.indexOf(ruled.end.minusSeconds(1))?.plus(1) ?: grid.size,
        SptWindowDetector.Source.SLEEP_WAKE,
    )
    return WearSleepEstimator.Night(ruled, window, grid.timeAt(window.onset), grid.timeAt(window.end),
        wear.wornMinutes, wear.notWornMinutes, wear.reasonCounts)
}

/**
 * The old rule-based pipeline: [SleepWakeScorer] (Cole-Kripke with the volatility and the pulse)
 * for sleep or wake, the rule stages, no trees — what the estimator did before the trained model
 * took over. Same export format as [export], for the old-vs-new comparison in the README.
 */
fun exportOld(subjects: List<Subject>, out: File) {
    out.mkdirs()
    for (s in subjects) {
        val grid = WearMinuteGrid.of(s.rows)
        val night = runCatching {
            val g = WearMinuteGrid.of(s.rows) ?: return@runCatching null
            val cfg = WearSleepEstimator.Config(stageModel = false)
            val wear = WearStateDetector.detect(g, cfg.wear)
            if (wear.wornMinutes < cfg.window.minWornMinutes) return@runCatching null
            val detected = SptWindowDetector.detect(g, wear, cfg.window)
            val labels = SleepWakeScorer.score(g, wear)
            val minutes = List(g.size) { index ->
                val kind = when {
                    !wear.isWorn(index) -> SleepMinuteKind.UNMEASURABLE
                    g.kinds[index] == SleepMinuteKind.AWAKE -> SleepMinuteKind.AWAKE
                    else -> SleepMinuteKind.RAW
                }
                val bpm = g.heartRate[index]
                SleepMinute(g.timeAt(index), kind, g.movement[index], if (bpm.isNaN()) null else bpm)
            }
            val from = detected?.onset ?: 0
            val to = detected?.end ?: g.size
            SleepStageEstimator.estimateWindow(minutes, labels, from, to, cfg.stages)
        }.getOrNull()
        val pred = HashMap<Long, Int>()
        night?.stages?.forEach { span ->
            val c = when (span.stage) { EstimatedStage.AWAKE -> 0; else -> 1 }
            var m = span.start.toEpochMilli() / 60000 * 60000
            while (m < span.end.toEpochMilli()) { pred[m] = c; m += 60000 }
        }
        File(out, s.id + ".kt").printWriter().use { w ->
            w.println("WIN -1 -1")
            for (r in s.rows) { val m = r.time.toEpochMilli() / 60000 * 60000; w.println("$m ${pred[m] ?: 0}") }
        }
    }
}

/** The model's inputs per grid minute, as health-calculations computes them: `ms f1 f2 ...`, NaN as "nan". */
fun features(subjects: List<Subject>, out: File) {
    out.mkdirs()
    val jobs = subjects.map { s ->
        pool.submit {
            val grid = WearMinuteGrid.of(s.rows) ?: return@submit
            val wear = WearStateDetector.detect(grid, WearStateDetector.Config())
            val window = SptWindowDetector.detect(grid, wear, SptWindowDetector.Config())
            val rows = SleepWakeFeatures.of(grid, window)
            File(out, s.id + ".feat").printWriter().use { w ->
                w.println("ms awake " + SleepWakeFeatures.names.joinToString(" "))
                for (i in 0 until grid.size) {
                    if (!grid.present[i]) continue
                    val awake = if (SleepWakeModel.forcedAwake(grid, i)) 1 else 0
                    w.println("${grid.timeAt(i).toEpochMilli()} $awake " + rows[i].joinToString(" ") { if (it.isNaN()) "nan" else it.toString() })
                }
            }
        }
    }
    jobs.forEach { it.get() }
}

fun main(args: Array<String>) {
    val subjects = load(File(args[0]))
    if (args.getOrNull(1) == "export") { export(subjects, File(args[2])); pool.shutdown(); return }
    if (args.getOrNull(1) == "export-old") { exportOld(subjects, File(args[2])); pool.shutdown(); return }
    if (args.getOrNull(1) == "export-labels") { exportLabels(subjects, File(args[2])); pool.shutdown(); return }
    if (args.getOrNull(1) == "diag") {
        // why a night has or has no session: the wear verdicts, the window and the estimate
        for (s in subjects.take(args.getOrNull(2)?.toInt() ?: 10)) {
            val grid = WearMinuteGrid.of(s.rows) ?: continue
            val wear = WearStateDetector.detect(grid, WearStateDetector.Config())
            val window = SptWindowDetector.detect(grid, wear, SptWindowDetector.Config())
            val night = WearSleepEstimator.estimate(s.rows)
            println("${s.id} grid=${grid.size} notWorn=${wear.reasonCounts} window=$window session=${night?.session?.let { "${it.onset}..${it.end}" }}")
        }
        pool.shutdown(); return
    }
    if (args.getOrNull(1) == "features") { features(subjects, File(args[2])); pool.shutdown(); return }
    val gens = args.getOrNull(1)?.toInt() ?: 120
    val folds = 5
    println("subjects ${subjects.size}, gens $gens")
    val default = WearSleepEstimator.Config()
    report("default/all", evalAll(subjects, default))

    val shuffled = subjects.shuffled(Random(7))
    val testDefault = ArrayList<Result>(); val testFit = ArrayList<Result>()
    for (k in 0 until folds) {
        val test = shuffled.filterIndexed { i, _ -> i % folds == k }
        val train = shuffled.filterIndexed { i, _ -> i % folds != k }
        // sleep/wake is SleepWakeModel's, trained in Python (train_sleepwake.py); only the stages are fitted here
        System.err.println("fold $k: stages")
        val c2 = fit(train, default, STAGE_PARAMS, true, gens, 200 + k)
        val rd = evalAll(test, default); val rf = evalAll(test, c2)
        report("fold $k default", rd); report("fold $k fitted", rf)
        testDefault += rd; testFit += rf
    }
    println("=== held-out (5-fold CV by subject) ===")
    report("default", testDefault); report("fitted", testFit)

    System.err.println("final fit on all")
    val f2 = fit(subjects, default, STAGE_PARAMS, true, gens, 2)
    report("final/all (in-sample)", evalAll(subjects, f2))
    println("=== default ===\n" + dump(default))
    println("=== final ===\n" + dump(f2))
    pool.shutdown()
}
