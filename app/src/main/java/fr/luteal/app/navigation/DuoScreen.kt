package fr.luteal.app.navigation

import android.content.Context
import android.os.Build

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.font.FontWeight
import fr.luteal.core.model.CyclePhase
import fr.luteal.core.model.PartnerPhaseCapsules
import fr.luteal.core.model.PhaseIndeterminateReason
import fr.luteal.core.model.PhaseCertainty
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.hilt.navigation.compose.hiltViewModel
import fr.luteal.app.R
import fr.luteal.core.common.LocalizedDateFormatter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import fr.luteal.core.designsystem.component.LutealCard
import fr.luteal.core.designsystem.component.LutealCardEmphasis
import fr.luteal.core.designsystem.component.LutealEmptyState
import fr.luteal.core.designsystem.component.LutealPrimaryButton
import fr.luteal.core.designsystem.component.LutealSecondaryButton
import fr.luteal.core.designsystem.component.StatusPill
import fr.luteal.core.designsystem.component.StatusTone
import fr.luteal.core.designsystem.theme.LutealSpacing
import fr.luteal.app.widget.WidgetFreshness
import fr.luteal.core.model.CurrentCyclePhase
import fr.luteal.core.model.QuickSupportNudges
import fr.luteal.core.model.UserRole
import fr.luteal.core.network.contract.models.GrantField
import fr.luteal.core.network.contract.models.SupportKind
import fr.luteal.core.network.contract.models.SupportRequest
import java.time.LocalDate

/**
 * Duo: the consensual partner surface.
 *
 * Sharing is private by default, explicit, granular, visible, and reversible.
 * Under end-to-end encryption the tracker's device composes the projection,
 * applies the grants, and seals it before it leaves the phone, so an ungranted
 * field is never encrypted, never transmitted, and cannot be leaked by the
 * server. Private notes have no representation in the payload at all.
 */
@Composable
fun DuoScreen(
    onOpenSettings: () -> Unit,
    userRole: UserRole = UserRole.PRIMARY_TRACKER,
    viewModel: DuoViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    var showGuideSheet by remember { mutableStateOf(false) }

    // Reload every time the Duo tab enters composition so a registration done
    // in Settings takes effect immediately without restarting the app.
    LaunchedEffect(Unit) {
        viewModel.refresh()
    }

    // Also refresh when returning from background (with resume cooldown in the
    // ViewModel). Skip the synthetic ON_RESUME delivered on initial observer
    // attach when the Activity is already resumed so tab entry refreshes once.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        var skipInitialResume = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (skipInitialResume) {
                    skipInitialResume = false
                } else {
                    viewModel.refresh(fromResume = true)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val isPartnerUnpaired = userRole == UserRole.PARTNER_VIEWER &&
        (state.phase == DuoPhase.NoAccount || state.phase == DuoPhase.NoLink)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = LutealSpacing.md, vertical = LutealSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(LutealSpacing.md)
    ) {
        val subtitleRes = when {
            isPartnerUnpaired -> R.string.duo_subtitle_partner_setup
            state.phase == DuoPhase.NoAccount || state.phase == DuoPhase.NoLink -> R.string.duo_subtitle
            state.phase == DuoPhase.InvitationPending -> R.string.duo_subtitle_pending
            state.phase == DuoPhase.TrackerActive -> R.string.duo_subtitle_tracker
            else -> R.string.duo_subtitle_partner
        }
        ScreenHeader(
            title = stringResource(R.string.duo_title),
            subtitle = stringResource(subtitleRes)
        )
        if (state.phase != DuoPhase.NoAccount) {
            TextButton(onClick = { viewModel.refresh() }) {
                Text(text = stringResource(R.string.duo_refresh))
            }
        }

        if (state.isLoading) {
            CircularProgressIndicator(modifier = Modifier.padding(LutealSpacing.sm))
        }

        val errorMessage = state.errorResId?.let { stringResource(it) } ?: state.error
        errorMessage?.let { error ->
            LutealCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.xs)) {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                    TextButton(onClick = { viewModel.clearError() }) {
                        Text(text = stringResource(R.string.action_close))
                    }
                }
            }
        }

        when {
            isPartnerUnpaired -> PartnerJoinSection(
                hasAccount = state.phase != DuoPhase.NoAccount,
                isLoading = state.isLoading,
                onAcceptLink = { viewModel.acceptInvitation(it, allowAutoRegister = true) },
                onOpenSettings = onOpenSettings
            )
            state.phase == DuoPhase.NoAccount -> NoAccountSection(
                onCreateAccount = { viewModel.beginV2Registration() },
                onOpenSettings = onOpenSettings
            )
            state.phase == DuoPhase.NoLink -> NoLinkSection(
                onCreateInvitation = { viewModel.createInvitation() },
                onAcceptCode = { viewModel.acceptInvitation(it, allowAutoRegister = false) }
            )
            state.phase == DuoPhase.InvitationPending -> InvitationPendingSection(
                state = state,
                onToggleGrant = { field, granted -> viewModel.toggleGrant(field, granted) },
                onTogglePillSharing = { granted -> viewModel.togglePillStatusSharing(granted) },
                pairingCode = state.shareableUrl ?: state.invitation?.pairingCode,
                onCancel = { viewModel.revokeLink() }
            )
            state.phase == DuoPhase.TrackerActive -> TrackerActiveSection(
                state = state,
                onToggleGrant = { field, granted -> viewModel.toggleGrant(field, granted) },
                onTogglePillSharing = { granted -> viewModel.togglePillStatusSharing(granted) },
                onRevoke = { viewModel.revokeLink() },
                onSendSupport = { kind, msg -> viewModel.sendSupportRequest(kind, msg) },
                onAck = { viewModel.ackSupportRequest(it) },
                supportDraft = state.supportDraft,
                onSupportDraftChange = { viewModel.onSupportDraftChange(it) },
                isSendingSupport = state.isSendingSupport,
                onOpenGuideSheet = { showGuideSheet = true }
            )
            state.phase == DuoPhase.PartnerActive -> PartnerActiveSection(
                state = state,
                onTogglePartnerPillReminder = { viewModel.togglePartnerPillReminder(it) },
                onTogglePartnerPillTakenAlert = { viewModel.togglePartnerPillTakenAlert(it) },
                onRevoke = { viewModel.revokeLink() },
                onSendSupport = { kind, msg -> viewModel.sendSupportRequest(kind, msg) },
                onAck = { viewModel.ackSupportRequest(it) },
                onApplyNudge = { text, kind, send -> viewModel.applyQuickNudge(text, kind, send) },
                supportDraft = state.supportDraft,
                onSupportDraftChange = { viewModel.onSupportDraftChange(it) },
                isSendingSupport = state.isSendingSupport,
                onOpenGuideSheet = { showGuideSheet = true }
            )
        }

        V2RegistrationDialog(
            state = state.registrationState,
            onConfirm = viewModel::confirmV2Registration,
            onDismiss = viewModel::dismissV2Registration
        )

        if (showGuideSheet) {
            CyclePhasesGuideSheet(onDismiss = { showGuideSheet = false })
        }
    }
}

