package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import tech.mmarca.healthcalculations.preferences.BiologicalSex
import tech.mmarca.healthcalculations.preferences.BodyProfile

enum class DietGoal { WEIGHT_LOSS, MUSCLE_GAIN, GENERAL_HEALTH }

/**
 * A starting guess of the physical activity level, the multiple of basal metabolic rate spent in
 * a day. The values are the worked examples of the three lifestyle classes (1.40–1.69,
 * 1.70–1.99, 2.00–2.40) of FAO/WHO/UNU, Human energy requirements, 2004, chapter 5. The report
 * applies them to its own basal rate equations; using them on Mifflin-St Jeor is an
 * approximation, which [AdaptiveExpenditure] replaces once there is data.
 */
enum class ActivityLevel(val factor: Double) {
    SEDENTARY(1.53),
    ACTIVE(1.76),
    VIGOROUS(2.25),
}

/** The user's own numbers; null keeps the suggestion. Weekly rate is a positive percentage. */
data class DietOverrides(
    val energyKcal: Double? = null,
    val proteinGrams: Double? = null,
    val fibreGrams: Double? = null,
    val weeklyRatePercent: Double? = null,
)

data class DietRequest(
    val goal: DietGoal,
    val activity: ActivityLevel,
    val answers: PlannerHealthAnswers,
    /** [ExpenditureEstimate.Measured.expenditureKcal]; replaces the formula's guess. */
    val measuredExpenditureKcal: Double? = null,
    /** With [exerciseKcalPerDay], checks energy availability. */
    val fatFreeMassKg: Double? = null,
    /** Mean daily energy spent in training, above rest. */
    val exerciseKcalPerDay: Double? = null,
    val overrides: DietOverrides = DietOverrides(),
)

enum class MaintenanceSource { FORMULA, MEASURED }

enum class DietWarning {
    /** The asked weekly rate was above the cap and was lowered to it. */
    RATE_CAPPED,

    /**
     * The computed energy was raised to the floor: a loss is slower than asked, a gain faster.
     * The floor comes before the rate cap; a gain it pushes past the cap also has
     * [RATE_ABOVE_CAP].
     */
    RAISED_TO_ENERGY_FLOOR,

    /** The energy is under the floor (the user's own, or a maintenance already under it). */
    BELOW_ENERGY_FLOOR,

    /** The energy changes weight faster than the cap (the user's own, or a floor's). */
    RATE_ABOVE_CAP,

    /** The user's energy is a deficit although weight loss is blocked for them. */
    DEFICIT_NOT_ADVISED,

    /** Energy availability under 30 kcal per kg fat-free mass. */
    LOW_ENERGY_AVAILABILITY,

    /** Energy availability from 30 to under 45: expected while losing fat, not for long. */
    REDUCED_ENERGY_AVAILABILITY,
    PROTEIN_BELOW_REFERENCE,
    PROTEIN_ABOVE_STUDIED,
    FIBRE_BELOW_REFERENCE,

    /** Measured and formula expenditure differ by over 30 %: check the food log. */
    MEASURED_FAR_FROM_FORMULA,

    /** The measured expenditure is implausible and was not used. */
    MEASURED_OUT_OF_RANGE,
}

sealed interface DietPlan {
    data class Blocked(val reasons: Set<ScreeningReason>) : DietPlan

    data class MissingInputs(val inputs: Set<BmrInput>) : DietPlan

    data class Targets(
        val energyKcal: Double,
        val maintenanceKcal: Double,
        val maintenanceSource: MaintenanceSource,
        val proteinGrams: Double,
        val fibreGrams: Double,
        /** Expected change in percent of body weight a week; negative is loss. */
        val weeklyRatePercent: Double,
        /** kcal per kg fat-free mass per day; null without both inputs. */
        val energyAvailability: Double?,
        val screening: Set<ScreeningReason>,
        val warnings: Set<DietWarning>,
    ) : DietPlan
}

