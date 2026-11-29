package fr.luteal.app.sync

import fr.luteal.core.data.datastore.SyncDataStore
import fr.luteal.core.data.datastore.UserPreferencesDataStore
import fr.luteal.core.data.local.SyncStateDao
import fr.luteal.core.model.SyncMode
import fr.luteal.core.model.UserRole
import fr.luteal.core.network.auth.SyncCredentialStore
import java.time.Clock
import java.time.Duration
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Triggers sync without the user asking: when the app is opened and
 * unlocked, a while after local edits, and on a periodic schedule. Only
 * active while [SyncMode.ONLINE_CLOUD] is on, an account is linked, and the
 * device is not a Duo partner (whose personal change log stays empty).
 * Local edits are detected from the dirty sync envelopes the repositories
 * already write, so the UI write path is untouched.
 *
 * Account changes (created, recovered, unlinked, server URL changed) are not
 * observed: the code making them calls [reconcile] once it is done.
 */
@Singleton
class AutoSyncCoordinator @Inject constructor(
    private val syncScheduler: SyncScheduler,
    private val userPreferencesDataStore: UserPreferencesDataStore,
    private val syncDataStore: SyncDataStore,
    private val syncStateDao: SyncStateDao,
    private val credentialStore: SyncCredentialStore,
    private val clock: Clock
) {
    private var scope: CoroutineScope? = null

    @Volatile
    private var lastAppOpenTriggerMillis: Long? = null

    /**
     * @param appInUse true while the app is in the foreground (process-wide,
     * so rotation does not count) and not behind the app lock.
     * @param appLockSettle how long [appInUse] must stay true before syncing;
     * the lock resolves asynchronously on start, so a stale "unlocked" from
     * the previous session must not trigger a sync.
     */
    fun start(
        scope: CoroutineScope,
        appInUse: Flow<Boolean>,
        appLockSettle: Duration = APP_LOCK_SETTLE
    ) {
        if (this.scope != null) return
        this.scope = scope

        // Also covers installs that already had sync on before this existed.
        scope.launch {
            userPreferencesDataStore.userPreferencesFlow
                .map { it.syncMode to it.userRole }
                .distinctUntilChanged()
                .collect { reconcileNow() }
        }

        scope.launch {
            var previous: Set<String>? = null
            syncStateDao.observeDirtyRevisions().collect { revisions ->
                val current = revisions.toSet()
                val seen = previous
                previous = current
                // The first emission is the state at startup, not an edit.
                // Edits left pending from before are pushed by the app-open
                // and periodic runs.
                if (seen != null && hasNewLocalChange(seen, current) && isTriggerAllowed()) {
                    syncScheduler.syncAfterLocalChange()
                }
            }
        }

        scope.launch {
            appInUse.distinctUntilChanged().collectLatest { inUse ->
                if (!inUse) return@collectLatest
                delay(appLockSettle.toMillis())
                syncOnAppOpenIfDue()
            }
        }
    }

    /** Schedules or cancels the automatic work to match the current account and mode. */
    fun reconcile() {
        scope?.launch { reconcileNow() }
    }

    private suspend fun reconcileNow() {
        if (isConfigured()) syncScheduler.schedulePeriodic() else syncScheduler.cancelAutomatic()
    }

    private suspend fun syncOnAppOpenIfDue() {
        if (!isTriggerAllowed()) return
        val now = clock.millis()
        val lastSynced = syncDataStore.syncPreferencesFlow.first().lastSyncedEpochMillis
        if (isAppOpenSyncDue(now, lastSynced, lastAppOpenTriggerMillis)) {
            lastAppOpenTriggerMillis = now
            syncScheduler.syncOnAppOpen()
        }
    }

    private suspend fun isConfigured(): Boolean {
        val preferences = userPreferencesDataStore.userPreferencesFlow.first()
        return shouldAutoSync(
            syncMode = preferences.syncMode,
            userRole = preferences.userRole,
            hasAccount = { hasAccount() }
        )
    }

    /** A terminal error pauses triggers; the periodic job stays and skips in the worker. */
    private suspend fun isTriggerAllowed(): Boolean =
        !syncDataStore.syncPreferencesFlow.first().autoSyncPaused && isConfigured()

    /** Keystore reads can block or throw; neither may reach the application scope. */
    private suspend fun hasAccount(): Boolean = withContext(Dispatchers.IO) {
        runCatching { credentialStore.load() != null }.getOrDefault(false)
    }

    internal companion object {
        val APP_LOCK_SETTLE: Duration = Duration.ofSeconds(2)

        /** [hasAccount] is lazy so offline mode never touches the Keystore. */
        suspend fun shouldAutoSync(
            syncMode: String,
            userRole: String,
            hasAccount: suspend () -> Boolean
        ): Boolean =
            syncMode == SyncMode.ONLINE_CLOUD.name &&
                userRole != UserRole.PARTNER_VIEWER.name &&
                hasAccount()

        /**
         * A push only removes revisions, so it never retriggers itself. A
         * conflict rebase during pull does add one, and that edit still needs
         * the follow-up push.
         */
        fun hasNewLocalChange(previous: Set<String>, current: Set<String>): Boolean =
            current.any { it !in previous }

        fun isAppOpenSyncDue(
            nowMillis: Long,
            lastSyncedMillis: Long?,
            lastTriggerMillis: Long?,
            minInterval: Duration = SyncScheduler.APP_OPEN_MIN_INTERVAL
        ): Boolean {
            val latest = listOfNotNull(lastSyncedMillis, lastTriggerMillis).maxOrNull() ?: return true
            return nowMillis - latest >= minInterval.toMillis()
        }
    }
}
