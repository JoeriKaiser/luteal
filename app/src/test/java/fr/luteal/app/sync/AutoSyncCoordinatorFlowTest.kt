package fr.luteal.app.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import fr.luteal.core.data.datastore.SyncDataStore
import fr.luteal.core.data.datastore.UserPreferencesDataStore
import fr.luteal.core.data.local.SyncStateDao
import fr.luteal.core.model.SyncMode
import fr.luteal.core.model.UserRole
import fr.luteal.core.network.auth.SyncCredentialStore
import fr.luteal.core.network.auth.SyncCredentials
import fr.luteal.core.network.sync.FakeCredentialStore
import fr.luteal.core.network.sync.FakeSyncStateDao
import fr.luteal.core.network.sync.SyncLock
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Drives a real [AutoSyncCoordinator] over real DataStores and records what
 * it asks the scheduler to do. [SyncSchedulerTest] covers what the scheduler
 * then enqueues; asserting on the shared test WorkManager here would also see
 * the coordinators that earlier Robolectric tests' LutealApp left running.
 */
@RunWith(RobolectricTestRunner::class)
class AutoSyncCoordinatorFlowTest {

    /** Mirrors the unique-work state the real scheduler would leave. */
    private class RecordingScheduler(context: Context) : SyncScheduler(context, SyncLock()) {
        @Volatile var periodicScheduled = false
        val appOpenRequests = AtomicInteger()
        val localChangeRequests = AtomicInteger()

        override fun schedulePeriodic() {
            periodicScheduled = true
        }

        override fun cancelAutomatic() {
            periodicScheduled = false
        }

        override fun syncOnAppOpen() {
            appOpenRequests.incrementAndGet()
        }

        override fun syncAfterLocalChange() {
            localChangeRequests.incrementAndGet()
        }

        override fun toString() =
            "periodic=$periodicScheduled appOpen=$appOpenRequests localChange=$localChangeRequests"
    }

    private lateinit var context: Context
    private lateinit var userPreferences: UserPreferencesDataStore
    private lateinit var syncDataStore: SyncDataStore
    private lateinit var scheduler: RecordingScheduler
    private lateinit var scope: CoroutineScope
    private val uncaught = CopyOnWriteArrayList<Throwable>()

    private val dirtyRevisions = MutableStateFlow<List<String>>(emptyList())
    private val appInUse = MutableStateFlow(false)
    private val credentialStore = FakeCredentialStore(
        SyncCredentials(
            accountId = "019832e0-6c14-7000-8000-0000000000aa",
            accountCode = "LTL-8K3FQ-Z2WNT-7HJMC-4XRDB",
            deviceToken = "ltok_test_token"
        )
    )
    private val syncStateDao: SyncStateDao = object : SyncStateDao by FakeSyncStateDao() {
        override fun observeDirtyRevisions(): Flow<List<String>> = dirtyRevisions
    }