/**
 * Daily energy, protein and fibre targets.
 *
 * Energy: maintenance is the measured expenditure, else Mifflin-St Jeor times [ActivityLevel].
 * The goal adds or removes the energy of the weekly weight change at
 * [AdaptiveExpenditure.KcalPerKgBodyWeight] (an approximation, for gain an app heuristic).
 * - Loss: at most 1 % of body weight a week; 0.5–1 % keeps muscle in lean dieting athletes
 *   (Helms et al., JISSN 2014;11:20, doi:10.1186/1550-2783-11-20). Default 0.5 %.
 * - Gain: 0.25–0.5 % a week for novice and intermediate lifters (Iraki et al., Sports
 *   2019;7:154, doi:10.3390/sports7070154). Default 0.25 %, at most 0.5 %.
 * - Floor: 1200 kcal (female) and 1500 kcal (male or unknown). NICE NG246 rec. 1.16.8 treats
 *   800–1200 kcal as low-energy diets needing a supervised programme; the male value is an app
 *   heuristic.
 * - Energy availability, (intake − exercise) / fat-free mass: 30 kcal/kg or less is low, about
 *   45 adequate. The IOC REDs consensus (Mountjoy et al., Br J Sports Med 2023;57:1073,
 *   doi:10.1136/bjsports-2023-106994, corrected 2024 in its figure 6) calls the 30 cut-off
 *   debated: it comes from short studies in sedentary women, and men's may be lower. The
 *   suggestion keeps at least 30.
 *
 * Protein, per kg body weight, with the weight capped at a body mass index of 30 (the cap is an
 * app heuristic):
 * - General: 0.83 g, the reference intake (EFSA Journal 2012;10:2557,
 *   doi:10.2903/j.efsa.2012.2557).
 * - Loss: 1.6 g, the top of the 1.2–1.6 g of Leidy et al., Am J Clin Nutr 2015;101:1320S,
 *   doi:10.3945/ajcn.114.084038.
 * - Gain: 1.6 g, where more stopped adding fat-free mass in resistance training; the break
 *   point was not significant (p = 0.079, 95 % CI 1.03–2.20) (Morton et al., Br J Sports Med
 *   2018;52:376, doi:10.1136/bjsports-2017-097608; its 2020 erratum is a competing interest).
 * - Above 3.1 g is flagged: the top of the range in Jäger et al., JISSN 2017;14:20,
 *   doi:10.1186/s12970-017-0177-8.
 *
 * Fibre: 25 g, the low end of the 25–29 g with the largest risk reductions (Reynolds et al.,
 * Lancet 2019;393:434, doi:10.1016/S0140-6736(18)31809-9).
 *
 * The user's overrides are taken as they are, with warnings; a blocked screening stays blocked.
 */
object DietTargetCalculator {
    const val DefaultLossRatePercent = 0.5
    const val MaxLossRatePercent = 1.0
    const val DefaultGainRatePercent = 0.25
    const val MaxGainRatePercent = 0.5
    const val FemaleEnergyFloorKcal = 1200.0
    const val EnergyFloorKcal = 1500.0
    const val LowEnergyAvailability = 30.0
    const val AdequateEnergyAvailability = 45.0
    const val GeneralProteinPerKg = 0.83
    const val TrainingProteinPerKg = 1.6
    const val MaxStudiedProteinPerKg = 3.1
    const val ProteinWeightCapBmi = 30.0
    const val FibreGrams = 25.0
    const val MeasuredDivergenceShare = 0.3

    /** A measured expenditure outside this is taken for a logging error (app heuristic). */
    val PlausibleExpenditureKcal = 800.0..8000.0

    fun plan(request: DietRequest, profile: BodyProfile, today: LocalDate = LocalDate.now()): DietPlan {
        val unusable = setOfNotNull(
            BmrInput.WEIGHT.takeIf { profile.weightKg?.let { !it.isFinite() || it <= 0.0 } != false },
            BmrInput.HEIGHT.takeIf { profile.heightCm?.let { !it.isFinite() || it <= 0.0 } != false },
        )
        val screening = PlannerScreening.screen(request.answers, profile, today)
        val verdict = if (request.goal == DietGoal.WEIGHT_LOSS) screening.weightLoss else screening.targets
        // The level alone will not do: the reasons also hold the warnings, and a missing body size
        // is asked for rather than reported as a block.
        val underweightLoss = request.goal == DietGoal.WEIGHT_LOSS &&
            ScreeningReason.UNDERWEIGHT in verdict.reasons
        if (screening.targets.level == ScreeningLevel.BLOCK || underweightLoss) {
            return DietPlan.Blocked(verdict.reasons)
        }
        val given = request.measuredExpenditureKcal
        val measured = given?.takeIf { it in PlausibleExpenditureKcal }
        if (unusable.isNotEmpty()) {
            val forFormula = if (measured == null) profile.bmrMissingInputs(today) else emptySet()
            return DietPlan.MissingInputs(forFormula + unusable)
        }

        val warnings = mutableSetOf<DietWarning>()
        if (given != null && measured == null) warnings += DietWarning.MEASURED_OUT_OF_RANGE
        // Sex is only needed where the formula has to give the maintenance; screening needs the age
        // either way, as it is what keeps under-18s out.
        val formula = profile.basalMetabolicRateKcal(today)?.let { it * request.activity.factor }
        val maintenance = measured ?: formula
            ?: return DietPlan.MissingInputs(profile.bmrMissingInputs(today))
        if (measured != null && formula != null && abs(measured - formula) > formula * MeasuredDivergenceShare) {
            warnings += DietWarning.MEASURED_FAR_FROM_FORMULA
        }
        val weight = profile.weightKg!!
        val energy = energy(request, profile, maintenance, warnings)
        // Also a suggestion: one kept at a maintenance that is itself under the floor.
        if (energy < energyFloor(request, profile.sex)) warnings += DietWarning.BELOW_ENERGY_FLOOR
        if (energy < maintenance && screening.weightLoss.level == ScreeningLevel.BLOCK) {
            warnings += DietWarning.DEFICIT_NOT_ADVISED
        }
        val availability = availability(request, energy)
        if (availability != null) warnings += availabilityWarnings(availability)
        return DietPlan.Targets(
            energyKcal = energy,
            maintenanceKcal = maintenance,
            maintenanceSource = if (measured != null) MaintenanceSource.MEASURED else MaintenanceSource.FORMULA,
            proteinGrams = protein(request, weight, profile.heightCm!!, warnings),
            fibreGrams = fibre(request, warnings),
            weeklyRatePercent = (energy - maintenance) * 7.0 / AdaptiveExpenditure.KcalPerKgBodyWeight /
                weight * 100.0,
            energyAvailability = availability,
            screening = verdict.reasons,
            warnings = warnings,
        )
    }

