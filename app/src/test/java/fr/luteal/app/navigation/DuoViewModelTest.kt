package fr.luteal.app.navigation

import android.content.Context
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import fr.luteal.app.R
import fr.luteal.app.notification.DuoPartnerPillAlertNotifier
import fr.luteal.app.notification.NotificationScheduler
import fr.luteal.app.sync.AutoSyncCoordinator
import fr.luteal.app.sync.SyncScheduler
import fr.luteal.core.data.datastore.SyncDataStore
import fr.luteal.core.data.datastore.UserPreferences
import fr.luteal.core.data.datastore.UserPreferencesDataStore
import fr.luteal.core.data.entity.DuoWidgetCacheEntity
import fr.luteal.core.data.local.DuoWidgetCacheDao
import fr.luteal.core.data.repository.DailyEntryRepository
import fr.luteal.core.data.repository.DuoCycleProjectionCacheWriter
import fr.luteal.core.data.repository.DuoProjectionSynchronizer
import fr.luteal.core.data.repository.DuoRepository
import fr.luteal.core.data.repository.DuoWidgetCacheRepository
import fr.luteal.core.data.repository.UserRepository
import fr.luteal.core.model.DailyEntry
import fr.luteal.core.model.DuoSharingField
import fr.luteal.core.model.SyncMode
import fr.luteal.core.model.UserProfile
import fr.luteal.core.model.UserRole
import fr.luteal.core.network.FolicularApiException
import fr.luteal.core.network.RegisterV2Result
import fr.luteal.core.network.auth.AuthVersion
import fr.luteal.core.network.auth.SyncCredentials
import fr.luteal.core.network.contract.models.AcceptLink201Response
import fr.luteal.core.network.contract.models.DuoLink
import fr.luteal.core.network.contract.models.DuoRole
import fr.luteal.core.network.contract.models.DuoView
import fr.luteal.core.network.contract.models.ListLinks200Response
import fr.luteal.core.network.crypto.DuoCrypto
import fr.luteal.core.network.crypto.DuoKeyStore
import fr.luteal.core.network.crypto.DuoProjectionDecoder
import fr.luteal.core.network.crypto.RecordSealer
import fr.luteal.core.network.sync.FakeApiClient
import fr.luteal.core.network.sync.FakeCredentialStore
import fr.luteal.core.network.sync.FakeCursorStore
import fr.luteal.core.network.sync.FakeCycleRepository
import fr.luteal.core.network.sync.FakeSyncStateDao
import fr.luteal.core.network.sync.FolicularApiClientFactory
import fr.luteal.core.network.sync.SyncAccountRegistrar
import fr.luteal.core.network.sync.SyncLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class DuoViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var context: Context
    private lateinit var credentialStore: FakeCredentialStore
    private lateinit var cursorStore: FakeCursorStore
    private lateinit var api: FakeApiClient
    private lateinit var keyStore: InMemoryDuoKeyStore
    private lateinit var userRepo: InMemoryUserRepository
    private lateinit var clock: MutableClock
    private lateinit var viewModel: DuoViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)

        credentialStore = FakeCredentialStore()
        cursorStore = FakeCursorStore(baseUrl = "https://luteal-api.example")
        api = FakeApiClient().apply {
            registerV2Result = RegisterV2Result(
                accountId = "acct-partner-1",
                authVersion = AuthVersion.V2,
                deviceToken = "tok-partner-1"
            )
            duoViewHandler = {
                throw FolicularApiException(404, "not_found", "no link")
            }
            listLinksHandler = {
                ListLinks200Response(links = emptyList())
            }
        }
        keyStore = InMemoryDuoKeyStore(context)
        userRepo = InMemoryUserRepository()
        clock = MutableClock(Instant.parse("2026-12-05T10:00:00Z"))

        val apiFactory = FolicularApiClientFactory { api }
        val duoRepo = DuoRepository(credentialStore, apiFactory, cursorStore)
        val cacheRepo = DuoWidgetCacheRepository(InMemoryDuoWidgetCacheDao())
        val decoder = DuoProjectionDecoder(keyStore)
        val cacheWriter = DuoCycleProjectionCacheWriter(cacheRepo, decoder, clock)
        val cycleRepo = FakeCycleRepository()
        val dailyRepo = InMemoryDailyEntryRepository()
        val userPrefsStore = UserPreferencesDataStore(context)
        val syncDataStore = SyncDataStore(context)
        val notificationScheduler = NotificationScheduler(context, userPrefsStore, cycleRepo, dailyRepo)
        val synchronizer = DuoProjectionSynchronizer(
            duoRepository = duoRepo,
            duoKeyStore = keyStore,
            cycleRepository = cycleRepo,
            dailyEntryRepository = dailyRepo,
            userPreferencesDataStore = userPrefsStore,
            projectionDecoder = decoder,
            widgetCacheWriter = cacheWriter,
            notificationScheduler = notificationScheduler,
            partnerPillAlertNotifier = DuoPartnerPillAlertNotifier(context),
            clock = clock
        )
        val registrar = SyncAccountRegistrar(
            credentialStore = credentialStore,
            apiClientFactory = apiFactory,
            cursorStore = cursorStore,
            recordSealer = RecordSealer(credentialStore),
            userRepository = userRepo
        )
        val syncScheduler = SyncScheduler(context, SyncLock())
        val autoSync = AutoSyncCoordinator(
            syncScheduler = syncScheduler,
            userPreferencesDataStore = userPrefsStore,
            syncDataStore = syncDataStore,
            syncStateDao = FakeSyncStateDao(),
            credentialStore = credentialStore,
            clock = clock
        )

        viewModel = DuoViewModel(
            savedStateHandle = SavedStateHandle(),
            duoRepository = duoRepo,
            duoKeyStore = keyStore,
            cycleRepository = cycleRepo,
            dailyEntryRepository = dailyRepo,
            userRepository = userRepo,
            projectionDecoder = decoder,
            projectionSynchronizer = synchronizer,
            notificationScheduler = notificationScheduler,
            widgetCacheWriter = cacheWriter,
            widgetCacheRepository = cacheRepo,
            syncAccountRegistrar = registrar,
            syncScheduler = syncScheduler,
            autoSyncCoordinator = autoSync,
            clock = clock
        )
    }

    @After
    fun tearDown() {
        shadowOf(Looper.getMainLooper()).idle()
        Dispatchers.resetMain()
    }

    private suspend fun awaitState(predicate: (DuoUiState) -> Boolean): DuoUiState =
        withTimeout(5_000) {
            viewModel.uiState.first(predicate)
        }

    @Test
    fun `resume refresh while on NoAccount bypasses cooldown so new account takes effect immediately`() = runBlocking {
        viewModel.refresh(fromResume = true)
        awaitState { it.phase == DuoPhase.NoAccount && !it.isLoading }

        // Simulate user registering in Settings 3 seconds later (well inside the 15s cooldown).
        credentialStore.credentials = SyncCredentials(
            accountId = "acct-1",
            accountCode = "LTL2-TEST",
            deviceToken = "tok-1",
            authVersion = AuthVersion.V2
        )
        clock.advanceSeconds(3)

        viewModel.refresh(fromResume = true)
        val state = awaitState { it.phase == DuoPhase.NoLink && !it.isLoading }
        assertEquals(DuoPhase.NoLink, state.phase)
    }

    @Test
    fun `partner invalid pairing link fails offline without registering an account`() = runBlocking {
        viewModel.acceptInvitation("LTL-BARE-CODE-NO-KEY", allowAutoRegister = true)
        val state = awaitState { it.errorResId != null }

        assertEquals(R.string.duo_error_invalid_pairing_link, state.errorResId)
        assertEquals(0, api.registerCalls)
        assertNull(credentialStore.credentials)
    }

    @Test
    fun `partner joining with valid link auto-registers v2 account and enters PartnerActive`() = runBlocking {
        val linkId = UUID.fromString("019832e1-0000-7000-8000-000000000abc")
        val linkKey = DuoCrypto.generateLinkKey()
        val shareable = DuoCrypto.shareableUrl(
            "https://luteal-api.example/accept?code=LTL-PARTNER-CODE",
            linkKey
        )
        val receivedCodes = mutableListOf<String>()

        api.acceptLinkHandler = { _, code ->
            receivedCodes += code
            AcceptLink201Response(
                link = DuoLink(
                    id = linkId,
                    role = DuoRole.PARTNER,
                    status = DuoLink.Status.ACTIVE,
                    createdAt = OffsetDateTime.now(ZoneOffset.UTC)
                )
            )
        }
        api.duoViewHandler = {
            DuoView(
                linkId = linkId,
                role = DuoRole.PARTNER,
                asOf = OffsetDateTime.now(ZoneOffset.UTC)
            )
        }

        viewModel.acceptInvitation(shareable, allowAutoRegister = true)
        val state = awaitState { it.phase == DuoPhase.PartnerActive && !it.isLoading }

        assertEquals(1, api.registerCalls)
        assertNotNull(credentialStore.credentials)
        assertEquals(AuthVersion.V2, credentialStore.credentials?.authVersion)
        assertEquals(SyncMode.ONLINE_CLOUD, userRepo.lastSyncMode)
        assertEquals(listOf("LTL-PARTNER-CODE"), receivedCodes)
        assertArrayEquals(linkKey, keyStore.load(linkId.toString()))
        assertEquals(DuoPhase.PartnerActive, state.phase)
    }

    @Test
    fun `partner retry after failed acceptLink reuses registered account without creating a duplicate`() = runBlocking {
        val linkId = UUID.fromString("019832e1-0000-7000-8000-000000000def")
        val linkKey = DuoCrypto.generateLinkKey()
        val shareable = DuoCrypto.shareableUrl(
            "https://luteal-api.example/accept?code=LTL-RETRY-CODE",
            linkKey
        )
        var attempts = 0
        api.acceptLinkHandler = { _, _ ->
            attempts++
            if (attempts == 1) {
                throw FolicularApiException(404, "not_found", "code expired")
            }
            AcceptLink201Response(
                link = DuoLink(
                    id = linkId,
                    role = DuoRole.PARTNER,
                    status = DuoLink.Status.ACTIVE,
                    createdAt = OffsetDateTime.now(ZoneOffset.UTC)
                )
            )
        }
        api.duoViewHandler = {
            DuoView(
                linkId = linkId,
                role = DuoRole.PARTNER,
                asOf = OffsetDateTime.now(ZoneOffset.UTC)
            )
        }

        viewModel.acceptInvitation(shareable, allowAutoRegister = true)
        val failed = awaitState { it.error != null && !it.isLoading }

        assertEquals(1, api.registerCalls)
        assertEquals(DuoPhase.NoLink, failed.phase)
        assertNotNull(failed.error)

        viewModel.acceptInvitation(shareable, allowAutoRegister = true)
        val joined = awaitState { it.phase == DuoPhase.PartnerActive && !it.isLoading }

        assertEquals(1, api.registerCalls)
        assertEquals(DuoPhase.PartnerActive, joined.phase)
    }

    @Test
    fun `tracker in-place registration moves Duo directly from NoAccount to NoLink`() = runBlocking {
        viewModel.refresh()
        awaitState { it.phase == DuoPhase.NoAccount && !it.isLoading }

        viewModel.beginV2Registration()
        assert(viewModel.uiState.value.registrationState is V2RegistrationState.ReviewCode)

        viewModel.confirmV2Registration()
        val state = awaitState { it.phase == DuoPhase.NoLink && it.registrationState == V2RegistrationState.Idle && !it.isLoading }

        assertEquals(1, api.registerCalls)
        assertEquals(V2RegistrationState.Idle, state.registrationState)
        assertEquals(DuoPhase.NoLink, state.phase)
    }

    private class MutableClock(private var current: Instant) : Clock() {
        fun advanceSeconds(seconds: Long) {
            current = current.plusSeconds(seconds)
        }
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId) = this
        override fun instant(): Instant = current
    }

    private class InMemoryDuoKeyStore(context: Context) : DuoKeyStore(context) {
        private val keys = LinkedHashMap<String, ByteArray>()
        override fun save(linkId: String, linkKey: ByteArray) {
            keys[linkId] = linkKey.copyOf()
        }
        override fun load(linkId: String): ByteArray? = keys[linkId]?.copyOf()
        override fun linkIds(): Set<String> = keys.keys.toSet()
        override fun hasLinkKeys(): Boolean = keys.isNotEmpty()
        override fun remove(linkId: String) {
            keys.remove(linkId)
        }
        override fun clear() {
            keys.clear()
        }
        override fun clearTracked(): Boolean {
            keys.clear()
            return true
        }
    }

    private class InMemoryDuoWidgetCacheDao : DuoWidgetCacheDao {
        private val latest = MutableStateFlow<DuoWidgetCacheEntity?>(null)
        override fun observeLatest(): Flow<DuoWidgetCacheEntity?> = latest
        override suspend fun getLatest(): DuoWidgetCacheEntity? = latest.value
        override suspend fun upsert(entity: DuoWidgetCacheEntity) {
            latest.value = entity
        }
        override suspend fun clear() {
            latest.value = null
        }
    }

    private class InMemoryDailyEntryRepository : DailyEntryRepository {
        override fun observeEntries(): Flow<List<DailyEntry>> = flowOf(emptyList())
        override fun observeEntry(date: LocalDate): Flow<DailyEntry?> = flowOf(null)
        override suspend fun getEntryOnce(date: LocalDate): DailyEntry? = null
        override suspend fun save(entry: DailyEntry) {}
        override suspend fun delete(date: LocalDate) {}
    }

    private class InMemoryUserRepository : UserRepository {
        private val prefs = MutableStateFlow(UserPreferences())
        var lastSyncMode: SyncMode? = null

        override fun getUserProfile(): Flow<UserProfile?> = flowOf(null)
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
