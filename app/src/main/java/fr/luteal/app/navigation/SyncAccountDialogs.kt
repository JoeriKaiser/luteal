package fr.luteal.app.navigation

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import fr.luteal.app.R
import fr.luteal.core.designsystem.component.LutealCheckboxRow
import fr.luteal.core.designsystem.component.LutealSecondaryButton
import fr.luteal.core.designsystem.theme.LutealSpacing

internal fun formatRecoveryCodeForDisplay(code: String): String {
    if (!code.startsWith("LTL2-")) return code
    val groups = code.split("-")
    return if (groups.size == 8) {
        groups.take(4).joinToString("-") + "\n" + groups.drop(4).joinToString("-")
    } else {
        code
    }
}

@Composable
internal fun RecoveryCodeBox(code: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = formatRecoveryCodeForDisplay(code),
            style = MaterialTheme.typography.titleSmall,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = LutealSpacing.md, vertical = LutealSpacing.sm)
        )
    }
}

internal fun copySensitiveRecoveryCode(context: Context, label: String, code: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
    if (clipboard != null) {
        val clip = android.content.ClipData.newPlainText(label, code).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                description.extras = android.os.PersistableBundle().apply {
                    putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        clipboard.setPrimaryClip(clip)
    }
}

@Composable
internal fun V2RegistrationDialog(
    state: V2RegistrationState,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    if (state is V2RegistrationState.Idle) return

    val context = LocalContext.current
    val codeLabel = stringResource(R.string.settings_sync_account_code_title)
    val recoveryCode = when (state) {
        is V2RegistrationState.ReviewCode -> state.recoveryCode
        is V2RegistrationState.Submitting -> state.recoveryCode
        is V2RegistrationState.Error -> state.recoveryCode
        V2RegistrationState.Idle -> ""
    }
    var acknowledged by rememberSaveable(recoveryCode) { mutableStateOf(false) }
    var copied by remember(recoveryCode) { mutableStateOf(false) }
    val submitting = state is V2RegistrationState.Submitting

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text(stringResource(R.string.settings_sync_setup_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(LutealSpacing.sm)) {
                Text(
                    text = stringResource(R.string.settings_sync_setup_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                RecoveryCodeBox(code = recoveryCode)
                LutealSecondaryButton(
                    text = if (copied) stringResource(R.string.settings_sync_account_code_copied)
                    else stringResource(R.string.settings_sync_account_code_copy),
                    onClick = {
                        copySensitiveRecoveryCode(context, codeLabel, recoveryCode)
                        copied = true
                    },
                    enabled = !submitting,
                    modifier = Modifier.fillMaxWidth()
                )
                LutealCheckboxRow(
                    title = stringResource(R.string.settings_sync_setup_checkbox),
                    checked = acknowledged,
                    onCheckedChange = { if (!submitting) acknowledged = it }
                )
                if (submitting) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(LutealSpacing.sm)
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = stringResource(R.string.settings_sync_setup_in_progress),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                if (state is V2RegistrationState.Error) {
                    val errText = state.messageResId?.let { stringResource(it) } ?: state.message.orEmpty()
                    Text(
                        text = errText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = acknowledged && !submitting
            ) {
                Text(stringResource(R.string.settings_sync_setup_confirm))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !submitting
            ) {
                Text(stringResource(R.string.action_close))
            }
        }
    )
}
