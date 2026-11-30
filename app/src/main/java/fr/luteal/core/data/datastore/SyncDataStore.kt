package fr.luteal.core.data.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private val Context.syncDataStore: DataStore<Preferences> by preferencesDataStore(name = "sync_preferences")

/**
 * Non-secret sync transport state. The pull cursor (an opaque server sequence
 * number), the dev base URL, and the last sync outcome live here. Credentials
 * (account code, device token) are NEVER stored here - they live in the
 * Keystore-backed [fr.luteal.core.network.auth.SyncCredentialStore].
 */
data class SyncPreferences(
    val cursor: Long = 0L,
    val baseUrl: String? = null,
    val deviceLabel: String? = null,
    val lastSyncedEpochMillis: Long? = null,
    val lastError: String? = null,
    val inProgress: Boolean = false,
    val datasetAccountId: String? = null,
    val boundBaseUrl: String? = null,
    /**
     * Set after a terminal error (rejected credentials, blocked dataset) so
     * automatic runs stop retrying until a manual sync, a recovery, or a
     * server URL change.
     */
    val autoSyncPaused: Boolean = false
)

@Singleton
class SyncDataStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private companion object {
        val CURSOR = longPreferencesKey("sync_cursor")
        val BASE_URL = stringPreferencesKey("sync_base_url")
        val DEVICE_LABEL = stringPreferencesKey("sync_device_label")
        val LAST_SYNCED = longPreferencesKey("sync_last_synced_epoch_millis")
        val LAST_ERROR = stringPreferencesKey("sync_last_error")
        val IN_PROGRESS = stringPreferencesKey("sync_in_progress")
        val DATASET_ACCOUNT_ID = stringPreferencesKey("sync_dataset_account_id")
        val BOUND_BASE_URL = stringPreferencesKey("sync_bound_base_url")
        val REVISION_MINUTE = longPreferencesKey("sync_revision_minute")
        val REVISION_COUNTER = longPreferencesKey("sync_revision_counter")
        val AUTO_SYNC_PAUSED = booleanPreferencesKey("sync_auto_paused")
    }

    val syncPreferencesFlow: Flow<SyncPreferences> = context.syncDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            SyncPreferences(
                cursor = preferences[CURSOR] ?: 0L,
                baseUrl = preferences[BASE_URL],
                deviceLabel = preferences[DEVICE_LABEL],
                lastSyncedEpochMillis = preferences[LAST_SYNCED],
                lastError = preferences[LAST_ERROR],
                inProgress = preferences[IN_PROGRESS]?.toBoolean() ?: false,
                datasetAccountId = preferences[DATASET_ACCOUNT_ID],
                boundBaseUrl = preferences[BOUND_BASE_URL],
                autoSyncPaused = preferences[AUTO_SYNC_PAUSED] ?: false
            )
        }

    suspend fun setCursor(cursor: Long): Unit = edit { it[CURSOR] = cursor }

    suspend fun setBaseUrl(baseUrl: String?): Unit = edit { preferences ->
        if (baseUrl.isNullOrBlank()) preferences.remove(BASE_URL) else preferences[BASE_URL] = baseUrl
    }


    /**
     * Persists the generated device label so it stays stable across syncs.
     * See [fr.luteal.core.network.auth.DeviceLabel] for why this is not the
     * hardware model.
     */
    suspend fun setDeviceLabel(label: String): Unit = edit { it[DEVICE_LABEL] = label }

    suspend fun setInProgress(inProgress: Boolean): Unit = edit { it[IN_PROGRESS] = inProgress.toString() }

    suspend fun recordSuccess(epochMillis: Long): Unit = edit { preferences ->
        preferences[LAST_SYNCED] = epochMillis
        preferences.remove(LAST_ERROR)
        preferences.remove(AUTO_SYNC_PAUSED)
        preferences[IN_PROGRESS] = false.toString()
    }

    suspend fun setAutoSyncPaused(paused: Boolean): Unit = edit { preferences ->
        if (paused) preferences[AUTO_SYNC_PAUSED] = true else preferences.remove(AUTO_SYNC_PAUSED)
    }

    suspend fun recordError(message: String): Unit = edit { preferences ->
        preferences[LAST_ERROR] = message
        preferences[IN_PROGRESS] = false.toString()
    }

    suspend fun setDatasetAccountId(accountId: String?): Unit = edit { preferences ->
        if (accountId.isNullOrBlank()) preferences.remove(DATASET_ACCOUNT_ID)
        else preferences[DATASET_ACCOUNT_ID] = accountId
    }

    suspend fun setBoundBaseUrl(baseUrl: String?): Unit = edit { preferences ->
        if (baseUrl.isNullOrBlank()) preferences.remove(BOUND_BASE_URL)
        else preferences[BOUND_BASE_URL] = baseUrl
    }

    suspend fun updateRevisionWatermark(block: (minuteEpochMillis: Long, counter: Int) -> Pair<Long, Int>): Pair<Long, Int> {
        var written = 0L to 0
        edit { preferences ->
            val currentMinute = preferences[REVISION_MINUTE] ?: 0L
            val currentCounter = (preferences[REVISION_COUNTER] ?: 0L).toInt()
            val next = block(currentMinute, currentCounter)
            preferences[REVISION_MINUTE] = next.first
            preferences[REVISION_COUNTER] = next.second.toLong()
            written = next
        }
        return written
    }

    suspend fun clear(): Unit = edit { it.clear() }

    private suspend fun edit(block: suspend (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        context.syncDataStore.edit(block)
    }
}
