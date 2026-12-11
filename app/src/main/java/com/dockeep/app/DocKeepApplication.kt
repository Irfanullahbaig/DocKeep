package com.dockeep.app

import android.app.Application
import com.dockeep.app.ads.Ads
import com.dockeep.app.cloud.CloudBackup
import com.dockeep.app.di.AppContainer
import com.dockeep.app.notifications.ExpiryNotifications
import com.dockeep.app.notifications.PushNotifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class DocKeepApplication : Application() {
    lateinit var container: AppContainer
        private set

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        runCatching { ExpiryNotifications.ensureChannel(this) }
        runCatching { PushNotifications.ensureChannel(this) }
        runCatching { PushNotifications.subscribe(this) }
        runCatching { Ads.initialize(this) }
        applicationScope.launch {
            runCatching { container.documentRepository.seedIfNeeded() }
            runCatching { container.fileStorage.clearStaleTemps() }
            runCatching {
                val settings = container.settingsRepository.settings.first()
                if (settings.expiryNotificationsEnabled) {
                    ExpiryNotifications.schedule(this@DocKeepApplication)
                }
            }
            // Keeps the owner's users list current (last seen, app version) for signed-in users.
            runCatching {
                if (container.cloudAccount.user.value != null) {
                    container.cloudAccount.recordVisit(container.documentRepository.getAllDocuments().size)
                    if (container.cloudBackup.status.value.autoBackup) {
                        CloudBackup.schedule(this@DocKeepApplication)
                    }
                }
            }
        }
    }
}
