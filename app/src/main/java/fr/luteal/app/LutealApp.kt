package fr.luteal.app

import android.app.Application
import android.content.Context
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import fr.luteal.app.sync.AutoSyncCoordinator
import fr.luteal.app.widget.WidgetDataObserver
import fr.luteal.app.widget.WidgetWorkScheduler
import fr.luteal.app.notification.NotificationChannelManager
import fr.luteal.core.data.security.AppLockManager
import fr.luteal.core.model.AppLockState
import dagger.hilt.android.HiltAndroidApp
import org.acra.ReportField
import org.acra.config.dialog
import org.acra.config.mailSender
import org.acra.data.StringFormat
import org.acra.ktx.initAcra
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine

@HiltAndroidApp
class LutealApp : Application(), Configuration.Provider {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Inject
    lateinit var widgetDataObserver: WidgetDataObserver

    @Inject
    lateinit var widgetWorkScheduler: WidgetWorkScheduler

    @Inject
    lateinit var notificationChannelManager: NotificationChannelManager

    @Inject
    lateinit var autoSyncCoordinator: AutoSyncCoordinator

    @Inject
    lateinit var appLockManager: AppLockManager

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        initAcra {
            buildConfigClass = BuildConfig::class.java
            reportFormat = StringFormat.JSON
            reportContent = listOf(
                ReportField.REPORT_ID,
                ReportField.APP_VERSION_CODE,
                ReportField.APP_VERSION_NAME,
                ReportField.PACKAGE_NAME,
                ReportField.ANDROID_VERSION,
                ReportField.PHONE_MODEL,
                ReportField.BRAND,
                ReportField.PRODUCT,
                ReportField.STACK_TRACE,
                ReportField.USER_COMMENT,
                ReportField.USER_CRASH_DATE
            )
            dialog {
                text = getString(R.string.crash_dialog_text)
                title = getString(R.string.crash_dialog_title)
                commentPrompt = getString(R.string.crash_dialog_comment)
                resTheme = R.style.Theme_Luteal
            }
            mailSender {
                mailTo = "joeri.waldemar@gmail.com"
                subject = "Rapport de plantage Luteal"
                body = getString(R.string.crash_mail_body)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        widgetDataObserver.start(applicationScope)
        widgetWorkScheduler.reconcileSchedules()
        notificationChannelManager.registerChannels()
        startAutoSync()
    }

    /**
     * Process-wide foreground state ignores rotation and other config
     * changes; the lock state keeps a sync from starting behind the app lock.
     */
    private fun startAutoSync() {
        val inForeground = MutableStateFlow(false)
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                inForeground.value = true
            }

            override fun onStop(owner: LifecycleOwner) {
                inForeground.value = false
            }
        })
        val appInUse = combine(inForeground, appLockManager.lockState) { foreground, lock ->
            foreground && (lock is AppLockState.Unlocked || lock is AppLockState.NotConfigured)
        }
        autoSyncCoordinator.start(applicationScope, appInUse)
    }

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    // On-demand WorkManager initialization so @HiltWorker workers are created
    // by Hilt. The default androidx.startup initializer is removed in the
    // manifest (see AndroidManifest.xml).
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()
}