// --- Partner setup: paste link in place -------------------------------------

@Composable
private fun PartnerJoinSection(
    hasAccount: Boolean,
    isLoading: Boolean,
    onAcceptLink: (String) -> Unit,
    onOpenSettings: () -> Unit
) {
    var linkInput by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.md)) {
        LutealCard(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.sm)) {
                Text(
                    text = stringResource(R.string.duo_partner_join_title),
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = stringResource(R.string.duo_partner_join_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!hasAccount) {
                    Text(
                        text = stringResource(R.string.duo_partner_join_auto_account_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedTextField(
                    value = linkInput,
                    onValueChange = { linkInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !isLoading,
                    label = { Text(stringResource(R.string.duo_code_label)) },
                    placeholder = { Text(stringResource(R.string.duo_code_hint)) }
                )
                LutealPrimaryButton(
                    text = stringResource(R.string.duo_accept),
                    onClick = { onAcceptLink(linkInput.trim()) },
                    modifier = Modifier.fillMaxWidth(),
                    loading = isLoading,
                    enabled = linkInput.isNotBlank() && !isLoading
                )
                TextButton(
                    onClick = onOpenSettings,
                    enabled = !isLoading
                ) {
                    Text(text = stringResource(R.string.duo_partner_server_settings_action))
                }
            }
        }
    }
}

// --- No account (tracker): create account in place --------------------------

@Composable
private fun NoAccountSection(
    onCreateAccount: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.lg)) {
        LutealEmptyState(
            title = stringResource(R.string.duo_no_account_title),
            body = stringResource(R.string.duo_no_account_body),
            actionText = stringResource(R.string.duo_no_account_create_action),
            onAction = onCreateAccount,
            icon = Icons.Rounded.Favorite,
            modifier = Modifier.padding(top = LutealSpacing.md)
        )
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            TextButton(onClick = onOpenSettings) {
                Text(text = stringResource(R.string.duo_no_account_settings_action))
            }
        }
        LutealCard(
            modifier = Modifier.fillMaxWidth(),
            emphasis = LutealCardEmphasis.QUIET
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.sm)) {
                Text(
                    text = stringResource(R.string.duo_explainer_title),
                    style = MaterialTheme.typography.titleMedium
                )
                DuoExplainerRow(
                    icon = Icons.Rounded.Tune,
                    text = stringResource(R.string.duo_explainer_sharing)
                )
                DuoExplainerRow(
                    icon = Icons.AutoMirrored.Rounded.Undo,
                    text = stringResource(R.string.duo_explainer_reversible)
                )
                DuoExplainerRow(
                    icon = Icons.Rounded.Lock,
                    text = stringResource(R.string.duo_explainer_private)
                )
            }
        }
    }
}

