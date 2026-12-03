package com.dockeep.app.ui.account

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dockeep.app.cloud.AccountUser
import com.dockeep.app.cloud.CloudAccount
import com.dockeep.app.cloud.CloudBackup
import com.dockeep.app.cloud.CloudBackupStatus
import com.dockeep.app.cloud.CloudException
import com.dockeep.app.cloud.DriveAccess
import com.dockeep.app.cloud.DriveBackup
import com.dockeep.app.data.repository.DocumentRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AccountUiState(
    val busyLabel: String? = null,
    val message: String? = null,
    /** Set when Google needs the user to allow Drive access; the screen launches it. */
    val driveConsent: PendingIntent? = null,
    /** Set after a successful sign-in, so the sign-in screen can close itself. */
    val signedInJustNow: Boolean = false,
    val resetEmailSentTo: String? = null
) {
    val busy: Boolean get() = busyLabel != null
}

private enum class DriveAction { BACK_UP, RESTORE, DELETE_BACKUP }

class AccountViewModel(
    private val account: CloudAccount,
    private val cloudBackup: CloudBackup,
    private val drive: DriveBackup,
    private val documents: DocumentRepository
) : ViewModel() {
    val user: StateFlow<AccountUser?> = account.user
    val backupStatus: StateFlow<CloudBackupStatus> = cloudBackup.status
    val googleSignInReady: Boolean get() = account.isGoogleSignInConfigured

    private val _ui = MutableStateFlow(AccountUiState())
    val ui: StateFlow<AccountUiState> = _ui.asStateFlow()

    private var pendingDriveAction: DriveAction? = null

    fun signInWithGoogle(activity: Activity) = run("Signing in…") {
        if (account.signInWithGoogle(activity)) afterSignIn()
    }

    fun signInWithEmail(email: String, password: String) {
        if (!validate(email, password)) return
        run("Signing in…") {
            account.signInWithEmail(email, password)
            afterSignIn()
        }
    }

    fun createAccount(email: String, password: String) {
        if (!validate(email, password)) return
        run("Creating your account…") {
            account.createEmailAccount(email, password)
            afterSignIn()
        }
    }

    fun sendPasswordReset(email: String) {
        if (!email.looksLikeEmail()) {
            show("Type your email address first.")
            return
        }
        run("Sending…") {
            account.sendPasswordReset(email)
            _ui.update { it.copy(resetEmailSentTo = email.trim()) }
            show("Check ${email.trim()} for a link to reset your password.")
        }
    }

    fun signOut() = run("Signing out…") {
        account.signOut()
        cloudBackup.reset()
        show("Signed out. Your documents are still on this phone.")
    }

    fun deleteAccount() = run("Deleting your account…") {
        account.deleteAccount()
        cloudBackup.reset()
        show("Your account was deleted. Your documents are still on this phone.")
    }

    fun backUpNow() = withDrive(DriveAction.BACK_UP)
    fun restoreFromDrive() = withDrive(DriveAction.RESTORE)
    fun deleteDriveBackup() = withDrive(DriveAction.DELETE_BACKUP)

    fun setAutoBackup(enabled: Boolean) {
        cloudBackup.setAutoBackup(enabled)
        // Turning it on is a good moment to make sure Drive access is approved.
        if (enabled && backupStatus.value.lastBackupAt == null) backUpNow()
    }

    /** Called with the result of the Drive consent screen launched from [AccountUiState.driveConsent]. */
    fun onDriveConsentResult(resultCode: Int, data: Intent?) {
        val action = pendingDriveAction
        pendingDriveAction = null
        _ui.update { it.copy(driveConsent = null) }
        if (action == null) return
        if (resultCode != Activity.RESULT_OK) {
            show("DocKeep needs Google Drive access to back up your documents.")
            return
        }
        run(labelFor(action)) {
            perform(action, drive.tokenFrom(data))
        }
    }

    /** The consent screen is open; clear it so it isn't launched twice (e.g. after rotation). */
    fun markDriveConsentLaunched() = _ui.update { it.copy(driveConsent = null) }

    fun consumeMessage() = _ui.update { it.copy(message = null) }
    fun consumeSignedIn() = _ui.update { it.copy(signedInJustNow = false) }

    private fun withDrive(action: DriveAction) = run(labelFor(action)) {
        when (val access = drive.requestAccess()) {
            is DriveAccess.Granted -> perform(action, access.token)
            is DriveAccess.NeedsConsent -> {
                pendingDriveAction = action
                _ui.update { it.copy(driveConsent = access.intent) }
            }
        }
    }

    private suspend fun perform(action: DriveAction, token: String) {
        when (action) {
            DriveAction.BACK_UP -> {
                cloudBackup.backUp(token)
                cloudBackup.ensureScheduled()
                show("Backed up to your Google Drive.")
            }
            DriveAction.RESTORE -> {
                if (cloudBackup.restore(token)) {
                    show("Restored your documents from Google Drive.")
                } else {
                    show("No DocKeep backup was found in this Google account’s Drive.")
                }
            }
            DriveAction.DELETE_BACKUP -> {
                cloudBackup.deleteFromDrive(token)
                show("Your Google Drive backup was deleted.")
            }
        }
    }

    private suspend fun afterSignIn() {
        runCatching { account.recordVisit(documents.getAllDocuments().size) }
        _ui.update { it.copy(signedInJustNow = true) }
    }

    private fun labelFor(action: DriveAction) = when (action) {
        DriveAction.BACK_UP -> "Backing up to Google Drive…"
        DriveAction.RESTORE -> "Restoring from Google Drive…"
        DriveAction.DELETE_BACKUP -> "Deleting the Drive backup…"
    }

    private fun validate(email: String, password: String): Boolean {
        if (!email.looksLikeEmail()) {
            show("Type a valid email address.")
            return false
        }
        if (password.length < 6) {
            show("Use a password with at least 6 characters.")
            return false
        }
        return true
    }

    private fun run(label: String, block: suspend () -> Unit) {
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busyLabel = label, message = null) }
            try {
                block()
            } catch (error: CloudException) {
                show(error.message ?: "Something went wrong. Try again.")
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                show(error.message?.takeIf { it.length < 140 } ?: "Something went wrong. Try again.")
            } finally {
                _ui.update { it.copy(busyLabel = null) }
            }
        }
    }

    private fun show(message: String) = _ui.update { it.copy(message = message) }

    private fun String.looksLikeEmail(): Boolean =
        android.util.Patterns.EMAIL_ADDRESS.matcher(trim()).matches()
}
