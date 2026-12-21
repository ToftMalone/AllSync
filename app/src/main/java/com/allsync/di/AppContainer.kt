package com.allsync.di

import android.annotation.SuppressLint
import android.content.Context
import android.os.Environment
import android.provider.Settings
import com.allsync.R
import com.allsync.data.AllSyncRepository
import com.allsync.data.RealRepository
import com.allsync.data.SettingsRepository
import com.allsync.data.config.ConfigTransfer
import com.allsync.data.config.JsonConfigTransfer
import com.allsync.data.db.AllSyncDatabase
import com.allsync.discovery.DeviceDiscovery
import com.allsync.exec.AndroidSyncLauncher
import com.allsync.exec.ExecBootstrap
import com.allsync.exec.WorkSyncScheduler
import com.allsync.discovery.LanDiscovery
import com.allsync.notify.AndroidSyncNotifier
import com.allsync.secrets.TinkSecretStore
import com.allsync.update.GitHubAppUpdater
import com.allsync.BuildConfig
import com.allsync.exec.RunRegistry
import com.allsync.exec.SyncLauncher
import com.allsync.exec.SyncNotifier
import com.allsync.exec.SyncRunner
import com.allsync.exec.SyncScheduler
import com.allsync.secrets.SecretStore
import com.allsync.storage.DefaultStorageClientFactory
import com.allsync.storage.StorageClientFactory
import com.allsync.sync.DefaultSyncEngine
import com.allsync.sync.SyncEngine
import com.allsync.system.AndroidSystemStatus
import com.allsync.system.SystemStatus
import com.allsync.update.AppUpdater
import kotlinx.coroutines.CoroutineScope

/**
 * Les objets partagés de l'app, créés une fois par processus (docs/spec/etape2.md §2.2). Pas de bibliothèque
 * d'injection : [AllSyncApplication][com.allsync.AllSyncApplication] crée un [DefaultAppContainer] ; le banc de
 * captures et les tests en créent un autre (FakeRepository, coffre en mémoire…).
 *
 * Les services, workers et récepteurs Android y accèdent par `(applicationContext as AllSyncApplication).container`.
 */
interface AppContainer {
    val settings: SettingsRepository
    val repository: AllSyncRepository
    val database: AllSyncDatabase
    val secrets: SecretStore
    val storageClients: StorageClientFactory
    val engine: SyncEngine
    val registry: RunRegistry
    val runner: SyncRunner
    val launcher: SyncLauncher
    val scheduler: SyncScheduler
    val notifier: SyncNotifier
    val discovery: DeviceDiscovery
    val systemStatus: SystemStatus
    val updater: AppUpdater
    val configTransfer: ConfigTransfer
}

/**
 * Le conteneur de l'app. Chaque lot remplace ici l'implémentation provisoire de SA ligne par la sienne (une ligne
 * par lot, pour éviter les conflits) :
 * - lot D : [secrets] (TinkSecretStore), [launcher] (AndroidSyncLauncher), [scheduler] (WorkSyncScheduler),
 *   [notifier], [discovery] (LanDiscovery), [updater] (GitHubAppUpdater) ;
 * - lots A/B : rien (les clients sont choisis par [DefaultStorageClientFactory]) ;
 * - lot C : rien ([DefaultSyncEngine]) ;
 * - lot E : rien ([JsonConfigTransfer]).
 */
open class DefaultAppContainer(
    private val context: Context,
    private val appScope: CoroutineScope,
) : AppContainer {
    override val settings by lazy { SettingsRepository(context) }
    override val database by lazy { AllSyncDatabase.create(context) }

    // Lot D : coffre Tink + Android Keystore (docs/spec/etape2.md §8).
    override val secrets: SecretStore by lazy { TinkSecretStore.create(context) }

    override val systemStatus: SystemStatus by lazy { AndroidSystemStatus(context) }

    override val storageClients: StorageClientFactory by lazy {
        DefaultStorageClientFactory(
            secrets = secrets,
            phoneRoot = { Environment.getExternalStorageDirectory() },
            hasAllFilesAccess = { Environment.isExternalStorageManager() },
        )
    }

    override val engine: SyncEngine by lazy { DefaultSyncEngine(database, storageClients, installId = installId()) }

    /** Il ne sort que haché avec le job, dans le nom des fichiers temporaires (deux téléphones, un même dossier). */
    @SuppressLint("HardwareIds")
    private fun installId(): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()

    override val registry by lazy { RunRegistry() }

    // Lot D : notifications de fin (« Notifier à la fin », Réglages › Conflits et erreurs).
    override val notifier: SyncNotifier by lazy { AndroidSyncNotifier(context, database, settings.settings) }

    override val runner by lazy { SyncRunner(engine, registry, notifier) }

    // Lot D : job UIDT (Android 14+) / service dataSync / WorkManager en dernier recours.
    override val launcher: SyncLauncher by lazy {
        AndroidSyncLauncher(context, appScope, database, registry) { workScheduler }
    }

    // Lot D : WorkManager (périodique, « nouveau fichier », reprises, maintenance) ; démarre l'arrière-plan.
    private val workScheduler by lazy {
        WorkSyncScheduler(context, database, settings.settings).also {
            ExecBootstrap.start(context, appScope, settings.settings, it, registry)
        }
    }
    override val scheduler: SyncScheduler get() = workScheduler

    // Lot D : mDNS + sous-réseau + NetBIOS.
    override val discovery: DeviceDiscovery by lazy { LanDiscovery(context) }

    // Lot D : releases GitHub de ToftMalone/AllSync.
    override val updater: AppUpdater by lazy { GitHubAppUpdater(context, BuildConfig.VERSION_NAME) }

    override val configTransfer: ConfigTransfer by lazy { JsonConfigTransfer(database, settings) }

    override val repository: AllSyncRepository by lazy {
        RealRepository(
            scope = appScope,
            db = database,
            secrets = secrets,
            clients = storageClients,
            engine = engine,
            registry = registry,
            launcher = launcher,
            scheduler = scheduler,
            discovery = discovery,
            system = systemStatus,
            config = configTransfer,
            phoneStorageName = context.getString(R.string.data_phone_storage_name),
        )
    }
}