@Composable
private fun DuoExplainerRow(icon: ImageVector, text: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(LutealSpacing.sm),
        verticalAlignment = Alignment.Top
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// --- No link: create or accept ---------------------------------------------

@Composable
private fun NoLinkSection(
    onCreateInvitation: () -> Unit,
    onAcceptCode: (String) -> Unit
) {
    var showCodeEntry by remember { mutableStateOf(false) }
    var codeInput by remember { mutableStateOf("") }

    LutealCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.md)) {
            Text(
                text = stringResource(R.string.duo_not_connected_title),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = stringResource(R.string.duo_not_connected_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            LutealPrimaryButton(
                text = stringResource(R.string.duo_create_invitation),
                onClick = onCreateInvitation,
                modifier = Modifier.fillMaxWidth()
            )

            if (!showCodeEntry) {
                LutealSecondaryButton(
                    text = stringResource(R.string.duo_enter_code),
                    onClick = { showCodeEntry = true },
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                Text(
                    text = stringResource(R.string.duo_code_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = codeInput,
                    onValueChange = { codeInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(R.string.duo_code_label)) }
                )
                LutealPrimaryButton(
                    text = stringResource(R.string.duo_accept),
                    onClick = { onAcceptCode(codeInput.trim()) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = codeInput.isNotBlank()
                )
            }
        }
    }
}

// --- Invitation pending: share the link ------------------------------------

@Composable
private fun InvitationPendingSection(
    state: DuoUiState,
    onToggleGrant: (GrantField, Boolean) -> Unit,
    onTogglePillSharing: (Boolean) -> Unit,
    pairingCode: String?,
    onCancel: () -> Unit
) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    val duoCodeLabel = stringResource(R.string.duo_code_label)

    LutealCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.sm)) {
            Text(
                text = stringResource(R.string.duo_pending_title),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = stringResource(R.string.duo_pending_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            pairingCode?.let { code ->
                Text(
                    text = code,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                // The link carries the encryption key in its fragment, so it
                // must be shared whole: a bare code cannot establish a Duo.
                Text(
                    text = stringResource(R.string.duo_share_link_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val duoCodeLabel = stringResource(R.string.duo_code_label)
                LutealSecondaryButton(
                    text = stringResource(
                        if (copied) R.string.duo_code_copied else R.string.duo_code_copy
                    ),
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        if (clipboard != null) {
                            val clip = android.content.ClipData.newPlainText(
                                duoCodeLabel,
                                code
                            ).apply {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    description.extras = android.os.PersistableBundle().apply {
                                        putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                                    }
                                }
                            }
                            clipboard.setPrimaryClip(clip)
                        }
                        copied = true
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            TextButton(onClick = onCancel) {
                Text(text = stringResource(R.string.duo_revoke))
            }
        }
    }

    DuoGrantsSection(
        state = state,
        onToggleGrant = onToggleGrant,
        onTogglePillSharing = onTogglePillSharing
    )
}

// --- Tracker: grants, preview, revoke ---------------------------------------

@Composable
private fun TrackerActiveSection(
    state: DuoUiState,
    onToggleGrant: (GrantField, Boolean) -> Unit,
    onTogglePillSharing: (Boolean) -> Unit,
    onRevoke: () -> Unit,
    onSendSupport: (SupportKind, String) -> Unit,
    onAck: (String) -> Unit,
    supportDraft: String,
    onSupportDraftChange: (String) -> Unit,
    isSendingSupport: Boolean,
    onOpenGuideSheet: () -> Unit
) {
    var showRevokeDialog by remember { mutableStateOf(false) }

    if (showRevokeDialog) {
        AlertDialog(
            onDismissRequest = { showRevokeDialog = false },
            title = { Text(stringResource(R.string.duo_revoke_dialog_title)) },
            text = { Text(stringResource(R.string.duo_revoke_dialog_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRevokeDialog = false
                        onRevoke()
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(stringResource(R.string.duo_revoke_dialog_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRevokeDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
    LutealCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.xs)) {
            StatusPill(
                text = stringResource(R.string.duo_connected_tracker),
                tone = StatusTone.RECORDED
            )
        }
    }

    DuoGrantsSection(
        state = state,
        onToggleGrant = onToggleGrant,
        onTogglePillSharing = onTogglePillSharing
    )

    // Exact preview of what the partner receives: rendered from the same
    // projection that was sealed and published, not a parallel code path that
    // could drift from it.
    LutealCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.sm)) {
            Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.xxs)) {
                Text(
                    text = stringResource(R.string.duo_preview_title),
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = stringResource(R.string.duo_preview_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            val anyGranted = state.grants.values.any { it } || state.sharePillStatus
            val partnerPhase = state.partnerPhase
            if (!state.keyMissing && anyGranted && partnerPhase is CurrentCyclePhase.Available) {
                PartnerPhaseBadge(
                    phase = partnerPhase,
                    isPillRegimenActive = state.projection?.pillStatus != null
                )
            }
            SharedProjectionList(state = state)
            TextButton(
                onClick = onOpenGuideSheet,
                modifier = Modifier.align(Alignment.End)
            ) {
                Text(text = stringResource(R.string.duo_guide_open_button))
            }
        }
    }

    // Private notes reminder, plus an honest statement of what the server sees.
    LutealCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.xs)) {
            StatusPill(text = stringResource(R.string.private_label), tone = StatusTone.PRIVATE)
            Text(
                text = stringResource(R.string.duo_private_notes_never_shared),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.sync_transport_notice),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    SupportThreadSection(
        requests = state.duoView?.supportRequests,
        messages = state.supportMessages,
        onSendSupport = onSendSupport,
        onAck = onAck,
        supportDraft = supportDraft,
        onSupportDraftChange = onSupportDraftChange,
        isSendingSupport = isSendingSupport
    )

    LutealCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.xs)) {
            Text(
                text = stringResource(R.string.duo_revoke_confirm),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            LutealSecondaryButton(
                text = stringResource(R.string.duo_revoke),
                onClick = { showRevokeDialog = true },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun GrantToggle(
    field: GrantField,
    titleRes: Int,
    descRes: Int,
    state: DuoUiState,
    onToggleGrant: (GrantField, Boolean) -> Unit
) {
    // Default off: sharing is opt-in, never assumed.
    val checked = state.grants[field] ?: false
    val title = stringResource(titleRes)
    val description = stringResource(descRes)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = { onToggleGrant(field, it) }
            ),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .clearAndSetSemantics { contentDescription = "$title. $description" },
            verticalArrangement = Arrangement.spacedBy(LutealSpacing.xxs)
        ) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = null
        )
    }
}

@Composable
private fun BooleanGrantToggle(
    checked: Boolean,
    titleRes: Int,
    descRes: Int,
    onCheckedChange: (Boolean) -> Unit
) {
    val title = stringResource(titleRes)
    val description = stringResource(descRes)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange
            ),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .clearAndSetSemantics { contentDescription = "$title. $description" },
            verticalArrangement = Arrangement.spacedBy(LutealSpacing.xxs)
        ) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = null
        )
    }
}

