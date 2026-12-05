package fr.luteal.app.navigation

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import fr.luteal.app.sync.AutoSyncCoordinator
import fr.luteal.app.sync.SyncScheduler
import fr.luteal.core.data.repository.CycleRepository
import fr.luteal.core.data.repository.DailyEntryRepository
import fr.luteal.core.data.repository.DuoProjectionSynchronizer
import fr.luteal.core.data.repository.DuoRepository
import fr.luteal.core.data.repository.DuoCycleProjectionCacheWriter
import fr.luteal.core.data.repository.DuoWidgetCacheRepository
import fr.luteal.core.data.repository.UserRepository
import fr.luteal.app.notification.NotificationScheduler
import fr.luteal.core.model.AgeBand
import fr.luteal.core.model.CycleEstimateCalculator
import fr.luteal.app.widget.WidgetFreshness
import fr.luteal.core.model.CurrentCyclePhase
import fr.luteal.core.model.DuoProjection
import fr.luteal.core.model.DuoSharingField
import fr.luteal.core.model.DuoSharingPreferences
import fr.luteal.core.model.PartnerPhaseResolver
import fr.luteal.core.model.PartnerPhaseTip
import fr.luteal.core.model.PartnerPhaseTips
import fr.luteal.core.model.PhaseIndeterminateReason
import fr.luteal.core.model.SharedEstimate
import fr.luteal.core.model.SharedLevel
import fr.luteal.core.model.SharedPillStatus
import fr.luteal.core.network.ContractJson
import fr.luteal.core.network.LegacyServerUnsupportedException
import fr.luteal.core.network.crypto.AccountCodeV2
import fr.luteal.core.network.crypto.DuoCrypto
import fr.luteal.core.network.crypto.DuoKeyStore
import fr.luteal.core.network.crypto.DuoProjectionDecodeResult
import fr.luteal.core.network.crypto.DuoProjectionDecoder
import fr.luteal.core.network.sync.ForeignAccountBoundException
import fr.luteal.core.network.sync.SyncAccountRegistrar
import kotlinx.coroutines.flow.first
import java.time.Clock
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Base64
import androidx.annotation.StringRes
import fr.luteal.app.R
import fr.luteal.core.network.contract.models.DuoLink
import fr.luteal.core.network.contract.models.DuoView
import fr.luteal.core.network.contract.models.GrantField
import fr.luteal.core.network.contract.models.Invitation
import fr.luteal.core.network.contract.models.SupportKind
import fr.luteal.core.network.contract.models.SupportRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import javax.inject.Inject

