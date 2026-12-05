package fr.luteal.app.navigation

import fr.luteal.core.model.UserRole
import org.junit.Assert.assertEquals
import org.junit.Test

class VisibleDestinationsTest {

    @Test
    fun duoTabIsHiddenForTrackerWhenDisabled() {
        assertEquals(
            listOf(LutealDestination.TODAY, LutealDestination.JOURNAL, LutealDestination.SETTINGS),
            visibleDestinations(userRole = UserRole.PRIMARY_TRACKER, isDuoEnabled = false)
        )
    }

    @Test
    fun enabledDuoForTrackerKeepsTheOriginalOrder() {
        assertEquals(
            LutealDestination.entries.toList(),
            visibleDestinations(userRole = UserRole.PRIMARY_TRACKER, isDuoEnabled = true)
        )
    }

    @Test
    fun partnerRoleShowsOnlyDuoAndSettingsEvenWhenDuoFlagIsOff() {
        val expected = listOf(LutealDestination.DUO, LutealDestination.SETTINGS)
        assertEquals(expected, visibleDestinations(userRole = UserRole.PARTNER_VIEWER, isDuoEnabled = true))
        assertEquals(expected, visibleDestinations(userRole = UserRole.PARTNER_VIEWER, isDuoEnabled = false))
    }

    @Test
    fun defaultDestinationMatchesRole() {
        assertEquals(LutealDestination.TODAY, defaultDestination(UserRole.PRIMARY_TRACKER))
        assertEquals(LutealDestination.DUO, defaultDestination(UserRole.PARTNER_VIEWER))
    }
}
