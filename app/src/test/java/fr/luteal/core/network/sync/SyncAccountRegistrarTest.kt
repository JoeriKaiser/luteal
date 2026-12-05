package fr.luteal.core.network.sync

import fr.luteal.core.data.datastore.UserPreferences
import fr.luteal.core.data.repository.UserRepository
import fr.luteal.core.model.DuoSharingField
import fr.luteal.core.model.SyncMode
import fr.luteal.core.model.UserProfile
import fr.luteal.core.model.UserRole
import fr.luteal.core.network.LegacyServerUnsupportedException
import fr.luteal.core.network.RegisterV2Result
import fr.luteal.core.network.auth.AuthVersion
import fr.luteal.core.network.crypto.AccountCodeV2
import fr.luteal.core.network.crypto.RecordCrypto
import fr.luteal.core.network.crypto.RecordSealer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class SyncAccountRegistrarTest {

    @Test
    fun `registerV2 stores v2 credentials, binds dataset, and enables online sync`() = runTest {
        val credentialStore = FakeCredentialStore()
        val cursorStore = FakeCursorStore(baseUrl = "https://sync.example")
        val api = FakeApiClient().apply {
            registerV2Result = RegisterV2Result(
                accountId = "acct-v2-1",
                authVersion = AuthVersion.V2,
                deviceToken = "tok-1"
            )
        }
        val userRepo = RecordingUserRepository()
        val registrar = SyncAccountRegistrar(
            credentialStore = credentialStore,
            apiClientFactory = FolicularApiClientFactory { api },
            cursorStore = cursorStore,
            recordSealer = RecordSealer(credentialStore),
            userRepository = userRepo
        )

        val code = AccountCodeV2.generate()
        val creds = registrar.registerV2(code)

        assertEquals("acct-v2-1", creds.accountId)
        assertEquals(AuthVersion.V2, creds.authVersion)
        assertEquals("tok-1", creds.deviceToken)
        assertEquals(creds, credentialStore.credentials)
        assertEquals("acct-v2-1", cursorStore.datasetAccountId)
        assertEquals("https://sync.example", cursorStore.boundBaseUrl)
        assertEquals(SyncMode.ONLINE_CLOUD, userRepo.lastSyncMode)
        assertEquals(
            listOf(RecordCrypto.deriveV2AuthKeyHex(AccountCodeV2.normalizeDisplay(code))),
            api.registerV2AuthKeys
        )
    }

    @Test
    fun `registerV2 rejects when dataset is already bound to another account`() = runTest {
        val credentialStore = FakeCredentialStore()
        val cursorStore = FakeCursorStore(datasetAccountId = "existing-acct")
        val api = FakeApiClient()
        val userRepo = RecordingUserRepository()
        val registrar = SyncAccountRegistrar(
            credentialStore = credentialStore,
            apiClientFactory = FolicularApiClientFactory { api },
            cursorStore = cursorStore,
            recordSealer = RecordSealer(credentialStore),
            userRepository = userRepo
        )

        try {
            registrar.registerV2(AccountCodeV2.generate())
            fail("Expected ForeignAccountBoundException")
        } catch (_: ForeignAccountBoundException) {
            // expected
        }
        assertEquals(0, api.registerCalls)
        assertNull(credentialStore.credentials)
        assertNull(userRepo.lastSyncMode)
    }

    @Test
    fun `registerV2 propagates legacy server error without mutating state`() = runTest {
        val credentialStore = FakeCredentialStore()
        val cursorStore = FakeCursorStore()
        val api = FakeApiClient().apply {
            registerV2Error = LegacyServerUnsupportedException()
        }
        val userRepo = RecordingUserRepository()
        val registrar = SyncAccountRegistrar(
            credentialStore = credentialStore,
            apiClientFactory = FolicularApiClientFactory { api },
            cursorStore = cursorStore,
            recordSealer = RecordSealer(credentialStore),
            userRepository = userRepo
        )

        try {
            registrar.registerV2(AccountCodeV2.generate())
            fail("Expected LegacyServerUnsupportedException")
        } catch (_: LegacyServerUnsupportedException) {
            // expected
        }
        assertNull(credentialStore.credentials)
        assertNull(cursorStore.datasetAccountId)
        assertNull(userRepo.lastSyncMode)
    }

    private class RecordingUserRepository : UserRepository {
        private val prefs = MutableStateFlow(UserPreferences())
        var lastSyncMode: SyncMode? = null

        override fun getUserProfile(): Flow<UserProfile?> = MutableStateFlow(null)
        override fun getUserPreferences(): Flow<UserPreferences> = prefs
        override suspend fun updateSyncMode(mode: SyncMode) {
            lastSyncMode = mode
            prefs.value = prefs.value.copy(syncMode = mode.name)
        }
        override suspend fun updateUserRole(role: UserRole) {
            prefs.value = prefs.value.copy(userRole = role.name)
        }
        override suspend fun updateDuoSharing(field: DuoSharingField, enabled: Boolean) {}
        override suspend fun setCouplePairing(pairingCode: String?, partnerName: String?) {}
        override suspend fun completeOnboarding(role: UserRole, disorderTracking: Map<String, Boolean>, ageBandId: String?) {}
        override suspend fun setTrackingContext(contextId: String, enabled: Boolean) {}
        override suspend fun setAgeBand(ageBandId: String?) {}
        override suspend fun setPillLastTakenDate(date: String?) {}
        override suspend fun setPillTakenOnDate(date: String, taken: Boolean) {}
        override suspend fun setDuoPartnerPillReminderEnabled(enabled: Boolean) {}
        override suspend fun setDuoPartnerPillTakenAlertEnabled(enabled: Boolean) {}
        override suspend fun setDuoEnabled(enabled: Boolean) {
            prefs.value = prefs.value.copy(duoEnabled = enabled)
        }
    }
}