@HiltViewModel
class DuoViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val duoRepository: DuoRepository,
    private val duoKeyStore: DuoKeyStore,
    private val cycleRepository: CycleRepository,
    private val dailyEntryRepository: DailyEntryRepository,
    private val userRepository: UserRepository,
    private val projectionDecoder: DuoProjectionDecoder,
    private val projectionSynchronizer: DuoProjectionSynchronizer,
    private val notificationScheduler: NotificationScheduler,
    private val widgetCacheWriter: DuoCycleProjectionCacheWriter,
    private val widgetCacheRepository: DuoWidgetCacheRepository,
    private val syncAccountRegistrar: SyncAccountRegistrar,
    private val syncScheduler: SyncScheduler,
    private val autoSyncCoordinator: AutoSyncCoordinator,
    private val clock: Clock
) : ViewModel() {

    private companion object {
        const val KEY_DUO_REG_DRAFT_CODE = "duo_v2_reg_draft_code"
    }

    private val _uiState = MutableStateFlow(
        DuoUiState(
            registrationState = savedStateHandle.get<String>(KEY_DUO_REG_DRAFT_CODE)
                ?.let { V2RegistrationState.ReviewCode(it) }
                ?: V2RegistrationState.Idle
        )
    )

    // True once the server (or a successful grant toggle) confirmed the
    // grants in this session. publishProjection() refuses to run before
    // that: sealing with an unknown grant set would publish "nothing
    // shared" and silently wipe the partner's view on a cold start.
    private var grantsConfirmed = false
    private var lastRefreshAttempt: Instant = Instant.EPOCH
    val uiState: StateFlow<DuoUiState> = _uiState.asStateFlow()

    // Deliberately no init { refresh() }. The tab scaffold is a `when`, not a
    // NavHost, so hiltViewModel() scopes this to the Activity and it outlives
    // every tab switch. A one-shot load at construction would latch whatever
    // was true on the first visit - most damagingly NoAccount, shown forever
    // after the user registers from Settings. DuoScreen refreshes on entry
    // instead; see the LaunchedEffect there.

    fun refresh(fromResume: Boolean = false) {
        if (fromResume) {
            val now = clock.instant()
            val cooldown = Duration.between(lastRefreshAttempt, now)
            val bypassCooldown = _uiState.value.phase == DuoPhase.InvitationPending ||
                _uiState.value.phase == DuoPhase.NoAccount
            if (!bypassCooldown && cooldown < Duration.ofSeconds(15)) {
                return
            }
        }
        lastRefreshAttempt = clock.instant()

        viewModelScope.launch {
            val cached = widgetCacheRepository.getLatest()
            if (!duoRepository.hasAccount() && cached == null) {
                _uiState.update { it.copy(phase = DuoPhase.NoAccount, isLoading = false) }
                return@launch
            }
            // Show cached projection immediately so offline and demo data render instantly
            if (cached != null) {
                seedGrantsFromCache()
                applyCachedProjection()
                _uiState.update { it.copy(isLoading = false) }
            } else {
                _uiState.update { it.copy(isLoading = true, error = null) }
                seedGrantsFromCache()
            }

            if (!duoRepository.hasAccount()) {
                return@launch
            }

            runCatching { duoRepository.duoView() }
                .onSuccess { view ->
                    val isTracker =
                        view.role == fr.luteal.core.network.contract.models.DuoRole.TRACKER
                    applyDuoView(view)
                    // The tracker owns the projection: refresh republishes it so
                    // the partner sees current data and revoked grants drop out.
                    // applyDuoView only confirms the grants when the server
                    // actually returned them, so an unknown grant set never
                    // triggers an empty republish.
                    if (isTracker) publishProjection()
                }
                .onFailure { err ->
                    val missingLink = err is fr.luteal.core.network.FolicularApiException && err.status == 404
                    if (missingLink) {
                        widgetCacheRepository.clear()
                        val preservedUrl = _uiState.value.shareableUrl
                        val preservedInvitation = _uiState.value.invitation
                        _uiState.update {
                            DuoUiState(
                                phase = DuoPhase.NoLink,
                                isLoading = false,
                                shareableUrl = preservedUrl,
                                invitation = preservedInvitation
                            )
                        }
                        discoverLinks()
                    } else {
                        val cached = widgetCacheRepository.getLatest()
                        applyCachedProjection()
                        _uiState.update { it.copy(isLoading = false, error = if (cached != null) null else err.message) }
                    }
                }
        }
    }

    private fun discoverLinks() {
        viewModelScope.launch {
            // Read before the request so a key saved while it is in flight
            // (a new invitation) is never mistaken for an orphan.
            val storedLinkIds = runCatching { withContext(Dispatchers.IO) { duoKeyStore.linkIds() } }
                .getOrDefault(emptySet())
            runCatching { duoRepository.listLinks() }
                .onSuccess { response ->
                    val pending = response.links.firstOrNull {
                        it.status == DuoLink.Status.PENDING
                    }
                    val active = response.links.firstOrNull {
                        it.status == DuoLink.Status.ACTIVE
                    }
                    // A link revoked from the other device ends here without
                    // revokeLink() running locally, so its key is dropped now.
                    val liveLinkIds = response.links
                        .filter { it.status == DuoLink.Status.ACTIVE || it.status == DuoLink.Status.PENDING }
                        .map { it.id.toString() }
                        .toSet()
                    val orphanedLinkIds = storedLinkIds - liveLinkIds
                    if (orphanedLinkIds.isNotEmpty()) {
                        runCatching { withContext(Dispatchers.IO) { orphanedLinkIds.forEach(duoKeyStore::remove) } }
                    }
                    if (active != null) {
                        runCatching { duoRepository.duoView() }
                            .onSuccess { view -> applyDuoView(view) }
                            .onFailure {
                                seedGrantsFromCache()
                                _uiState.update {
                                    it.copy(
                                        phase = if (active.role == fr.luteal.core.network.contract.models.DuoRole.TRACKER)
                                            DuoPhase.TrackerActive else DuoPhase.PartnerActive,
                                        activeLinkId = active.id.toString()
                                    )
                                }
                            }
                    } else if (pending != null) {
                        widgetCacheRepository.clear()
                        _uiState.update {
                            it.copy(
                                phase = DuoPhase.InvitationPending,
                                activeLinkId = pending.id.toString()
                            )
                        }
                    } else {
                        widgetCacheRepository.clear()
                        _uiState.update { it.copy(phase = DuoPhase.NoLink) }
                    }
                }
                .onFailure {
                    val cached = widgetCacheRepository.getLatest()
                    if (cached != null) {
                        applyCachedProjection()
                    } else {
                        _uiState.update { it.copy(phase = DuoPhase.NoLink) }
                    }
                }
        }
    }

    /**
     * Applies a fresh [DuoView] to the UI state. The server's grant list is
     * authoritative when present; the locally cached map (last confirmed
     * choices) is kept as the fallback when the server does not expose the
     * field, and the cache is updated from the server otherwise.
     */
    private suspend fun applyDuoView(view: DuoView) {
        val isTracker =
            view.role == fr.luteal.core.network.contract.models.DuoRole.TRACKER
        val serverGrants = view.grants
        var effectiveGrants = serverGrants
        if (isTracker) {
            grantsConfirmed = true
            val localPrefs = userRepository.getUserPreferences().first().duoSharing.toGrantMap()
            if (serverGrants.isNullOrEmpty() && localPrefs.values.any { it }) {
                localPrefs.forEach { (field, isGranted) ->
                    if (isGranted) {
                        runCatching { duoRepository.patchGrants(view.linkId.toString(), field, true) }
                    }
                }
                effectiveGrants = localPrefs.filterValues { it }.keys.toList()
            } else if (serverGrants != null) {
                persistGrants(serverGrants)
            }
        }
        val decodedProjection = projectionDecoder.decode(view)
        widgetCacheWriter.save(view)
        if (!isTracker) {
            projectionSynchronizer.onPartnerViewReceived(view, decodedProjection)
        }
        val projection = (decodedProjection as? DuoProjectionDecodeResult.Available)?.projection
        val refreshedAt = widgetCacheRepository.getLatest()?.refreshedAt ?: Instant.now()
        val partnerPhase = PartnerPhaseResolver.resolve(projection, LocalDate.now())
        val partnerTip = (partnerPhase as? CurrentCyclePhase.Available)?.let { available ->
            PartnerPhaseTips.forDate(available.phase, LocalDate.now())
        }
        val prefs = userRepository.getUserPreferences().first()
        _uiState.update {
            it.copy(
                phase = if (isTracker) DuoPhase.TrackerActive else DuoPhase.PartnerActive,
                duoView = view,
                activeLinkId = view.linkId.toString(),
                projection = projection,
                supportMessages = openSupportMessages(view),
                grants = effectiveGrants?.associateWith { true } ?: it.grants,
                isPillRegimenEnabled = prefs.isPillRegimenEnabled,
                sharePillStatus = prefs.duoSharing.sharePillStatus,
                isPartnerPillReminderEnabled = prefs.isDuoPartnerPillReminderEnabled,
                isPartnerPillTakenAlertEnabled = prefs.isDuoPartnerPillTakenAlertEnabled,
                keyMissing = decodedProjection == DuoProjectionDecodeResult.KeyMissing,
                isLoading = false,
                partnerPhase = partnerPhase,
                partnerTip = partnerTip,
                lastRefreshedAt = refreshedAt,
                freshness = WidgetFreshness.of(refreshedAt)
            )
        }
    }

    /** Seeds the toggle state from the local cache (last confirmed choices). */
    private suspend fun seedGrantsFromCache() {
        val prefs = userRepository.getUserPreferences().first()
        val sharing = prefs.duoSharing
        _uiState.update {
            it.copy(
                grants = sharing.toGrantMap(),
                isPillRegimenEnabled = prefs.isPillRegimenEnabled,
                sharePillStatus = sharing.sharePillStatus,
                isPartnerPillReminderEnabled = prefs.isDuoPartnerPillReminderEnabled,
                isPartnerPillTakenAlertEnabled = prefs.isDuoPartnerPillTakenAlertEnabled
            )
        }
    }

    /** Mirrors the server's grant list into the local cache. */
    private suspend fun persistGrants(serverGrants: List<GrantField>) {
        GrantField.entries.forEach { grantField ->
            userRepository.updateDuoSharing(
                grantField.toDuoSharingField(),
                serverGrants.contains(grantField)
            )
        }
    }

    private fun DuoSharingPreferences.toGrantMap(): Map<GrantField, Boolean> = mapOf(
        GrantField.CYCLE_DAY to shareCycleDay,
        GrantField.PERIOD_ESTIMATE to sharePeriodEstimate,
        GrantField.MOOD to shareMood,
        GrantField.ENERGY to shareEnergy,
        GrantField.SUPPORT_REQUESTS to shareSupportRequests
    )

    private fun GrantField.toDuoSharingField(): DuoSharingField = when (this) {
        GrantField.CYCLE_DAY -> DuoSharingField.CYCLE_DAY
        GrantField.PERIOD_ESTIMATE -> DuoSharingField.PERIOD_ESTIMATE
        GrantField.MOOD -> DuoSharingField.MOOD
        GrantField.ENERGY -> DuoSharingField.ENERGY
        GrantField.SUPPORT_REQUESTS -> DuoSharingField.SUPPORT_REQUESTS
    }

    fun togglePillStatusSharing(granted: Boolean) {
        viewModelScope.launch {
            userRepository.updateDuoSharing(DuoSharingField.PILL_STATUS, granted)
            val prefs = userRepository.getUserPreferences().first()
            val localPill = if (granted) {
                projectionSynchronizer.composeLocalPillStatus(LocalDate.now(), prefs)
            } else null
            _uiState.update { state ->
                state.copy(
                    sharePillStatus = granted,
                    projection = state.projection?.copy(pillStatus = localPill)
                        ?: if (localPill != null) DuoProjection(pillStatus = localPill) else null
                )
            }
            if (_uiState.value.phase == DuoPhase.TrackerActive) {
                publishProjection()
            }
        }
    }

    fun togglePartnerPillReminder(enabled: Boolean) {
        viewModelScope.launch {
            userRepository.setDuoPartnerPillReminderEnabled(enabled)
            _uiState.update { it.copy(isPartnerPillReminderEnabled = enabled) }
            notificationScheduler.reconcileAllSchedules()
        }
    }

    fun togglePartnerPillTakenAlert(enabled: Boolean) {
        viewModelScope.launch {
            userRepository.setDuoPartnerPillTakenAlertEnabled(enabled)
            _uiState.update { it.copy(isPartnerPillTakenAlertEnabled = enabled) }
        }
    }

    fun createInvitation() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            runCatching { duoRepository.createInvitation() }
                .onSuccess { invitation ->
                    // The link key is generated here and never sent to the
                    // server: it travels to the partner in the URL fragment.
                    val linkId = invitation.linkId.toString()
                    val linkKey = DuoCrypto.generateLinkKey()
                    duoKeyStore.save(linkId, linkKey)
                    _uiState.update {
                        it.copy(
                            phase = DuoPhase.InvitationPending,
                            invitation = invitation,
                            activeLinkId = linkId,
                            shareableUrl = DuoCrypto.shareableUrl(invitation.pairingUrl, linkKey),
                            isLoading = false
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(error = err.message, isLoading = false) }
                }
        }
    }

    /**
     * Starts in-place operator-blind v2 registration for trackers who open Duo
     * before setting up sync, so they never have to leave the tab.
     */
    fun beginV2Registration() {
        val code = savedStateHandle.get<String>(KEY_DUO_REG_DRAFT_CODE) ?: AccountCodeV2.generate().also {
            savedStateHandle[KEY_DUO_REG_DRAFT_CODE] = it
        }
        _uiState.update { it.copy(registrationState = V2RegistrationState.ReviewCode(code)) }
    }

    fun confirmV2Registration() {
        val code = (_uiState.value.registrationState as? V2RegistrationState.ReviewCode)?.recoveryCode
            ?: (_uiState.value.registrationState as? V2RegistrationState.Error)?.recoveryCode
            ?: savedStateHandle.get<String>(KEY_DUO_REG_DRAFT_CODE)
            ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(registrationState = V2RegistrationState.Submitting(code)) }
            runCatching {
                syncAccountRegistrar.registerV2(code)
            }.onSuccess {
                savedStateHandle.remove<String>(KEY_DUO_REG_DRAFT_CODE)
                _uiState.update { it.copy(registrationState = V2RegistrationState.Idle) }
                syncScheduler.syncNow()
                autoSyncCoordinator.reconcile()
                refresh()
            }.onFailure { err ->
                val errorState = when (err) {
                    is ForeignAccountBoundException -> V2RegistrationState.Error(
                        recoveryCode = code,
                        messageResId = R.string.settings_recovery_error_foreign_account
                    )
                    is LegacyServerUnsupportedException -> V2RegistrationState.Error(
                        recoveryCode = code,
                        messageResId = R.string.sync_error_legacy_server
                    )
                    else -> V2RegistrationState.Error(
                        recoveryCode = code,
                        message = err.message,
                        messageResId = if (err.message.isNullOrBlank()) R.string.settings_recovery_error_failed else null
                    )
                }
                _uiState.update { it.copy(registrationState = errorState) }
            }
        }
    }

    fun dismissV2Registration() {
        savedStateHandle.remove<String>(KEY_DUO_REG_DRAFT_CODE)
        _uiState.update { it.copy(registrationState = V2RegistrationState.Idle) }
    }

    /**
     * Accepts a pairing link. The full link is required: the encryption key
     * lives in its fragment, so a bare pairing code cannot establish a Duo.
     *
     * When [allowAutoRegister] is true (partner mode) and this device has no
     * account yet, an operator-blind v2 device account is registered
     * automatically after validating the pairing link offline.
     */
    fun acceptInvitation(pairingLink: String, allowAutoRegister: Boolean = false) {
        val pairing = runCatching { DuoCrypto.parsePairing(pairingLink) }.getOrNull()
        if (pairing == null) {
            _uiState.update { it.copy(error = null, errorResId = R.string.duo_error_invalid_pairing_link, isLoading = false) }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, errorResId = null) }
            if (!duoRepository.hasAccount()) {
                if (!allowAutoRegister) {
                    _uiState.update { it.copy(phase = DuoPhase.NoAccount, isLoading = false) }
                    return@launch
                }
                val registerResult = runCatching {
                    syncAccountRegistrar.registerV2(AccountCodeV2.generate())
                }
                if (registerResult.isFailure) {
                    val err = registerResult.exceptionOrNull()
                    when (err) {
                        is ForeignAccountBoundException -> _uiState.update {
                            it.copy(
                                error = null,
                                errorResId = R.string.settings_recovery_error_foreign_account,
                                isLoading = false
                            )
                        }
                        is LegacyServerUnsupportedException -> _uiState.update {
                            it.copy(
                                error = null,
                                errorResId = R.string.sync_error_legacy_server,
                                isLoading = false
                            )
                        }
                        else -> _uiState.update {
                            it.copy(
                                error = err?.message,
                                errorResId = if (err?.message.isNullOrBlank()) R.string.settings_recovery_error_failed else null,
                                isLoading = false
                            )
                        }
                    }
                    return@launch
                }
                autoSyncCoordinator.reconcile()
            }
            runCatching { duoRepository.acceptLink(pairing.code) }
                .onSuccess { accepted ->
                    duoKeyStore.save(accepted.link.id.toString(), pairing.linkKey)
                    _uiState.update { it.copy(isLoading = false) }
                    refresh()
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            phase = if (it.phase == DuoPhase.NoAccount) DuoPhase.NoLink else it.phase,
                            error = err.message,
                            isLoading = false
                        )
                    }
                }
        }
    }

    fun toggleGrant(field: GrantField, granted: Boolean) {
        val linkId = _uiState.value.activeLinkId
            ?: _uiState.value.duoView?.linkId?.toString()
        val isPending = _uiState.value.phase == DuoPhase.InvitationPending

        viewModelScope.launch {
            if (isPending || linkId == null) {
                // While pending, save locally without hitting the server.
                // The server rejects PATCH grants on pending links with 409.
                userRepository.updateDuoSharing(field.toDuoSharingField(), granted)
                _uiState.update { state ->
                    state.copy(grants = state.grants + (field to granted))
                }
                return@launch
            }

            runCatching { duoRepository.patchGrants(linkId, field, granted) }
                .onSuccess {
                    _uiState.update { state ->
                        state.copy(grants = state.grants + (field to granted), error = null)
                    }
                    userRepository.updateDuoSharing(field.toDuoSharingField(), granted)
                    publishProjection()
                }
                .onFailure { err ->
                    _uiState.update { it.copy(error = err.message) }
                }
        }
    }

    fun revokeLink() {
        val linkId = _uiState.value.activeLinkId
            ?: _uiState.value.duoView?.linkId?.toString()
            ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            runCatching { duoRepository.revokeLink(linkId) }
                .onSuccess {
                    duoKeyStore.remove(linkId)
                    widgetCacheRepository.clear()
                    _uiState.update {
                        DuoUiState(phase = DuoPhase.NoLink)
                    }
                }
                .onFailure { err ->
                    val alreadyDead = err is fr.luteal.core.network.FolicularApiException &&
                        (err.status == 404 || err.status == 409)
                    if (alreadyDead) {
                        duoKeyStore.remove(linkId)
                        widgetCacheRepository.clear()
                        _uiState.update {
                            DuoUiState(phase = DuoPhase.NoLink)
                        }
                    } else {
                        _uiState.update { it.copy(error = err.message, isLoading = false) }
                    }
                }
        }
    }

    fun sendSupportRequest(kind: SupportKind, message: String) {
        val linkId = _uiState.value.activeLinkId
            ?: _uiState.value.duoView?.linkId?.toString()
            ?: return
        val key = duoKeyStore.load(linkId)
        if (key == null) {
            _uiState.update { it.copy(error = null, errorResId = R.string.duo_error_invalid_pairing_link) }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isSendingSupport = true, error = null) }
            // Sealed before it leaves the device: the server relays support
            // messages but never reads them. The wire carries base64 (Go
            // decodes []byte from a base64 string, not a JSON number array).
            val sealed = Base64.getEncoder().encodeToString(
                DuoCrypto.sealRaw(key, linkId, message.toByteArray())
            )
            runCatching { duoRepository.createSupportRequest(linkId, kind, sealed) }
                .onSuccess {
                    _uiState.update { it.copy(isSendingSupport = false, supportDraft = "") }
                    refresh()
                }
                .onFailure { err ->
                    _uiState.update { it.copy(error = err.message, isSendingSupport = false) }
                }
        }
    }

    fun ackSupportRequest(requestId: String) {
        viewModelScope.launch {
            runCatching { duoRepository.ackSupportRequest(requestId) }
                .onSuccess { refresh() }
                .onFailure { err -> _uiState.update { it.copy(error = err.message) } }
        }
    }

    fun onSupportDraftChange(value: String) {
        _uiState.update { it.copy(supportDraft = value) }
    }

    fun applyQuickNudge(text: String, kind: SupportKind, sendImmediately: Boolean) {
        if (sendImmediately) {
            sendSupportRequest(kind, text)
        } else {
            onSupportDraftChange(text)
        }
    }

    private suspend fun applyCachedProjection() {
        val cached = widgetCacheRepository.getLatest() ?: return
        val prefs = userRepository.getUserPreferences().first()
        val cachedPartnerPill = prefs.duoPartnerSharedPillJson?.let { raw ->
            runCatching { ContractJson.decodeFromString(SharedPillStatus.serializer(), raw) }.getOrNull()
        }
        val localTrackerPill = if (cached.role.equals("TRACKER", ignoreCase = true)) {
            projectionSynchronizer.composeLocalPillStatus(LocalDate.now(), prefs)
        } else null

        val projection = DuoProjection(
            cycleDay = cached.cycleDay,
            periodEstimate = if (cached.estimateStart != null && cached.estimateEnd != null) {
                SharedEstimate(
                    windowStart = cached.estimateStart.toString(),
                    windowEnd = cached.estimateEnd.toString(),
                    centralDate = cached.estimateCentral?.toString(),
                    cycleCount = cached.estimateCycleCount,
                    variabilityDays = cached.estimateVariabilityDays
                )
            } else {
                null
            },
            pillStatus = cachedPartnerPill ?: localTrackerPill
        )
        val partnerPhase = PartnerPhaseResolver.resolve(projection, LocalDate.now())
        val partnerTip = (partnerPhase as? CurrentCyclePhase.Available)?.let { available ->
            PartnerPhaseTips.forDate(available.phase, LocalDate.now())
        }
        val cachedGrants = buildMap {
            putAll(prefs.duoSharing.toGrantMap())
            if (cached.cycleDayGranted) put(GrantField.CYCLE_DAY, true)
            if (cached.estimateGranted) put(GrantField.PERIOD_ESTIMATE, true)
        }
        _uiState.update {
            it.copy(
                phase = when {
                    cached.role.equals("PARTNER", ignoreCase = true) -> DuoPhase.PartnerActive
                    cached.role.equals("TRACKER", ignoreCase = true) -> DuoPhase.TrackerActive
                    else -> it.phase
                },
                projection = it.projection?.copy(
                    pillStatus = it.projection.pillStatus ?: projection.pillStatus
                ) ?: projection,
                grants = cachedGrants,
                isPillRegimenEnabled = prefs.isPillRegimenEnabled,
                sharePillStatus = prefs.duoSharing.sharePillStatus,
                isPartnerPillReminderEnabled = prefs.isDuoPartnerPillReminderEnabled,
                isPartnerPillTakenAlertEnabled = prefs.isDuoPartnerPillTakenAlertEnabled,
                lastRefreshedAt = cached.refreshedAt,
                freshness = WidgetFreshness.of(cached.refreshedAt),
                partnerPhase = partnerPhase,
                partnerTip = partnerTip,
                activeLinkId = it.activeLinkId ?: cached.linkId
            )
        }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null, errorResId = null) }
    }


    /**
     * Decrypts the support thread, keyed by request id.
     *
     * A message that fails to open is omitted rather than shown as garbage:
     * the UI falls back to the request's kind label, which is plaintext
     * routing metadata and always available.
     */
    private fun openSupportMessages(view: DuoView): Map<String, String> {
        val linkId = view.linkId.toString()
        val key = duoKeyStore.load(linkId) ?: return emptyMap()
        return view.supportRequests.orEmpty().mapNotNull { request ->
            val sealed = request.messageCiphertext ?: return@mapNotNull null
            runCatching { String(DuoCrypto.openRaw(key, linkId, sealed)) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { request.id.toString() to it }
        }.toMap()
    }

    /**
     * Composes the projection from local records, applies the grants, seals it,
     * and publishes it.
     *
     * Grants are enforced here rather than server-side: an ungranted field is
     * never encrypted, so the server never receives it and cannot leak it.
     */
    fun publishProjection() {
        val linkId = _uiState.value.activeLinkId ?: return
        val key = duoKeyStore.load(linkId) ?: return
        // Never seal a projection while the grants are unknown: on a cold
        // start that would publish "nothing shared" and silently wipe the
        // partner's view. The grants are confirmed by the server's duoView
        // (even an empty list) or by a successful toggle in this session.
        if (!grantsConfirmed) return
        val grants = _uiState.value.grants

        viewModelScope.launch {
            runCatching {
                val projection = projectionSynchronizer.composeProjection(grants)
                val json = ContractJson.encodeToString(DuoProjection.serializer(), projection)
                duoRepository.putDuoPayload(DuoCrypto.seal(key, linkId, json.toByteArray()))
                projection
            }.onSuccess { projection ->
                widgetCacheWriter.savePublished(linkId, projection, grants)
                val partnerPhase = PartnerPhaseResolver.resolve(projection, LocalDate.now())
                val partnerTip = (partnerPhase as? CurrentCyclePhase.Available)?.let { available ->
                    PartnerPhaseTips.forDate(available.phase, LocalDate.now())
                }
                _uiState.update {
                    it.copy(
                        projection = projection,
                        partnerPhase = partnerPhase,
                        partnerTip = partnerTip
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(error = err.message) }
            }
        }
    }
}

enum class DuoPhase {
    NoAccount,
    NoLink,
    InvitationPending,
    TrackerActive,
    PartnerActive
}

data class DuoUiState(
    val phase: DuoPhase = DuoPhase.NoAccount,
    val isLoading: Boolean = false,
    val error: String? = null,
    @param:StringRes val errorResId: Int? = null,
    val invitation: Invitation? = null,
    val duoView: DuoView? = null,
    /** Decrypted projection; null when absent or the link key is missing. */
    val projection: DuoProjection? = null,
    /** Decrypted support messages, keyed by request id. */
    val supportMessages: Map<String, String> = emptyMap(),
    /** True when this device has no key for the link and must re-pair. */
    val keyMissing: Boolean = false,
    val activeLinkId: String? = null,
    /** Pairing URL including the key fragment; shown only to the tracker. */
    val shareableUrl: String? = null,
    val grants: Map<GrantField, Boolean> = emptyMap(),
    val isPillRegimenEnabled: Boolean = false,
    val sharePillStatus: Boolean = false,
    val isPartnerPillReminderEnabled: Boolean = false,
    val isPartnerPillTakenAlertEnabled: Boolean = false,
    val supportDraft: String = "",
    val isSendingSupport: Boolean = false,
    val partnerPhase: CurrentCyclePhase = CurrentCyclePhase.Indeterminate(
        PhaseIndeterminateReason.NO_CURRENT_CYCLE
    ),
    val partnerTip: PartnerPhaseTip? = null,
    val lastRefreshedAt: Instant? = null,
    val freshness: WidgetFreshness = WidgetFreshness.CURRENT,
    val registrationState: V2RegistrationState = V2RegistrationState.Idle
)