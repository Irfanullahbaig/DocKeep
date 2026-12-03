package com.dockeep.app.cloud

import android.content.Context
import android.os.Bundle
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.dockeep.app.DocKeepApplication
import com.dockeep.app.data.backup.BackupManager
import com.dockeep.app.data.local.AppDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.TimeUnit

data class CloudBackupStatus(
    val autoBackup: Boolean,
    val lastBackupAt: Long?,
    /** Auto backup is on but Google Drive access has to be approved again from Settings. */
    val needsDriveApproval: Boolean
)

/** Backs up the whole library (the same zip as "Export backup") to the user's Google Drive. */
class CloudBackup(
    private val context: Context,
    private val backupManager: BackupManager,
    private val database: AppDatabase,
    private val drive: DriveBackup,
    private val account: CloudAccount
) {
    private val prefs = context.getSharedPreferences("dockeep_cloud", Context.MODE_PRIVATE)
    private val mutex = Mutex()

    private val _status = MutableStateFlow(readStatus())
    val status: StateFlow<CloudBackupStatus> = _status.asStateFlow()

    suspend fun backUp(token: String) = mutex.withLock {
        val dir = File(context.cacheDir, "cloud").apply { mkdirs() }
        val zip = File(dir, "upload.zip")
        try {
            val fingerprint = libraryFingerprint()
            val count = backupManager.exportToFile(zip)
            drive.upload(token, zip)
            val bytes = zip.length()
            prefs.edit()
                .putLong(KEY_LAST_BACKUP, System.currentTimeMillis())
                .putString(KEY_FINGERPRINT, fingerprint)
                .putBoolean(KEY_NEEDS_APPROVAL, false)
                .apply()
            account.recordBackup(count, bytes)
            account.logEvent("cloud_backup", Bundle().apply { putLong("documents", count.toLong()) })
        } finally {
            zip.delete()
            refresh()
        }
    }

    /** Replaces the documents on this phone with the Drive backup. Returns false if there is none. */
    suspend fun restore(token: String): Boolean = mutex.withLock {
        val backup = drive.find(token) ?: return@withLock false
        val zip = File(File(context.cacheDir, "cloud"), "download.zip")
        try {
            drive.download(token, backup, zip)
            backupManager.restoreFromFile(zip)
            prefs.edit().putString(KEY_FINGERPRINT, libraryFingerprint()).apply()
            account.logEvent("cloud_restore", null)
            true
        } finally {
            zip.delete()
        }
    }

    suspend fun latest(token: String): DriveBackupFile? = drive.find(token)

    suspend fun deleteFromDrive(token: String) {
        drive.delete(token)
        prefs.edit().remove(KEY_LAST_BACKUP).remove(KEY_FINGERPRINT).apply()
        refresh()
    }

    fun setAutoBackup(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO, enabled).apply()
        if (enabled) schedule(context) else cancel(context)
        refresh()
    }

    fun ensureScheduled() {
        if (status.value.autoBackup) schedule(context)
    }

    /** Clears this phone's backup state when the user signs out or deletes their account. */
    fun reset() {
        prefs.edit().clear().apply()
        cancel(context)
        refresh()
    }

    /** Runs from [CloudBackupWorker]. Only uploads when something changed since the last backup. */
    suspend fun runAutomatic(): Boolean {
        if (!status.value.autoBackup || account.user.value == null) return true
        if (libraryFingerprint() == prefs.getString(KEY_FINGERPRINT, null)) return true
        val access = runCatching { drive.requestAccess() }.getOrElse { return false }
        when (access) {
            is DriveAccess.NeedsConsent -> {
                // Can't show a consent screen from the background. Settings shows a prompt instead.
                prefs.edit().putBoolean(KEY_NEEDS_APPROVAL, true).apply()
                refresh()
                return true
            }
            is DriveAccess.Granted -> return runCatching { backUp(access.token) }.isSuccess
        }
    }

    private suspend fun libraryFingerprint(): String {
        val documents = database.documentDao().getAll()
            .sortedBy { it.id }
            .joinToString("|") { "${it.id}:${it.updatedAt}:${it.categoryId}" }
        val categories = database.categoryDao().getAll()
            .joinToString("|") { "${it.id}:${it.name}:${it.emoji}" }
        return "${documents.hashCode()}-${categories.hashCode()}-${documents.length}"
    }

    private fun readStatus() = CloudBackupStatus(
        autoBackup = prefs.getBoolean(KEY_AUTO, true),
        lastBackupAt = prefs.getLong(KEY_LAST_BACKUP, 0L).takeIf { it > 0L },
        needsDriveApproval = prefs.getBoolean(KEY_NEEDS_APPROVAL, false)
    )

    private fun refresh() {
        _status.value = readStatus()
    }

    companion object {
        private const val KEY_AUTO = "auto_backup"
        private const val KEY_LAST_BACKUP = "last_backup_at"
        private const val KEY_FINGERPRINT = "last_fingerprint"
        private const val KEY_NEEDS_APPROVAL = "needs_drive_approval"
        private const val WORK_NAME = "dockeep_cloud_backup"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<CloudBackupWorker>(1, TimeUnit.DAYS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true)
                        .build()
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
        }
    }
}

/** Daily automatic backup to Google Drive while the user is signed in and has it switched on. */
class CloudBackupWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? DocKeepApplication ?: return Result.success()
        return if (app.container.cloudBackup.runAutomatic()) Result.success() else Result.retry()
    }
}
