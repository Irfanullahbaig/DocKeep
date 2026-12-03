package com.dockeep.app.ui.account

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.PersonRemove
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dockeep.app.ui.LocalAppContainer
import com.dockeep.app.ui.components.SoftCard
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private enum class Confirm { RESTORE, DELETE_BACKUP, DELETE_ACCOUNT }

/** "Account and backup" card at the top of Settings. */
@Composable
fun CloudSection(
    viewModel: AccountViewModel,
    onOpenSignIn: () -> Unit,
    onMessage: (String) -> Unit
) {
    val user by viewModel.user.collectAsStateWithLifecycle()
    val status by viewModel.backupStatus.collectAsStateWithLifecycle()
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val lock = LocalAppContainer.current.appLockController
    val currentOnMessage by rememberUpdatedState(onMessage)
    var confirm by remember { mutableStateOf<Confirm?>(null) }

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        lock.cancelExternalActivity()
        viewModel.onDriveConsentResult(result.resultCode, result.data)
    }
    LaunchedEffect(ui.driveConsent) {
        val pending = ui.driveConsent ?: return@LaunchedEffect
        viewModel.markDriveConsentLaunched()
        lock.expectExternalActivity()
        runCatching { consent.launch(IntentSenderRequest.Builder(pending.intentSender).build()) }
            .onFailure {
                lock.cancelExternalActivity()
                viewModel.onDriveConsentResult(android.app.Activity.RESULT_CANCELED, null)
            }
    }
    LaunchedEffect(ui.message) {
        ui.message?.let {
            currentOnMessage(it)
            viewModel.consumeMessage()
        }
    }

    SoftCard(Modifier.fillMaxWidth()) {
        val signedIn = user
        if (signedIn == null) {
            ListItem(
                headlineContent = { Text("Sign in or create an account") },
                supportingContent = {
                    Text("Back up your documents to your own Google Drive and get them back on a new phone")
                },
                leadingContent = { Icon(Icons.Rounded.AccountCircle, contentDescription = null) },
                modifier = Modifier.clickable(onClick = onOpenSignIn)
            )
            return@SoftCard
        }

        ListItem(
            headlineContent = { Text(signedIn.label) },
            supportingContent = {
                Text(if (signedIn.provider == "google") "Signed in with Google" else "Signed in with email")
            },
            leadingContent = { Icon(Icons.Rounded.AccountCircle, contentDescription = null) }
        )
        ui.busyLabel?.let { label ->
            Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                Text(label, style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        }
        ListItem(
            headlineContent = { Text("Automatic backup") },
            supportingContent = { Text("Once a day to your Google Drive, only when something changed") },
            trailingContent = {
                Switch(checked = status.autoBackup, onCheckedChange = viewModel::setAutoBackup, enabled = !ui.busy)
            }
        )
        if (status.needsDriveApproval && status.autoBackup) {
            Text(
                "Automatic backup is paused. Tap “Back up now” to allow Google Drive access again.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
        }
        ListItem(
            headlineContent = { Text("Back up now") },
            supportingContent = {
                Text(status.lastBackupAt?.let { "Last backup: ${it.asDateTime()}" } ?: "Not backed up from this phone yet")
            },
            leadingContent = { Icon(Icons.Rounded.Backup, contentDescription = null) },
            modifier = Modifier.clickable(enabled = !ui.busy) { viewModel.backUpNow() }
        )
        ListItem(
            headlineContent = { Text("Restore from Google Drive") },
            supportingContent = { Text("Replace the documents on this phone with your Drive backup") },
            leadingContent = { Icon(Icons.Rounded.Restore, contentDescription = null) },
            modifier = Modifier.clickable(enabled = !ui.busy) { confirm = Confirm.RESTORE }
        )
        ListItem(
            headlineContent = { Text("Delete Drive backup") },
            supportingContent = { Text("Remove DocKeep’s backup from your Google Drive") },
            leadingContent = { Icon(Icons.Rounded.CloudOff, contentDescription = null) },
            modifier = Modifier.clickable(enabled = !ui.busy) { confirm = Confirm.DELETE_BACKUP }
        )
        ListItem(
            headlineContent = { Text("Sign out") },
            leadingContent = { Icon(Icons.AutoMirrored.Rounded.Logout, contentDescription = null) },
            modifier = Modifier.clickable(enabled = !ui.busy) { viewModel.signOut() }
        )
        ListItem(
            headlineContent = { Text("Delete account", color = MaterialTheme.colorScheme.error) },
            leadingContent = {
                Icon(Icons.Rounded.PersonRemove, contentDescription = null, tint = MaterialTheme.colorScheme.error)
            },
            modifier = Modifier.clickable(enabled = !ui.busy) { confirm = Confirm.DELETE_ACCOUNT }
        )
    }

    confirm?.let { which ->
        val (title, text, action) = when (which) {
            Confirm.RESTORE -> Triple(
                "Restore from Google Drive?",
                "The documents on this phone will be replaced with your latest Drive backup.",
                "Restore"
            )
            Confirm.DELETE_BACKUP -> Triple(
                "Delete your Drive backup?",
                "DocKeep’s backup will be removed from your Google Drive. Documents on this phone stay.",
                "Delete backup"
            )
            Confirm.DELETE_ACCOUNT -> Triple(
                "Delete your account?",
                "Your DocKeep account will be removed. Documents on this phone stay. " +
                    "To remove your Google Drive backup too, delete it first.",
                "Delete account"
            )
        }
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(title) },
            text = { Text(text) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    when (which) {
                        Confirm.RESTORE -> viewModel.restoreFromDrive()
                        Confirm.DELETE_BACKUP -> viewModel.deleteDriveBackup()
                        Confirm.DELETE_ACCOUNT -> viewModel.deleteAccount()
                    }
                }) { Text(action) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } }
        )
    }
}

private fun Long.asDateTime(): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .format(Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault()))