    private fun energy(
        request: DietRequest,
        profile: BodyProfile,
        maintenance: Double,
        warnings: MutableSet<DietWarning>,
    ): Double {
        val (defaultRate, maxRate) = when (request.goal) {
            DietGoal.WEIGHT_LOSS -> DefaultLossRatePercent to MaxLossRatePercent
            DietGoal.MUSCLE_GAIN -> DefaultGainRatePercent to MaxGainRatePercent
            DietGoal.GENERAL_HEALTH -> 0.0 to 0.0
        }
        val weight = profile.weightKg!!
        fun kcalPerDay(ratePercent: Double) =
            ratePercent / 100.0 * weight * AdaptiveExpenditure.KcalPerKgBodyWeight / 7.0

        val floor = energyFloor(request, profile.sex)
        val own = request.overrides.energyKcal?.takeIf { it.isFinite() && it > 0.0 }
        if (own != null) {
            val lossCap = kcalPerDay(MaxLossRatePercent)
            val gainCap = kcalPerDay(MaxGainRatePercent)
            if (maintenance - own > lossCap + 1.0 || own - maintenance > gainCap + 1.0) {
                warnings += DietWarning.RATE_ABOVE_CAP
            }
            return own
        }
        val asked = request.overrides.weeklyRatePercent?.takeIf { it.isFinite() && it >= 0.0 } ?: defaultRate
        if (request.goal != DietGoal.GENERAL_HEALTH && asked > maxRate) warnings += DietWarning.RATE_CAPPED
        val rate = min(asked, maxRate)
        val sign = if (request.goal == DietGoal.WEIGHT_LOSS) -1.0 else 1.0
        val computed = maintenance + sign * kcalPerDay(rate)
        if (computed >= floor) return computed
        // Only a gain may be raised above maintenance: a floor must not turn a diet into a surplus.
        val raised = if (request.goal == DietGoal.MUSCLE_GAIN) floor else min(floor, maintenance)
        if (raised > computed) warnings += DietWarning.RAISED_TO_ENERGY_FLOOR
        if (raised - maintenance > kcalPerDay(MaxGainRatePercent) + 1.0) warnings += DietWarning.RATE_ABOVE_CAP
        return max(computed, raised)
    }

    private fun energyFloor(request: DietRequest, sex: BiologicalSex?): Double {
        val bySex = if (sex == BiologicalSex.FEMALE) FemaleEnergyFloorKcal else EnergyFloorKcal
        val ffm = request.fatFreeMassKg?.takeIf { it.isFinite() && it > 0.0 } ?: return bySex
        val exercise = request.exerciseKcalPerDay?.takeIf { it.isFinite() && it >= 0.0 } ?: return bySex
        return max(bySex, exercise + LowEnergyAvailability * ffm)
    }

    private fun availability(request: DietRequest, energy: Double): Double? {
        val ffm = request.fatFreeMassKg?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val exercise = request.exerciseKcalPerDay?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        return (energy - exercise) / ffm
    }

    private fun availabilityWarnings(availability: Double): Set<DietWarning> = when {
        // The floor itself is exactly 30; rounding must not warn about it.
        availability < LowEnergyAvailability - 0.01 -> setOf(DietWarning.LOW_ENERGY_AVAILABILITY)
        availability < AdequateEnergyAvailability -> setOf(DietWarning.REDUCED_ENERGY_AVAILABILITY)
        else -> emptySet()
    }

    private fun protein(
        request: DietRequest,
        weightKg: Double,
        heightCm: Double,
        warnings: MutableSet<DietWarning>,
    ): Double {
        val heightM = heightCm / 100.0
        val reference = min(weightKg, ProteinWeightCapBmi * heightM * heightM)
        val own = request.overrides.proteinGrams?.takeIf { it.isFinite() && it >= 0.0 }
        if (own != null) {
            if (own < GeneralProteinPerKg * reference) warnings += DietWarning.PROTEIN_BELOW_REFERENCE
            if (own > MaxStudiedProteinPerKg * reference) warnings += DietWarning.PROTEIN_ABOVE_STUDIED
            return own
        }
        val perKg = if (request.goal == DietGoal.GENERAL_HEALTH) GeneralProteinPerKg else TrainingProteinPerKg
        return perKg * reference
    }

    private fun fibre(request: DietRequest, warnings: MutableSet<DietWarning>): Double {
        val own = request.overrides.fibreGrams?.takeIf { it.isFinite() && it >= 0.0 } ?: return FibreGrams
        if (own < FibreGrams) warnings += DietWarning.FIBRE_BELOW_REFERENCE
        return own
    }
}
