package fr.luteal.app.sync

import fr.luteal.app.sync.AutoSyncCoordinator.Companion.hasNewLocalChange
import fr.luteal.app.sync.AutoSyncCoordinator.Companion.isAppOpenSyncDue
import fr.luteal.app.sync.AutoSyncCoordinator.Companion.shouldAutoSync
import fr.luteal.core.model.SyncMode
import fr.luteal.core.model.UserRole
import java.time.Duration
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure decision rules; [AutoSyncCoordinatorFlowTest] covers the wiring. */
class AutoSyncCoordinatorTest {

    private val minInterval = Duration.ofMinutes(5)
    private val now = 10_000_000L
    private val tracker = UserRole.PRIMARY_TRACKER.name

    @Test
    fun `auto sync needs online mode and a linked account`() = runTest {
        assertTrue(shouldAutoSync(SyncMode.ONLINE_CLOUD.name, tracker) { true })
        assertFalse(shouldAutoSync(SyncMode.ONLINE_CLOUD.name, tracker) { false })
        assertFalse(shouldAutoSync(SyncMode.OFFLINE_LOCAL.name, tracker) { true })
        assertFalse(shouldAutoSync(SyncMode.OFFLINE_LOCAL.name, tracker) { false })
    }

    @Test
    fun `a partner device never auto syncs`() = runTest {
        assertFalse(shouldAutoSync(SyncMode.ONLINE_CLOUD.name, UserRole.PARTNER_VIEWER.name) { true })
    }

    @Test
    fun `offline mode and partner devices do not read credentials`() = runTest {
        assertFalse(shouldAutoSync(SyncMode.OFFLINE_LOCAL.name, tracker) { error("credentials read") })
        assertFalse(shouldAutoSync(SyncMode.ONLINE_CLOUD.name, UserRole.PARTNER_VIEWER.name) { error("credentials read") })
    }

    @Test
    fun `a new revision is a local change`() {
        assertTrue(hasNewLocalChange(setOf("a"), setOf("a", "b")))
        assertTrue(hasNewLocalChange(emptySet(), setOf("a")))
    }

    @Test
    fun `a re-edited record counts as a change`() {
        assertTrue(hasNewLocalChange(setOf("a"), setOf("a2")))
    }

    @Test
    fun `a push draining revisions does not retrigger`() {
        assertFalse(hasNewLocalChange(setOf("a", "b", "c"), setOf("b", "c")))
        assertFalse(hasNewLocalChange(setOf("a"), emptySet()))
        assertFalse(hasNewLocalChange(setOf("a"), setOf("a")))
    }

    @Test
    fun `first app open with no history syncs`() {
        assertTrue(isAppOpenSyncDue(now, lastSyncedMillis = null, lastTriggerMillis = null, minInterval))
    }

    @Test
    fun `reopening inside the window after a sync is skipped`() {
        val recent = now - minInterval.toMillis() + 1
        assertFalse(isAppOpenSyncDue(now, lastSyncedMillis = recent, lastTriggerMillis = null, minInterval))
    }

    @Test
    fun `a recent trigger counts even if that sync never finished`() {
        val longAgo = now - Duration.ofHours(3).toMillis()
        val recent = now - 1_000L
        assertFalse(isAppOpenSyncDue(now, lastSyncedMillis = longAgo, lastTriggerMillis = recent, minInterval))
    }

    @Test
    fun `reopening after the window syncs again`() {
        val atEdge = now - minInterval.toMillis()
        assertTrue(isAppOpenSyncDue(now, lastSyncedMillis = atEdge, lastTriggerMillis = atEdge, minInterval))
    }
}
