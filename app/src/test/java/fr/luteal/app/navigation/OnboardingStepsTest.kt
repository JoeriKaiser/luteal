package fr.luteal.app.navigation

import fr.luteal.core.model.UserRole
import org.junit.Assert.assertEquals
import org.junit.Test

class OnboardingStepsTest {

    @Test
    fun trackerOnboardingHasAllFiveSteps() {
        assertEquals(
            listOf(
                OnboardingStep.WELCOME,
                OnboardingStep.ROLE,
                OnboardingStep.FOCUS,
                OnboardingStep.AGE_BAND,
                OnboardingStep.PRIVACY
            ),
            onboardingStepsFor(UserRole.PRIMARY_TRACKER)
        )
    }

    @Test
    fun partnerOnboardingSkipsFocusAndAgeBand() {
        assertEquals(
            listOf(
                OnboardingStep.WELCOME,
                OnboardingStep.ROLE,
                OnboardingStep.PARTNER_PRIVACY
            ),
            onboardingStepsFor(UserRole.PARTNER_VIEWER)
        )
    }
}