// --- Partner: the received projection ---------------------------------------

@Composable
private fun PartnerActiveSection(
    state: DuoUiState,
    onTogglePartnerPillReminder: (Boolean) -> Unit,
    onTogglePartnerPillTakenAlert: (Boolean) -> Unit,
    onRevoke: () -> Unit,
    onSendSupport: (SupportKind, String) -> Unit,
    onAck: (String) -> Unit,
    onApplyNudge: (String, SupportKind, Boolean) -> Unit,
    supportDraft: String,
    onSupportDraftChange: (String) -> Unit,
    isSendingSupport: Boolean,
    onOpenGuideSheet: () -> Unit
) {
    var showRevokeDialog by remember { mutableStateOf(false) }

    if (showRevokeDialog) {
        AlertDialog(
            onDismissRequest = { showRevokeDialog = false },
            title = { Text(stringResource(R.string.duo_revoke_dialog_title)) },
            text = { Text(stringResource(R.string.duo_revoke_dialog_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRevokeDialog = false
                        onRevoke()
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text(stringResource(R.string.duo_revoke_dialog_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRevokeDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
    LutealCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.xs)) {
            StatusPill(
                text = stringResource(R.string.duo_connected_partner),
                tone = StatusTone.RECORDED
            )
            Text(
                text = freshnessLabel(state.freshness, state.lastRefreshedAt),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    PartnerGuidanceCard(
        state = state,
        onOpenGuideSheet = onOpenGuideSheet
    )

    LutealCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.xs)) {
            Text(
                text = stringResource(R.string.duo_partner_shared_title),
                style = MaterialTheme.typography.titleMedium
            )
            SharedProjectionList(state = state)
        }
    }

    val sharedPill = state.projection?.pillStatus
    if (sharedPill != null) {
        LutealCard(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.sm)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.duo_partner_pill_card_title),
                        style = MaterialTheme.typography.titleMedium
                    )
                    StatusPill(
                        text = stringResource(
                            when {
                                !sharedPill.isActiveDay -> R.string.today_pill_pause_badge
                                sharedPill.isTaken -> R.string.inspection_pill_taken_badge
                                else -> R.string.inspection_pill_scheduled_badge
                            }
                        ),
                        tone = when {
                            !sharedPill.isActiveDay -> StatusTone.PRIVATE
                            sharedPill.isTaken -> StatusTone.RECORDED
                            else -> StatusTone.ESTIMATED
                        }
                    )
                }

                val subtitle = when {
                    !sharedPill.isActiveDay -> stringResource(
                        R.string.today_pill_pause_day_title,
                        sharedPill.dayInPhase,
                        sharedPill.totalPhaseDays
                    )
                    sharedPill.pauseDays > 0 -> stringResource(
                        R.string.today_pill_active_day_title,
                        sharedPill.dayInPhase,
                        sharedPill.totalPhaseDays
                    )
                    else -> stringResource(
                        R.string.today_pill_active_continuous_title,
                        sharedPill.dayInPhase,
                        sharedPill.totalPhaseDays
                    )
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                BooleanGrantToggle(
                    checked = state.isPartnerPillReminderEnabled,
                    titleRes = R.string.duo_partner_pill_reminder_toggle_title,
                    descRes = R.string.duo_partner_pill_reminder_toggle_desc,
                    onCheckedChange = onTogglePartnerPillReminder
                )

                BooleanGrantToggle(
                    checked = state.isPartnerPillTakenAlertEnabled,
                    titleRes = R.string.duo_partner_pill_taken_alert_toggle_title,
                    descRes = R.string.duo_partner_pill_taken_alert_toggle_desc,
                    onCheckedChange = onTogglePartnerPillTakenAlert
                )
            }
        }
    }

    SupportThreadSection(
        requests = state.duoView?.supportRequests,
        messages = state.supportMessages,
        onSendSupport = onSendSupport,
        onAck = onAck,
        onApplyNudge = onApplyNudge,
        supportDraft = supportDraft,
        onSupportDraftChange = onSupportDraftChange,
        isSendingSupport = isSendingSupport
    )

    LutealCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.xs)) {
            Text(
                text = stringResource(R.string.duo_revoke_confirm),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            LutealSecondaryButton(
                text = stringResource(R.string.duo_revoke),
                onClick = { showRevokeDialog = true },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/**
 * Renders the decrypted projection. Shared by the tracker's preview and the
 * partner's view so the preview cannot drift from what is actually delivered.
 */
@Composable
private fun SharedProjectionList(state: DuoUiState) {
    val projection = state.projection
    val locale = LocalConfiguration.current.locales[0]
    val anyGranted = state.grants.values.any { it } || state.sharePillStatus || projection?.pillStatus != null
    val isTracker = state.phase == DuoPhase.TrackerActive

    when {
        // The link key lives only on the paired devices. Without it the payload
        // cannot be read here and the Duo has to be re-paired.
        state.keyMissing -> Text(
            text = stringResource(R.string.duo_key_missing),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        !anyGranted -> Text(
            text = stringResource(
                if (isTracker) R.string.duo_preview_no_grants
                else R.string.duo_partner_view_no_grants
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        projection == null -> Text(
            text = stringResource(R.string.duo_view_no_observations),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        else -> {
            val items = buildList {
                projection.cycleDay?.let {
                    add(stringResource(R.string.duo_view_cycle_day, it))
                }
                projection.periodEstimate?.let {
                    add(
                        stringResource(
                            R.string.duo_view_estimate,
                            LocalizedDateFormatter.formatShortDate(LocalDate.parse(it.windowStart), locale),
                            LocalizedDateFormatter.formatShortDate(LocalDate.parse(it.windowEnd), locale)
                        )
                    )
                }
                projection.mood?.let {
                    add(stringResource(R.string.duo_view_mood, it.level))
                }
                projection.energy?.let {
                    add(stringResource(R.string.duo_view_energy, it.level))
                }
                projection.pillStatus?.let { pill ->
                    val line = when {
                        !pill.isActiveDay -> stringResource(
                            R.string.duo_view_pill_pause,
                            pill.dayInPhase,
                            pill.totalPhaseDays
                        )
                        pill.isTaken -> stringResource(
                            R.string.duo_view_pill_taken,
                            pill.dayInPhase,
                            pill.totalPhaseDays
                        )
                        else -> stringResource(
                            R.string.duo_view_pill_pending,
                            pill.dayInPhase,
                            pill.totalPhaseDays
                        )
                    }
                    add(line)
                }
            }

            if (items.isEmpty()) {
                Text(
                    text = stringResource(R.string.duo_view_no_observations),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                items.forEach { item ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(LutealSpacing.xs),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(text = item, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun DuoGrantsSection(
    state: DuoUiState,
    onToggleGrant: (GrantField, Boolean) -> Unit,
    onTogglePillSharing: (Boolean) -> Unit
) {
    LutealCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.sm)) {
            Text(
                text = stringResource(R.string.duo_sharing_title),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = stringResource(R.string.duo_sharing_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Text(
                text = stringResource(R.string.duo_cycle_group_title),
                style = MaterialTheme.typography.titleSmall
            )
            GrantToggle(
                field = GrantField.CYCLE_DAY,
                titleRes = R.string.duo_share_cycle_day,
                descRes = R.string.duo_share_cycle_day_desc,
                state = state,
                onToggleGrant = onToggleGrant
            )
            GrantToggle(
                field = GrantField.PERIOD_ESTIMATE,
                titleRes = R.string.duo_share_estimate,
                descRes = R.string.duo_share_estimate_desc,
                state = state,
                onToggleGrant = onToggleGrant
            )
            if (state.isPillRegimenEnabled || state.sharePillStatus) {
                BooleanGrantToggle(
                    checked = state.sharePillStatus,
                    titleRes = R.string.duo_share_pill_status,
                    descRes = R.string.duo_share_pill_status_desc,
                    onCheckedChange = onTogglePillSharing
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Text(
                text = stringResource(R.string.duo_feelings_group_title),
                style = MaterialTheme.typography.titleSmall
            )
            Text(
                text = stringResource(R.string.duo_feelings_group_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            GrantToggle(
                field = GrantField.MOOD,
                titleRes = R.string.duo_share_mood,
                descRes = R.string.duo_share_mood_desc,
                state = state,
                onToggleGrant = onToggleGrant
            )
            GrantToggle(
                field = GrantField.ENERGY,
                titleRes = R.string.duo_share_energy,
                descRes = R.string.duo_share_energy_desc,
                state = state,
                onToggleGrant = onToggleGrant
            )
            GrantToggle(
                field = GrantField.SUPPORT_REQUESTS,
                titleRes = R.string.duo_share_support,
                descRes = R.string.duo_share_support_desc,
                state = state,
                onToggleGrant = onToggleGrant
            )
        }
    }
}

// --- Support thread ---------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SupportThreadSection(
    requests: List<SupportRequest>?,
    messages: Map<String, String>,
    onSendSupport: (SupportKind, String) -> Unit,
    onAck: (String) -> Unit,
    supportDraft: String,
    onSupportDraftChange: (String) -> Unit,
    isSendingSupport: Boolean,
    onApplyNudge: ((String, SupportKind, Boolean) -> Unit)? = null
) {
    val locale = LocalConfiguration.current.locales[0]
    LutealCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.sm)) {
            Text(
                text = stringResource(R.string.duo_support_title),
                style = MaterialTheme.typography.titleMedium
            )

            if (requests.isNullOrEmpty()) {
                Text(
                    text = stringResource(R.string.duo_support_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                requests.forEach { request ->
                    Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.xxs)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Falls back to the kind label when the message
                            // cannot be decrypted: kind is plaintext routing
                            // metadata and is always available.
                            Text(
                                text = messages[request.id.toString()]
                                    ?: stringResource(
                                        when (request.kind) {
                                            SupportKind.COMFORT ->
                                                R.string.duo_support_kind_comfort
                                            SupportKind.PRACTICAL ->
                                                R.string.duo_support_kind_practical
                                            SupportKind.SPACE ->
                                                R.string.duo_support_kind_space
                                            else -> R.string.duo_support_kind_general
                                        }
                                    ),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f)
                            )
                            if (request.acknowledgedAt == null) {
                                TextButton(onClick = { onAck(request.id.toString()) }) {
                                    Text(text = stringResource(R.string.duo_support_ack))
                                }
                            } else {
                                Text(
                                    text = stringResource(R.string.duo_support_acked),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Text(
                            text = LocalizedDateFormatter.formatShortDate(
                                request.createdAt.toLocalDate(),
                                locale
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }

            if (onApplyNudge != null) {
                Text(
                    text = stringResource(R.string.duo_quick_nudges_label),
                    style = MaterialTheme.typography.labelLarge
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(LutealSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(LutealSpacing.xs)
                ) {
                    QuickSupportNudges.ALL.forEach { nudge ->
                        val text = nudgeText(nudge.textResName)
                        FilterChip(
                            selected = false,
                            onClick = { onApplyNudge(text, nudge.kind, true) },
                            label = { Text(text) },
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
            }

            OutlinedTextField(
                value = supportDraft,
                onValueChange = onSupportDraftChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.duo_support_hint)) }
            )
            LutealPrimaryButton(
                text = stringResource(R.string.duo_support_send),
                onClick = { onSendSupport(SupportKind.GENERAL, supportDraft.trim()) },
                modifier = Modifier.fillMaxWidth(),
                enabled = supportDraft.isNotBlank(),
                loading = isSendingSupport
            )
        }
    }
}

@Composable
internal fun PartnerPhaseBadge(
    phase: CurrentCyclePhase.Available,
    modifier: Modifier = Modifier,
    isPillRegimenActive: Boolean = false
) {
    val tone = phaseTone(phase.phase)
    val anchorText = if (isPillRegimenActive && phase.phase == CyclePhase.MENSTRUAL) {
        stringResource(R.string.phase_recorded_bleeding_pill)
    } else {
        phaseAnchorLabel(phase.phase)
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(LutealSpacing.xxs)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LutealSpacing.xs)
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(tone.content, CircleShape)
                )
                Text(
                    text = anchorText,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = tone.content
                )
            }
            Spacer(Modifier.width(LutealSpacing.xs))
            StatusPill(
                text = stringResource(
                    if (phase.certainty == PhaseCertainty.RECORDED) {
                        R.string.recorded_label
                    } else {
                        R.string.duo_phase_badge_estimated
                    }
                ),
                tone = if (phase.certainty == PhaseCertainty.RECORDED) {
                    StatusTone.RECORDED
                } else {
                    StatusTone.ESTIMATED
                }
            )
        }
        if (phase.phase == CyclePhase.OVULATORY) {
            Text(
                text = stringResource(R.string.duo_phase_ovulatory_disclaimer),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun PartnerGuidanceCard(
    state: DuoUiState,
    onOpenGuideSheet: () -> Unit
) {
    val uriHandler = LocalUriHandler.current
    val tip = state.partnerTip
    val partnerPhase = state.partnerPhase

    LutealCard(modifier = Modifier.fillMaxWidth(), emphasis = LutealCardEmphasis.QUIET) {
        Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.sm)) {
            if (partnerPhase is CurrentCyclePhase.Available) {
                PartnerPhaseBadge(
                    phase = partnerPhase,
                    isPillRegimenActive = state.projection?.pillStatus != null
                )

                val capsule = PartnerPhaseCapsules.forPhase(partnerPhase.phase)
                val capsuleDesc = phaseCapsuleDescription(partnerPhase.phase)

                Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.xxs)) {
                    Text(
                        text = stringResource(R.string.duo_capsule_label),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = capsuleDesc,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.fact_source_label, capsule.source),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        val capsuleA11y = stringResource(R.string.fact_view_source_named, capsule.source)
                        TextButton(
                            onClick = { uriHandler.openUri(capsule.url) },
                            modifier = Modifier.semantics { contentDescription = capsuleA11y }
                        ) {
                            Text(text = stringResource(R.string.fact_view_source))
                        }
                    }
                }

                if (tip != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.xxs)) {
                        Text(
                            text = partnerTipTitle(tip.id),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = partnerTipMessage(tip.id),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.fact_source_label, tip.source),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            val tipA11y = stringResource(R.string.fact_view_source_named, tip.source)
                            TextButton(
                                onClick = { uriHandler.openUri(tip.url) },
                                modifier = Modifier.semantics { contentDescription = tipA11y }
                            ) {
                                Text(text = stringResource(R.string.fact_view_source))
                            }
                        }
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Start
                ) {
                    TextButton(onClick = onOpenGuideSheet) {
                        Text(text = stringResource(R.string.duo_guide_open_button))
                    }
                }
            } else {
                val reason = (partnerPhase as? CurrentCyclePhase.Indeterminate)?.reason
                val titleRes = when (reason) {
                    PhaseIndeterminateReason.ESTIMATE_NOT_SHARED -> R.string.partner_guidance_indeterminate_estimate_not_shared_title
                    PhaseIndeterminateReason.EARLY_CYCLE_WITHOUT_BLEEDING_DETAIL -> R.string.partner_guidance_indeterminate_early_cycle_title
                    PhaseIndeterminateReason.PHASE_TRANSITION -> R.string.partner_guidance_indeterminate_transition_title
                    PhaseIndeterminateReason.NEXT_PERIOD_WINDOW -> R.string.partner_guidance_indeterminate_period_window_title
                    PhaseIndeterminateReason.HORMONAL_CONTRACEPTION -> R.string.partner_guidance_indeterminate_hormonal_contraception_title
                    else -> R.string.partner_guidance_indeterminate_title
                }
                val bodyRes = when (reason) {
                    PhaseIndeterminateReason.ESTIMATE_NOT_SHARED -> R.string.partner_guidance_indeterminate_estimate_not_shared_body
                    PhaseIndeterminateReason.EARLY_CYCLE_WITHOUT_BLEEDING_DETAIL -> R.string.partner_guidance_indeterminate_early_cycle_body
                    PhaseIndeterminateReason.PHASE_TRANSITION -> R.string.partner_guidance_indeterminate_transition_body
                    PhaseIndeterminateReason.NEXT_PERIOD_WINDOW -> R.string.partner_guidance_indeterminate_period_window_body
                    PhaseIndeterminateReason.HORMONAL_CONTRACEPTION -> R.string.partner_guidance_indeterminate_hormonal_contraception_body
                    else -> R.string.partner_guidance_indeterminate_body
                }
                Text(
                    text = stringResource(titleRes),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = stringResource(bodyRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Start
                ) {
                    TextButton(onClick = onOpenGuideSheet) {
                        Text(text = stringResource(R.string.duo_guide_open_button))
                    }
                }
            }
        }
    }
}

@Composable
private fun freshnessLabel(freshness: WidgetFreshness, refreshedAt: java.time.Instant?): String {
    val stamp = refreshedAt?.let {
        LocalizedDateFormatter.formatShortDate(it.atZone(java.time.ZoneId.systemDefault()).toLocalDate(), LocalConfiguration.current.locales[0])
    }.orEmpty()
    return when (freshness) {
        WidgetFreshness.CURRENT -> stringResource(R.string.duo_freshness_current, stamp)
        WidgetFreshness.AGING -> stringResource(R.string.duo_freshness_aging, stamp)
        WidgetFreshness.STALE -> stringResource(R.string.duo_freshness_stale, stamp)
    }
}

@Composable
private fun nudgeText(name: String): String = stringResource(
    when (name) {
        "duo_nudge_groceries" -> R.string.duo_nudge_groceries
        "duo_nudge_cook_dinner" -> R.string.duo_nudge_cook_dinner
        "duo_nudge_quiet_evening" -> R.string.duo_nudge_quiet_evening
        "duo_nudge_warm_drink" -> R.string.duo_nudge_warm_drink
        "duo_nudge_here_if_needed" -> R.string.duo_nudge_here_if_needed
        else -> R.string.duo_nudge_take_rest
    }
)

@Composable
private fun partnerTipTitle(id: String): String {
    val resId = when (id) {
        "partner_menstrual_comfort" -> R.string.partner_tip_partner_menstrual_comfort
        "partner_menstrual_space" -> R.string.partner_tip_partner_menstrual_space
        "partner_menstrual_listen" -> R.string.partner_tip_partner_menstrual_listen
        "partner_menstrual_endo_support" -> R.string.partner_tip_partner_menstrual_endo_support
        "partner_follicular_energy_varies" -> R.string.partner_tip_partner_follicular_energy_varies
        "partner_follicular_no_script" -> R.string.partner_tip_partner_follicular_no_script
        "partner_follicular_pcos_support" -> R.string.partner_tip_partner_follicular_pcos_support
        "partner_ovulatory_not_certain" -> R.string.partner_tip_partner_ovulatory_not_certain
        "partner_ovulatory_ask" -> R.string.partner_tip_partner_ovulatory_ask
        "partner_luteal_progesterone" -> R.string.partner_tip_partner_luteal_progesterone
        "partner_luteal_communication" -> R.string.partner_tip_partner_luteal_communication
        "partner_luteal_practical" -> R.string.partner_tip_partner_luteal_practical
        "partner_luteal_pmdd_space" -> R.string.partner_tip_partner_luteal_pmdd_space
        "partner_perimeno_support" -> R.string.partner_tip_partner_perimeno_support
        else -> null
    }
    return if (resId != null) stringResource(resId) else ""
}

@Composable
private fun partnerTipMessage(id: String): String {
    val resId = when (id) {
        "partner_menstrual_comfort" -> R.string.partner_tip_partner_menstrual_comfort_message
        "partner_menstrual_space" -> R.string.partner_tip_partner_menstrual_space_message
        "partner_menstrual_listen" -> R.string.partner_tip_partner_menstrual_listen_message
        "partner_menstrual_endo_support" -> R.string.partner_tip_partner_menstrual_endo_support_message
        "partner_follicular_energy_varies" -> R.string.partner_tip_partner_follicular_energy_varies_message
        "partner_follicular_no_script" -> R.string.partner_tip_partner_follicular_no_script_message
        "partner_follicular_pcos_support" -> R.string.partner_tip_partner_follicular_pcos_support_message
        "partner_ovulatory_not_certain" -> R.string.partner_tip_partner_ovulatory_not_certain_message
        "partner_ovulatory_ask" -> R.string.partner_tip_partner_ovulatory_ask_message
        "partner_luteal_progesterone" -> R.string.partner_tip_partner_luteal_progesterone_message
        "partner_luteal_communication" -> R.string.partner_tip_partner_luteal_communication_message
        "partner_luteal_practical" -> R.string.partner_tip_partner_luteal_practical_message
        "partner_luteal_pmdd_space" -> R.string.partner_tip_partner_luteal_pmdd_space_message
        "partner_perimeno_support" -> R.string.partner_tip_partner_perimeno_support_message
        else -> null
    }
    return if (resId != null) stringResource(resId) else ""
}
