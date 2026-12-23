package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test
import tech.mmarca.healthcalculations.preferences.BiologicalSex
import tech.mmarca.healthcalculations.preferences.BodyProfile

class PlannerScreeningTest {

    private val today = LocalDate.of(2026, 6, 10)
    private val none = PlannerHealthAnswers(false, false, false, false, false)
    private val adult = BodyProfile(birthYear = 1990, weightKg = 80.0, heightCm = 180.0, sex = BiologicalSex.MALE)

    private fun screen(answers: PlannerHealthAnswers = none, profile: BodyProfile = adult) =
        PlannerScreening.screen(answers, profile, today)

    @Test
    fun `a healthy adult is allowed everything`() {
        val result = screen()
        assertEquals(ScreeningLevel.ALLOW, result.fasting.level)
        assertEquals(ScreeningLevel.ALLOW, result.weightLoss.level)
        assertEquals(ScreeningLevel.ALLOW, result.targets.level)
    }

    @Test
    fun `pregnancy breastfeeding and an eating disorder block everything`() {
        listOf(
            none.copy(pregnant = true),
            none.copy(breastfeeding = true),
            none.copy(eatingDisorderHistory = true),
        ).forEach { answers ->
            val result = screen(answers)
            assertEquals(ScreeningLevel.BLOCK, result.fasting.level)
            assertEquals(ScreeningLevel.BLOCK, result.targets.level)
        }
    }

    @Test
    fun `diabetes medication blocks fasting and warns on diet`() {
        listOf(none.copy(type1Diabetes = true), none.copy(insulinOrSulfonylurea = true)).forEach { answers ->
            val result = screen(answers)
            assertEquals(ScreeningLevel.BLOCK, result.fasting.level)
            assertEquals(ScreeningLevel.WARN, result.weightLoss.level)
            assertEquals(ScreeningLevel.WARN, result.targets.level)
        }
    }

    @Test
    fun `a birth year that may mean 17 blocks, and so does no birth year`() {
        assertEquals(
            setOf(ScreeningReason.UNDER_18),
            screen(profile = adult.copy(birthYear = 2008)).targets.reasons,
        )
        assertEquals(ScreeningLevel.ALLOW, screen(profile = adult.copy(birthYear = 2007)).targets.level)
        assertEquals(
            setOf(ScreeningReason.UNDER_18),
            screen(profile = adult.copy(birthYear = 2020)).targets.reasons,
        )
        assertEquals(
            setOf(ScreeningReason.AGE_UNKNOWN),
            screen(profile = adult.copy(birthYear = null)).targets.reasons,
        )
    }

    @Test
    fun `underweight blocks fasting and weight loss only`() {
        val result = screen(profile = adult.copy(weightKg = 55.0))
        assertEquals(ScreeningLevel.BLOCK, result.fasting.level)
        assertEquals(ScreeningLevel.BLOCK, result.weightLoss.level)
        assertEquals(ScreeningLevel.ALLOW, result.targets.level)
    }

    @Test
    fun `above the studied age warns`() {
        assertEquals(ScreeningLevel.WARN, screen(profile = adult.copy(birthYear = 1940)).targets.level)
    }

    @Test
    fun `without a weight or height nothing that could underfeed is allowed`() {
        val result = screen(profile = adult.copy(heightCm = null))
        assertEquals(setOf(ScreeningReason.BODY_SIZE_UNKNOWN), result.fasting.reasons)
        assertEquals(ScreeningLevel.BLOCK, result.weightLoss.level)
        assertEquals(ScreeningLevel.ALLOW, result.targets.level)
    }
}
