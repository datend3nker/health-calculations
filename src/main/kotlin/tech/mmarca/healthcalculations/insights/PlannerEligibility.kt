package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import tech.mmarca.healthcalculations.preferences.BodyProfile

/** What the user is asked before a planner starts. Every answer is required. */
data class PlannerHealthAnswers(
    val pregnant: Boolean,
    val breastfeeding: Boolean,
    val eatingDisorderHistory: Boolean,
    val type1Diabetes: Boolean,
    val insulinOrSulfonylurea: Boolean,
)

enum class ScreeningReason {
    PREGNANT,
    BREASTFEEDING,
    EATING_DISORDER_HISTORY,
    TYPE_1_DIABETES,
    INSULIN_OR_SULFONYLUREA,
    UNDER_18,
    AGE_UNKNOWN,
    UNDERWEIGHT,

    /** No usable weight or height, so underweight could not be checked. */
    BODY_SIZE_UNKNOWN,

    /** Older than the 19 to 78 years the energy equation was derived on. */
    ABOVE_STUDIED_AGE,
}

enum class ScreeningLevel { ALLOW, WARN, BLOCK }

data class ScreeningVerdict(val level: ScreeningLevel, val reasons: Set<ScreeningReason>)

/** [targets] covers any energy, protein or fibre target; [weightLoss] an energy deficit. */
data class PlannerEligibility(
    val fasting: ScreeningVerdict,
    val weightLoss: ScreeningVerdict,
    val targets: ScreeningVerdict,
)

/**
 * Who the planners are not for. Sources:
 * - Pregnancy, breastfeeding and eating disorders should not fast, and insulin or sulfonylureas
 *   risk hypoglycaemia when fasting: Grajower and Horne, Nutrients 2019;11:873,
 *   doi:10.3390/nu11040873 (expert opinion). That paper allows supervised fasting with diabetes;
 *   an app cannot supervise, so it blocks.
 * - Underweight is a body mass index under 18.5 (World Health Organization).
 * - The ages follow the 19 to 78 years of Mifflin et al., doi:10.1093/ajcn/51.2.241. A profile
 *   holds the birth year only, so an age under [MinAge] may still be 17 and is blocked.
 * - Without a weight and height, fasting and weight loss are blocked until they are given.
 * - Blocking every target (not only fasting) and warning rather than blocking a diet with
 *   diabetes are app heuristics.
 */
object PlannerScreening {
    const val MinAge = 19
    const val MaxStudiedAge = 78
    const val UnderweightBmi = 18.5

    fun screen(
        answers: PlannerHealthAnswers,
        profile: BodyProfile,
        today: LocalDate = LocalDate.now(),
    ): PlannerEligibility {
        val age = profile.ageYears(today)
        val birthYear = profile.birthYear
        val common = buildSet {
            if (answers.pregnant) add(ScreeningReason.PREGNANT)
            if (answers.breastfeeding) add(ScreeningReason.BREASTFEEDING)
            if (answers.eatingDisorderHistory) add(ScreeningReason.EATING_DISORDER_HISTORY)
            when {
                age != null && age < MinAge -> add(ScreeningReason.UNDER_18)
                // Under BodyProfile's youngest age there is a birth year and no age.
                age == null && birthYear != null && today.year - birthYear in 0 until MinAge ->
                    add(ScreeningReason.UNDER_18)
                age == null -> add(ScreeningReason.AGE_UNKNOWN)
            }
        }
        val medication = buildSet {
            if (answers.type1Diabetes) add(ScreeningReason.TYPE_1_DIABETES)
            if (answers.insulinOrSulfonylurea) add(ScreeningReason.INSULIN_OR_SULFONYLUREA)
        }
        val bodySize = setOfNotNull(bodySizeReason(profile))
        val older = setOfNotNull(
            ScreeningReason.ABOVE_STUDIED_AGE.takeIf { age != null && age > MaxStudiedAge },
        )
        return PlannerEligibility(
            fasting = verdict(block = common + medication + bodySize, warn = older),
            weightLoss = verdict(block = common + bodySize, warn = medication + older),
            targets = verdict(block = common, warn = medication + older),
        )
    }

    private fun bodySizeReason(profile: BodyProfile): ScreeningReason? {
        val weight = profile.weightKg?.takeIf { it.isFinite() && it > 0.0 }
        val heightM = profile.heightCm?.takeIf { it.isFinite() && it > 0.0 }?.let { it / 100.0 }
        if (weight == null || heightM == null) return ScreeningReason.BODY_SIZE_UNKNOWN
        return ScreeningReason.UNDERWEIGHT.takeIf { weight / (heightM * heightM) < UnderweightBmi }
    }

    private fun verdict(block: Set<ScreeningReason>, warn: Set<ScreeningReason>): ScreeningVerdict {
        val level = when {
            block.isNotEmpty() -> ScreeningLevel.BLOCK
            warn.isNotEmpty() -> ScreeningLevel.WARN
            else -> ScreeningLevel.ALLOW
        }
        return ScreeningVerdict(level, block + warn)
    }
}
