package fr.luteal.core.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import fr.luteal.core.data.entity.SyncStateEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncStateDao {

    @Query("SELECT * FROM sync_state WHERE entityId = :entityId")
    suspend fun getState(entityId: String): SyncStateEntity?

    @Query("SELECT * FROM sync_state WHERE dirty = 1")
    suspend fun getDirtyStates(): List<SyncStateEntity>

    /**
     * Every local edit writes a fresh clientRev, so a new value means a new
     * edit. Rows waiting for the revision clock (`SyncRevisionClock.WAITING_CLOCK`)
     * cannot be pushed yet and are left out.
     */
    @Query("SELECT clientRev FROM sync_state WHERE dirty = 1 AND (lastPushError IS NULL OR lastPushError != 'waiting_clock')")
    fun observeDirtyRevisions(): Flow<List<String>>

    @Query("SELECT * FROM sync_state WHERE dirty = 1 AND entityType = :entityType")
    suspend fun getDirtyStatesByType(entityType: String): List<SyncStateEntity>

    @Query("SELECT * FROM sync_state")
    suspend fun getAllStates(): List<SyncStateEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: SyncStateEntity)

    /**
     * Clears the dirty flag only when the envelope still carries the
     * [clientRev] that was pushed. A concurrent local edit writes a fresh
     * clientRev, so it stays dirty and is pushed on a later pass.
     */
    @Query("UPDATE sync_state SET dirty = 0, lastPushError = NULL WHERE entityId = :entityId AND clientRev = :clientRev")
    suspend fun markCleanIfRev(entityId: String, clientRev: String): Int

    /**
     * Acknowledges a pushed tombstone by dropping the envelope row, but only
     * when the envelope still matches the pushed [clientRev]. If the record
     * was re-created mid-push, the newer dirty envelope survives.
     */
    @Query("DELETE FROM sync_state WHERE entityId = :entityId AND clientRev = :clientRev")
    suspend fun deleteIfRev(entityId: String, clientRev: String): Int

    @Query("UPDATE sync_state SET lastPushError = :detail WHERE entityId = :entityId")
    suspend fun markPushError(entityId: String, detail: String)

    @Query("UPDATE sync_state SET dirty = 0, lastPushError = :detail WHERE entityId = :entityId AND clientRev = :clientRev")
    suspend fun markRejectedIfRev(entityId: String, clientRev: String, detail: String): Int

    @Query("DELETE FROM sync_state WHERE entityId = :entityId")
    suspend fun delete(entityId: String)

    @Query("DELETE FROM sync_state")
    suspend fun deleteAll()
}