    @Before
    fun setup() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        userPreferences = UserPreferencesDataStore(context).also { it.clear() }
        syncDataStore = SyncDataStore(context).also { it.clear() }
        scheduler = RecordingScheduler(context)
        scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error -> uncaught += error }
        )
    }

    @After
    fun tearDown() = runBlocking {
        scope.coroutineContext[Job]!!.cancelAndJoin()
        assertTrue("uncaught: $uncaught", uncaught.isEmpty())
    }

    private fun coordinator(credentials: SyncCredentialStore = credentialStore) =
        AutoSyncCoordinator(scheduler, userPreferences, syncDataStore, syncStateDao, credentials, Clock.systemUTC())

    private fun AutoSyncCoordinator.startForTest(settle: Duration = Duration.ZERO) = apply {
        start(scope, appInUse, appLockSettle = settle)
    }

    private fun goOnline(role: UserRole = UserRole.PRIMARY_TRACKER) = runBlocking {
        userPreferences.setUserRole(role.name)
        userPreferences.setSyncMode(SyncMode.ONLINE_CLOUD.name)
    }

    private fun eventually(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for: $what; $scheduler; uncaught=$uncaught")
            Thread.sleep(20)
        }
    }

    /** Gives the coordinator time to act, then checks it did not. */
    private fun stays(what: String, condition: () -> Boolean) {
        Thread.sleep(400)
        assertTrue("$what; $scheduler", condition())
    }

    @Test
    fun onlineTrackerWithAccountGetsThePeriodicJob() {
        goOnline()
        coordinator().startForTest()

        eventually("periodic job") { scheduler.periodicScheduled }
    }

    @Test
    fun switchingOfflineCancelsAutomaticWork() {
        goOnline()
        coordinator().startForTest()
        eventually("periodic job") { scheduler.periodicScheduled }

        runBlocking { userPreferences.setSyncMode(SyncMode.OFFLINE_LOCAL.name) }

        eventually("periodic cancelled") { !scheduler.periodicScheduled }
    }

    @Test
    fun partnerDeviceNeverSchedulesPersonalSync() {
        goOnline(role = UserRole.PARTNER_VIEWER)
        coordinator().startForTest()
        appInUse.value = true
        dirtyRevisions.value = listOf("a")

        stays("no automatic work") {
            !scheduler.periodicScheduled &&
                scheduler.appOpenRequests.get() == 0 &&
                scheduler.localChangeRequests.get() == 0
        }
    }

    @Test
    fun startupDirtyStateIsNotTreatedAsAnEdit() {
        dirtyRevisions.value = listOf("a")
        goOnline()
        coordinator().startForTest()
        eventually("periodic job") { scheduler.periodicScheduled }
        stays("no post-edit sync at startup") { scheduler.localChangeRequests.get() == 0 }

        dirtyRevisions.value = listOf("a", "b")

        eventually("post-edit sync") { scheduler.localChangeRequests.get() == 1 }
    }

    @Test
    fun pushDrainingRevisionsDoesNotRetrigger() {
        dirtyRevisions.value = listOf("a", "b")
        goOnline()
        coordinator().startForTest()
        eventually("periodic job") { scheduler.periodicScheduled }

        dirtyRevisions.value = listOf("b")

        stays("no post-edit sync after a push") { scheduler.localChangeRequests.get() == 0 }
    }

    @Test
    fun openingTheAppSyncsOncePerWindow() {
        goOnline()
        coordinator().startForTest()
        appInUse.value = true
        eventually("app-open sync") { scheduler.appOpenRequests.get() == 1 }

        appInUse.value = false
        appInUse.value = true

        stays("no second app-open sync inside the window") { scheduler.appOpenRequests.get() == 1 }
    }

    @Test
    fun appLockedBeforeTheSettleDelayDoesNotSync() {
        goOnline()
        coordinator().startForTest(settle = Duration.ofMillis(300))

        appInUse.value = true
        Thread.sleep(50)
        appInUse.value = false

        stays("no app-open sync behind the lock") { scheduler.appOpenRequests.get() == 0 }
    }

    @Test
    fun terminalErrorPauseStopsTriggersButKeepsThePeriodicJob() {
        runBlocking { syncDataStore.setAutoSyncPaused(true) }
        goOnline()
        coordinator().startForTest()
        eventually("periodic job") { scheduler.periodicScheduled }

        appInUse.value = true
        dirtyRevisions.value = listOf("a")

        stays("no triggered sync while paused") {
            scheduler.appOpenRequests.get() == 0 && scheduler.localChangeRequests.get() == 0
        }
        assertTrue(scheduler.periodicScheduled)
    }

    @Test
    fun reconcileAfterUnlinkCancelsAutomaticWork() {
        goOnline()
        val coordinator = coordinator().startForTest()
        eventually("periodic job") { scheduler.periodicScheduled }

        credentialStore.credentials = null
        coordinator.reconcile()

        eventually("periodic cancelled") { !scheduler.periodicScheduled }
    }

    @Test
    fun keystoreFailureDoesNotCrashTheScope() {
        val brokenStore = object : SyncCredentialStore by credentialStore {
            override fun load(): SyncCredentials? = throw IllegalStateException("keystore unavailable")
        }
        goOnline()
        coordinator(brokenStore).startForTest()
        appInUse.value = true

        stays("treated as no account") {
            uncaught.isEmpty() && !scheduler.periodicScheduled && scheduler.appOpenRequests.get() == 0
        }
        assertEquals(0, scheduler.localChangeRequests.get())
    }
}
