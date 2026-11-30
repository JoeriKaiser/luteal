package fr.luteal.app.sync

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import fr.luteal.app.R
import fr.luteal.core.data.datastore.SyncDataStore
import fr.luteal.core.data.datastore.UserPreferencesDataStore
import fr.luteal.core.model.SyncMode
import fr.luteal.core.model.UserRole
import fr.luteal.core.network.FolicularApiException
import fr.luteal.core.network.LegacyServerUnsupportedException
import fr.luteal.core.network.auth.SyncCredentialStore
import fr.luteal.core.network.crypto.UnsupportedRecordSchemaException
import fr.luteal.core.network.sync.CycleSyncEngine
import fr.luteal.core.network.sync.SyncAuthException
import fr.luteal.core.network.sync.SyncDatasetBlockedException
import fr.luteal.core.network.sync.SyncLock
import fr.luteal.core.network.sync.SyncPageIncomplete
import java.io.IOException
import java.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Background sync, run on demand or by [SyncScheduler]. Local writes never wait on this; it reconciles
 * Room with the server. It only does network work when the user has enabled
 * [SyncMode.ONLINE_CLOUD]; otherwise it is a no-op, so the offline app is
 * unaffected. All outcome state is written to [SyncDataStore] for the UI to
 * observe; no credentials are ever logged.
 */
@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted private val appContext: Context,
    @Assisted params: WorkerParameters,
    private val syncEngine: CycleSyncEngine,
    private val userPreferencesDataStore: UserPreferencesDataStore,
    private val syncDataStore: SyncDataStore,
    private val credentialStore: SyncCredentialStore,
    private val clock: Clock,
    private val syncLock: SyncLock
) : CoroutineWorker(appContext, params) {

    companion object {
        /** Transient failures (transport, 5xx) retry with backoff, then give up. */
        const val MAX_TRANSIENT_ATTEMPTS = 3

        /** Set by scheduled runs, which must never register a new account. */
        const val KEY_AUTOMATIC = "automatic"

        /** Pre-existing user-visible fallback; localised at render time upstream. */
        private const val GENERIC_SYNC_ERROR = "erreur de synchronisation"
    }

    override suspend fun doWork(): Result {
        val preferences = userPreferencesDataStore.userPreferencesFlow.first()
        if (preferences.syncMode != SyncMode.ONLINE_CLOUD.name) {
            // Offline mode: nothing to do. Keeps the offline path pristine.
            return Result.success()
        }
        if (!inputData.getBoolean(KEY_AUTOMATIC, false)) {
            return syncLock.mutex.withLock { syncLocked() }
        }
        // Automatic runs never register, never run on a partner device (it
        // has no personal records; Duo projections sync separately), stay
        // off after a terminal error, and skip when another sync is running.
        if (preferences.userRole == UserRole.PARTNER_VIEWER.name) return Result.success()
        if (syncDataStore.syncPreferencesFlow.first().autoSyncPaused) return Result.success()
        if (!hasAccount()) return Result.success()
        if (!syncLock.mutex.tryLock()) return Result.success()
        return try {
            syncLocked()
        } finally {
            syncLock.mutex.unlock()
        }
    }

    private suspend fun hasAccount(): Boolean = withContext(Dispatchers.IO) {
        runCatching { credentialStore.load() != null }.getOrDefault(false)
    }

    /**
     * Runs with [SyncLock] held, so the in-progress flag below always belongs
     * to the only sync running and is never cleared under another worker.
     */
    private suspend fun syncLocked(): Result {
        syncDataStore.setInProgress(true)
        return try {
            // Rejections/conflicts are surfaced through SyncDataStore and the
            // engine's local sync state; a completed pass is a success even
            // when some records were rejected by server-side validation.
            syncEngine.syncUnlocked()
            syncDataStore.recordSuccess(clock.millis())
            Result.success()
        } catch (ce: CancellationException) {
            // ExistingWorkPolicy.REPLACE cancels an in-flight worker whenever
            // a new sync is requested. Swallowing cancellation would corrupt
            // cooperative cancellation and strand the IN_PROGRESS flag.
            throw ce
        } catch (e: SyncDatasetBlockedException) {
            syncDataStore.recordError(appContext.getString(R.string.sync_error_dataset_blocked))
            syncDataStore.setAutoSyncPaused(true)
            Result.failure()
        } catch (e: UnsupportedRecordSchemaException) {
            syncDataStore.recordError(appContext.getString(R.string.sync_error_unsupported_schema))
            Result.failure()
        } catch (e: LegacyServerUnsupportedException) {
            syncDataStore.recordError(appContext.getString(R.string.sync_error_legacy_server))
            Result.failure()
        } catch (e: SyncPageIncomplete) {
            syncDataStore.recordError(appContext.getString(R.string.sync_error_incomplete))
            Result.failure()
        } catch (e: SyncAuthException) {
            // Terminal by design: credentials stay stored (the account code
            // is the only recovery credential); the user reconnects from
            // Settings. Never auto-clear or auto-re-register here.
            syncDataStore.recordError(appContext.getString(R.string.sync_error_auth_rejected))
            syncDataStore.setAutoSyncPaused(true)
            Result.failure()
        } catch (e: FolicularApiException) {
            if (e.status >= 500 && runAttemptCount < MAX_TRANSIENT_ATTEMPTS) {
                Result.retry()
            } else {
                syncDataStore.recordError(e.message ?: GENERIC_SYNC_ERROR)
                Result.failure()
            }
        } catch (e: IOException) {
            // Transport failure: transient by definition; backoff applies.
            if (runAttemptCount < MAX_TRANSIENT_ATTEMPTS) {
                Result.retry()
            } else {
                syncDataStore.recordError(e.message ?: GENERIC_SYNC_ERROR)
                Result.failure()
            }
        } catch (t: Exception) {
            syncDataStore.recordError(t.message ?: GENERIC_SYNC_ERROR)
            Result.failure()
        } finally {
            // recordSuccess/recordError already clear inProgress; this guards
            // against cancellation or an unexpected throw leaving the flag
            // stuck. NonCancellable because the job may already be cancelled.
            withContext(NonCancellable) { syncDataStore.setInProgress(false) }
        }
    }
}
