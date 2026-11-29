package fr.luteal.app.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import fr.luteal.core.network.sync.SyncLock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Checks what [SyncScheduler] enqueues: automatic work stays on its own
 * unique names, waits for a network, and cancels cleanly.
 */
@RunWith(RobolectricTestRunner::class)
class SyncSchedulerTest {

    private lateinit var context: Context
    private lateinit var scheduler: SyncScheduler
    private val syncLock = SyncLock()

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        )
        scheduler = SyncScheduler(context, syncLock)
    }

    private fun workInfos(name: String): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get()

    private fun live(name: String): List<WorkInfo> =
        workInfos(name).filter { !it.state.isFinished }

    @Test
    fun periodicSyncRequiresNetworkAndUsesTheConfiguredInterval() {
        scheduler.schedulePeriodic()

        val info = live(SyncScheduler.PERIODIC_WORK_NAME).single()
        assertEquals(NetworkType.CONNECTED, info.constraints.requiredNetworkType)
        assertEquals(
            SyncScheduler.PERIODIC_INTERVAL.toMillis(),
            info.periodicityInfo?.repeatIntervalMillis
        )
    }

    @Test
    fun reschedulingPeriodicSyncKeepsOneJob() {
        scheduler.schedulePeriodic()
        scheduler.schedulePeriodic()

        assertEquals(1, live(SyncScheduler.PERIODIC_WORK_NAME).size)
    }

    @Test
    fun burstOfLocalChangesLeavesOneDelayedSync() {
        repeat(3) { scheduler.syncAfterLocalChange() }

        val pending = live(SyncScheduler.LOCAL_CHANGE_WORK_NAME)
        assertEquals(1, pending.size)
        assertEquals(WorkInfo.State.ENQUEUED, pending.single().state)
        assertTrue(pending.single().initialDelayMillis >= SyncScheduler.LOCAL_CHANGE_DEBOUNCE.toMillis())
    }

    @Test
    fun localChangeSyncDoesNotReplaceManualSync() {
        scheduler.syncNow()
        val manual = live(SyncScheduler.WORK_NAME).single().id

        scheduler.syncAfterLocalChange()
        scheduler.syncOnAppOpen()

        assertEquals(manual, live(SyncScheduler.WORK_NAME).single().id)
    }

    @Test
    fun appOpenSyncHasItsOwnUniqueWork() {
        scheduler.syncOnAppOpen()
        scheduler.syncOnAppOpen()

        assertEquals(1, live(SyncScheduler.APP_OPEN_WORK_NAME).size)
        assertTrue(live(SyncScheduler.WORK_NAME).isEmpty())
    }

    @Test
    fun cancelAutomaticStopsEveryAutomaticSyncButNotTheManualOne() {
        scheduler.syncNow()
        scheduler.schedulePeriodic()
        scheduler.syncAfterLocalChange()
        scheduler.syncOnAppOpen()

        scheduler.cancelAutomatic()

        assertTrue(live(SyncScheduler.PERIODIC_WORK_NAME).isEmpty())
        assertTrue(live(SyncScheduler.LOCAL_CHANGE_WORK_NAME).isEmpty())
        assertTrue(live(SyncScheduler.APP_OPEN_WORK_NAME).isEmpty())
        assertEquals(1, live(SyncScheduler.WORK_NAME).size)
    }

    @Test
    fun cancelAndJoinCancelsManualAndAutomaticWork() = runTest {
        scheduler.syncNow()
        scheduler.schedulePeriodic()
        scheduler.syncAfterLocalChange()
        scheduler.syncOnAppOpen()

        scheduler.cancelAndJoin()

        listOf(
            SyncScheduler.WORK_NAME,
            SyncScheduler.APP_OPEN_WORK_NAME,
            SyncScheduler.LOCAL_CHANGE_WORK_NAME,
            SyncScheduler.PERIODIC_WORK_NAME
        ).forEach { name ->
            assertTrue("$name still live", live(name).isEmpty())
            assertTrue("$name not cancelled", workInfos(name).all { it.state == WorkInfo.State.CANCELLED })
        }
    }

    @Test
    fun exclusiveBlockWaitsForARunningSyncToReleaseTheLock() = runTest {
        syncLock.mutex.lock()
        var ran = false

        val exclusive = async(start = CoroutineStart.UNDISPATCHED) {
            scheduler.cancelAndRunExclusive { ran = true }
        }
        repeat(5) { yield() }
        assertFalse(ran)

        syncLock.mutex.unlock()
        exclusive.await()

        assertTrue(ran)
        assertFalse(syncLock.mutex.isLocked)
    }
}
