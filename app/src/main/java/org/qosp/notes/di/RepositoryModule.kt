package org.qosp.notes.di

import org.koin.core.module.dsl.singleOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.qosp.notes.preferences.*
import org.qosp.notes.ui.utils.ConnectionManager
import org.koin.dsl.bind
import org.koin.dsl.module
import org.koin.android.ext.koin.androidContext
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.data.sync.nodus.integration.*
import org.qosp.notes.data.repo.IdMappingRepository
import org.qosp.notes.data.repo.NoteRepository
import org.qosp.notes.data.repo.NoteRepositoryImpl
import org.qosp.notes.data.repo.NotebookRepository
import org.qosp.notes.data.repo.ReminderRepository
import org.qosp.notes.data.repo.TagRepository

object RepositoryModule {

    val repoModule = module {
        includes(DatabaseModule.dbModule)

        var onLocalCapture: () -> Unit = {}
        single { NodusConfigurationStore(androidContext()) }
        single {
            NodusAppBridge(
                db = get(),
                selected = { get<PreferenceRepository>().get<CloudService>().first() == CloudService.NODUS },
                onCaptureRecorded = { onLocalCapture() },
            ) { get<NodusConfigurationStore>().configuration() }
        }
        single { NodusByteStore(androidContext()) }
        single { NodusLocalAssets(get(), get()) }
        single { NodusAttachmentDrafts(androidContext()) }
        single { org.qosp.notes.data.export.SourceExports(androidContext()) }
        single { NodusAttachmentEdits(get(), get(), get()) }
        single { NodusMarkdownAttachments(get(), get(), get()) }
        single {
            val context=androidContext()
            NodusSyncService(get(),get(),{ get<NodusConfigurationStore>().configuration() },get(),NodusHttpEngineTransport(),NodusHttpBinaryTransport(),
                { uri -> requireNotNull(context.contentResolver.openInputStream(android.net.Uri.parse(uri))) },reconcileReminders={get<org.qosp.notes.ui.reminders.ReminderManager>().reconcile()})
        }

        single {
            val context=androidContext()
            val syncScope=get<org.qosp.notes.di.SyncScope>()
            fun enqueue(policy:androidx.work.ExistingWorkPolicy, expedited:Boolean=false) = androidx.work.WorkManager.getInstance(context).enqueueUniqueWork("NODUS_MANUAL",policy,
                androidx.work.OneTimeWorkRequestBuilder<org.qosp.notes.components.workers.NodusSyncWorker>()
                    .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build())
                    .apply { if(expedited) setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
                    .build())
            lateinit var controller: NodusController
            controller = NodusController(get(),get(),get(),get(),get(),NodusHttpEngineTransport(),NodusHttpPairingTransport(),get(),
                networkAllowed={get<ConnectionManager>().isConnectionAvailable(get<PreferenceRepository>().get<SyncMode>().first(),CloudService.NODUS)},
                schedule={ enqueue(androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE) },
                scheduleResolution={
                    syncScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val result = runCatching { controller.drainUntilSettled(force = false) }.getOrNull()
                        if (result == null || result.pending || result.retryAtMillis != null) {
                            enqueue(androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE, expedited = true)
                        }
                    }
                })
            onLocalCapture = { controller.onLocalChangeRecorded() }
            controller
        }

        singleOf(::NoteRepositoryImpl) bind NoteRepository::class
        singleOf(::ReminderRepository)
        singleOf(::NotebookRepository)
        singleOf(::TagRepository)
        singleOf(::IdMappingRepository)
    }
}
