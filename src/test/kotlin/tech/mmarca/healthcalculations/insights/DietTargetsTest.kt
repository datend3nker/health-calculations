package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.preferences.BiologicalSex
import tech.mmarca.healthcalculations.preferences.BodyProfile

class DietTargetsTest {

    private val today = LocalDate.of(2026, 6, 10)
    private val none = PlannerHealthAnswers(false, false, false, false, false)

    // Mifflin-St Jeor: 800 + 1125 - 180 + 5 = 1750 kcal.
    private val profile = BodyProfile(birthYear = 1990, weightKg = 80.0, heightCm = 180.0, sex = BiologicalSex.MALE)

    private fun request(goal: DietGoal) = DietRequest(goal, ActivityLevel.SEDENTARY, none)

    private fun targets(request: DietRequest, body: BodyProfile = profile) =
        DietTargetCalculator.plan(request, body, today) as DietPlan.Targets

    @Test
    fun `general health keeps maintenance`() {
        val result = targets(request(DietGoal.GENERAL_HEALTH))
        assertEquals(1750.0 * 1.53, result.energyKcal, 0.001)
        assertEquals(MaintenanceSource.FORMULA, result.maintenanceSource)
        assertEquals(0.83 * 80, result.proteinGrams, 0.001)
        assertEquals(25.0, result.fibreGrams, 0.0)
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun `loss and gain move energy by the weekly rate`() {
        val loss = targets(request(DietGoal.WEIGHT_LOSS))
        assertEquals(1750.0 * 1.53 - 440.0, loss.energyKcal, 0.001)
        assertEquals(-0.5, loss.weeklyRatePercent, 0.001)
        assertEquals(128.0, loss.proteinGrams, 0.001)
        assertEquals(0.25, targets(request(DietGoal.MUSCLE_GAIN)).weeklyRatePercent, 0.001)
    }

    @Test
    fun `the weekly rate is capped`() {
        val asked = request(DietGoal.WEIGHT_LOSS)
            .copy(activity = ActivityLevel.VIGOROUS, overrides = DietOverrides(weeklyRatePercent = 3.0))
        val result = targets(asked)
        assertEquals(-1.0, result.weeklyRatePercent, 0.001)
        assertTrue(DietWarning.RATE_CAPPED in result.warnings)
    }

    @Test
    fun `the suggestion does not go under the floor or into a surplus`() {
        val small = BodyProfile(birthYear = 1960, weightKg = 50.0, heightCm = 155.0, sex = BiologicalSex.FEMALE)
        val asked = request(DietGoal.WEIGHT_LOSS).copy(overrides = DietOverrides(weeklyRatePercent = 1.0))
        val result = targets(asked, small)
        assertEquals(1200.0, result.energyKcal, 0.001)
        assertTrue(DietWarning.RAISED_TO_ENERGY_FLOOR in result.warnings)
        val heavyTraining = targets(asked.copy(fatFreeMassKg = 40.0, exerciseKcalPerDay = 900.0), small)
        assertEquals(heavyTraining.maintenanceKcal, heavyTraining.energyKcal, 0.001)
        assertEquals(0.0, heavyTraining.weeklyRatePercent, 0.001)
    }

    @Test
    fun `training load raises the floor to 30 kcal per kg fat-free mass`() {
        val asked = request(DietGoal.WEIGHT_LOSS).copy(
            activity = ActivityLevel.VIGOROUS,
            fatFreeMassKg = 65.0,
            exerciseKcalPerDay = 1700.0,
            overrides = DietOverrides(weeklyRatePercent = 1.0),
        )
        val result = targets(asked)
        assertEquals(1700.0 + 30 * 65.0, result.energyKcal, 0.001)
        assertEquals(30.0, result.energyAvailability!!, 0.001)
        assertTrue(DietWarning.LOW_ENERGY_AVAILABILITY !in result.warnings)
        assertTrue(DietWarning.REDUCED_ENERGY_AVAILABILITY in result.warnings)
    }

    @Test
    fun `overrides are kept and warned about`() {
        val asked = request(DietGoal.WEIGHT_LOSS).copy(
            fatFreeMassKg = 65.0,
            exerciseKcalPerDay = 300.0,
            overrides = DietOverrides(energyKcal = 900.0, proteinGrams = 40.0, fibreGrams = 10.0),
        )
        val result = targets(asked)
        assertEquals(900.0, result.energyKcal, 0.0)
        assertEquals(40.0, result.proteinGrams, 0.0)
        assertEquals(10.0, result.fibreGrams, 0.0)
        assertEquals(
            setOf(
                DietWarning.BELOW_ENERGY_FLOOR,
                DietWarning.RATE_ABOVE_CAP,
                DietWarning.LOW_ENERGY_AVAILABILITY,
                DietWarning.PROTEIN_BELOW_REFERENCE,
                DietWarning.FIBRE_BELOW_REFERENCE,
            ),
            result.warnings,
        )
    }

    @Test
    fun `measured expenditure replaces the formula`() {
        val result = targets(request(DietGoal.GENERAL_HEALTH).copy(measuredExpenditureKcal = 4000.0))
        assertEquals(4000.0, result.energyKcal, 0.001)
        assertEquals(MaintenanceSource.MEASURED, result.maintenanceSource)
        assertTrue(DietWarning.MEASURED_FAR_FROM_FORMULA in result.warnings)
    }

    @Test
    fun `protein weight is capped at a body mass index of 30`() {
        val result = targets(request(DietGoal.WEIGHT_LOSS), profile.copy(weightKg = 130.0))
        assertEquals(1.6 * 30 * 1.8 * 1.8, result.proteinGrams, 0.001)
    }

    @Test
    fun `blocked and incomplete requests give no numbers`() {
        val pregnant = request(DietGoal.GENERAL_HEALTH).copy(answers = none.copy(pregnant = true))
        assertEquals(
            DietPlan.Blocked(setOf(ScreeningReason.PREGNANT)),
            DietTargetCalculator.plan(pregnant, profile, today),
        )
        assertEquals(
            DietPlan.MissingInputs(setOf(BmrInput.SEX)),
            DietTargetCalculator.plan(request(DietGoal.GENERAL_HEALTH), profile.copy(sex = null), today),
        )
    }

    @Test
    fun `an underweight user is warned when their own energy is a deficit`() {
        val asked = request(DietGoal.GENERAL_HEALTH).copy(overrides = DietOverrides(energyKcal = 1800.0))
        assertTrue(DietWarning.DEFICIT_NOT_ADVISED in targets(asked, profile.copy(weightKg = 55.0)).warnings)
    }

    @Test
    fun `an unusable body size is asked for`() {
        listOf(0.0, Double.NaN, null).forEach { weight ->
            assertEquals(
                DietPlan.MissingInputs(setOf(BmrInput.WEIGHT)),
                DietTargetCalculator.plan(request(DietGoal.WEIGHT_LOSS), profile.copy(weightKg = weight), today),
            )
        }
    }

    @Test
    fun `a measured expenditure needs no sex, an implausible one is not used`() {
        val measured = request(DietGoal.GENERAL_HEALTH).copy(measuredExpenditureKcal = 2500.0)
        assertEquals(2500.0, targets(measured, profile.copy(sex = null)).energyKcal, 0.001)
        val wild = targets(measured.copy(measuredExpenditureKcal = 1e9))
        assertEquals(MaintenanceSource.FORMULA, wild.maintenanceSource)
        assertTrue(DietWarning.MEASURED_OUT_OF_RANGE in wild.warnings)
    }

    @Test
    fun `a gain the floor pushes past the cap says so`() {
        val asked = request(DietGoal.MUSCLE_GAIN)
            .copy(measuredExpenditureKcal = 2000.0, fatFreeMassKg = 65.0, exerciseKcalPerDay = 1700.0)
        val result = targets(asked)
        assertEquals(3650.0, result.energyKcal, 0.001)
        assertTrue(DietWarning.RATE_ABOVE_CAP in result.warnings)
    }

    @Test
    fun `a warning beside a missing height still asks for the height`() {
        val asked = request(DietGoal.WEIGHT_LOSS)
            .copy(answers = none.copy(type1Diabetes = true), measuredExpenditureKcal = 2500.0)
        assertEquals(
            DietPlan.MissingInputs(setOf(BmrInput.HEIGHT)),
            DietTargetCalculator.plan(asked, profile.copy(heightCm = null, sex = null), today),
        )
    }

    @Test
    fun `a maintenance under the floor is flagged`() {
        val result = targets(request(DietGoal.GENERAL_HEALTH).copy(measuredExpenditureKcal = 1000.0))
        assertEquals(1000.0, result.energyKcal, 0.001)
        assertTrue(DietWarning.BELOW_ENERGY_FLOOR in result.warnings)
    }
}
