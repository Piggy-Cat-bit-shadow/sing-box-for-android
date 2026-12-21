package io.nekohasekai.sfa.compose.component

import android.content.Intent
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.update.UpdateState
import io.nekohasekai.sfa.vendor.Vendor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * The one status-driven dialog for the whole update install lifecycle (manual settings entry, main
 * screen prompt and the state left by the background worker): download progress, verifying,
 * committing, awaiting the unknown-sources grant, awaiting the system confirmation, success,
 * failure and cancellation. It replaces the two screen-local "download job" dialogs that hid all
 * post-commit state.
 */
@Composable
fun UpdateInstallDialog() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by UpdateState.installStatus
    val progress by UpdateState.downloadProgress

    fun launchUpdate() {
        val info = UpdateState.updateInfo.value ?: return
        scope.launch {
            try {
                Vendor.downloadAndInstall(context, info)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // UpdateInstallFlow / Vendor recorded the observable Failed/AwaitingPermission state.
            }
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (UpdateState.installStatus.value == UpdateState.InstallStatus.AwaitingPermission &&
            Vendor.canInstallFromUnknownSources(context)
        ) {
            // Back from the grant screen: re-verify and continue the user-initiated update.
            launchUpdate()
        }
    }

    fun launchPendingConfirmation() {
        val pending = UpdateState.pendingUserAction.value
        if (pending == null || !UpdateState.isCurrentOperation(pending.operationId)) {
            // A click that arrives after the pending state was cleared/replaced must never touch a
            // newer operation. Only the exact operation that received the confirmation may use it.
            Log.w("UpdateInstallDialog", "Ignoring Continue click without a current pending confirmation")
            return
        }
        val confirmIntent = pending.confirmIntent
        if (confirmIntent == null) {
            UpdateState.updateInstallStatus(
                pending.operationId,
                UpdateState.InstallStatus.Failed("Missing package installer confirmation intent"),
            )
            return
        }
        try {
            context.startActivity(Intent(confirmIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            UpdateState.updateInstallStatus(
                pending.operationId,
                UpdateState.InstallStatus.Failed(
                    context.getString(
                        R.string.update_install_open_confirm_failed,
                        e.message ?: e.toString(),
                    ),
                ),
            )
        }
    }

    when (val current = status) {
        UpdateState.InstallStatus.Idle -> Unit
        UpdateState.InstallStatus.Downloading -> AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.update)) },
            text = {
                Column {
                    val value = progress
                    Text(
                        if (value != null) {
                            "${stringResource(R.string.downloading)} ${(value * 100).toInt()}%"
                        } else {
                            stringResource(R.string.downloading)
                        },
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    if (value != null) {
                        LinearProgressIndicator(
                            progress = { value },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { UpdateState.cancelActiveInstall() }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
        UpdateState.InstallStatus.Verifying -> StageDialog(
            R.string.update_install_verifying,
            onCancel = { UpdateState.cancelActiveInstall() },
        )
        UpdateState.InstallStatus.Committing -> StageDialog(
            R.string.update_install_committing,
            onCancel = { UpdateState.cancelActiveInstall() },
        )
        // Root/Shizuku commit started: no Cancel button (cancelActiveInstall also refuses).
        UpdateState.InstallStatus.Installing -> StageDialog(
            R.string.update_install_installing,
            onCancel = null,
        )
        // PackageInstaller session committed and waiting for the async callback: not cancellable.
        UpdateState.InstallStatus.Submitted -> StageDialog(
            R.string.update_install_submitted,
            onCancel = null,
        )
        UpdateState.InstallStatus.AwaitingPermission -> AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.update)) },
            text = { Text(stringResource(R.string.update_install_awaiting_permission)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (!Vendor.openInstallPermissionSettings(context)) {
                            UpdateState.failActiveOperation(
                                context.getString(
                                    R.string.update_install_open_settings_failed,
                                    context.packageName,
                                ),
                            )
                        }
                    },
                ) {
                    Text(stringResource(R.string.update_install_grant_permission))
                }
            },
            dismissButton = {
                TextButton(onClick = { UpdateState.cancelActiveInstall() }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
        UpdateState.InstallStatus.PendingUserAction -> AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.update)) },
            text = { Text(stringResource(R.string.update_install_pending_user_action)) },
            confirmButton = {
                TextButton(onClick = { launchPendingConfirmation() }) {
                    Text(stringResource(R.string.update_install_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { UpdateState.cancelActiveInstall() }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
        is UpdateState.InstallStatus.Recovering -> when (val recovery = current.recovery) {
            is io.nekohasekai.sfa.update.InstallRecovery.PendingSystemSession -> AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.update)) },
                text = { Text(stringResource(R.string.update_install_recovery_pending)) },
                confirmButton = {
                    TextButton(onClick = { UpdateState.resolveRecoveryByAbandon() }) {
                        Text(stringResource(R.string.update_install_recovery_abandon))
                    }
                },
            )
            is io.nekohasekai.sfa.update.InstallRecovery.UnknownResult -> AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.update)) },
                text = { Text(stringResource(R.string.update_install_recovery_unknown)) },
                confirmButton = {
                    TextButton(onClick = { UpdateState.acknowledgeUnknownResult() }) {
                        Text(stringResource(R.string.update_install_recovery_ack))
                    }
                },
            )
        }
        UpdateState.InstallStatus.Success -> AlertDialog(
            onDismissRequest = { UpdateState.resetInstallStatus() },
            title = { Text(stringResource(R.string.update)) },
            text = { Text(stringResource(R.string.update_install_success)) },
            confirmButton = {
                TextButton(onClick = { UpdateState.resetInstallStatus() }) {
                    Text(stringResource(R.string.ok))
                }
            },
        )
        UpdateState.InstallStatus.Cancelled -> AlertDialog(
            onDismissRequest = { UpdateState.resetInstallStatus() },
            title = { Text(stringResource(R.string.update)) },
            text = { Text(stringResource(R.string.update_install_cancelled)) },
            confirmButton = {
                TextButton(onClick = { UpdateState.resetInstallStatus() }) {
                    Text(stringResource(R.string.ok))
                }
            },
        )
        is UpdateState.InstallStatus.Failed -> AlertDialog(
            onDismissRequest = { UpdateState.resetInstallStatus() },
            title = { Text(stringResource(R.string.update_install_failed)) },
            text = { Text(current.error, color = MaterialTheme.colorScheme.error) },
            confirmButton = {
                TextButton(onClick = { UpdateState.resetInstallStatus() }) {
                    Text(stringResource(R.string.ok))
                }
            },
        )
    }
}

@Composable
private fun StageDialog(message: Int, onCancel: (() -> Unit)?) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.update)) },
        text = { Text(stringResource(message)) },
        confirmButton = {
            if (onCancel != null) {
                TextButton(onClick = onCancel) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        },
    )
}
