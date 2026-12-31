package org.qosp.notes.ui.sync

import android.content.DialogInterface
import android.text.InputType
import android.view.View
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.R
import org.qosp.notes.components.workers.NodusSyncWorker
import org.qosp.notes.components.workers.SyncWorker
import org.qosp.notes.data.repo.NoteRepository
import org.qosp.notes.data.sync.nodus.integration.*
import org.qosp.notes.databinding.LayoutNodusSettingsBinding
import org.qosp.notes.preferences.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusSettingsTest {
    @Test fun xmlBindingExposesOnlyShortLivedPairingCodeAndExcludesItFromSavedState() {
        val context=ContextThemeWrapper(RuntimeEnvironment.getApplication(),R.style.AppTheme)
        val binding=LayoutNodusSettingsBinding.inflate(LayoutInflater.from(context))
        assertTrue(binding.pairingCode.inputType and InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS!=0)
        assertFalse(binding.pairingCode.isSaveEnabled)
        assertEquals(android.view.View.IMPORTANT_FOR_AUTOFILL_NO,binding.pairingCode.importantForAutofill)
        assertFalse(binding.pair.isAllCaps)
        assertFalse(binding.cancelPairing.isAllCaps)
        assertNotNull(binding.pairingHelp);assertNotNull(binding.retained)
        assertNotNull(binding.activate);assertNotNull(binding.conflicts);assertNotNull(binding.status)
    }

    @Test fun conflictScreenAndCardInflateCleanlyUnderNodusThemes() {
        val context=ContextThemeWrapper(RuntimeEnvironment.getApplication(),R.style.AppTheme).apply {
            theme.applyStyle(R.style.NodusAppearance,true)
            theme.applyStyle(R.style.NodusAccent,true)
            theme.applyStyle(R.style.NodusAppearanceCatppuccin,true)
        }
        val screen=org.qosp.notes.databinding.FragmentNodusConflictsBinding.inflate(LayoutInflater.from(context))
        val card=org.qosp.notes.databinding.ItemNodusConflictBinding.inflate(LayoutInflater.from(context),screen.conflictList,false)
        assertNotNull(screen.swipeRefresh)
        assertNotNull(screen.conflictsProgress)
        assertNotNull(screen.conflictEmptyState)
        assertNotNull(screen.keepAllServer)
        assertNotNull(card.actionUseClient)
        assertNotNull(card.actionKeepServer)
        assertNotNull(card.conflictDiffView)
        assertNotNull(card.conflictLegendServer)
        assertNotNull(card.conflictLegendClient)
    }

    @Test fun viewModelNeverIncludesPairingCodeOrExceptionTextInObservableState():Unit=runBlocking {
        val controller=mockk<NodusController>()
        coEvery {controller.status()} returns NodusStatus()
        coEvery {controller.pair(any(),any(),true)} throws IllegalArgumentException("23456-789AB")
        val model=NodusSettingsViewModel(controller)
        model.pair("https://notes.example","23456-789AB")
        val failed=withTimeout(5000){model.state.first{!it.busy && it.message!=null}}
        assertEquals(R.string.nodus_pairing_input_invalid,failed.message)
        assertFalse(failed.toString().contains("23456-789AB"))
        coEvery {controller.pair(any(),any(),true)} just Runs
        model.pair("https://notes.example","23456-789AB")
        val saved=withTimeout(5000){model.state.first{!it.busy && it.credentialVersion==1}}
        assertEquals(R.string.nodus_paired,saved.message)
        assertFalse(saved.toString().contains("23456-789AB"))
    }

    @Test fun pairingProxyOutageIOExceptionDoesNotReportInvalidInput():Unit=runBlocking {
        val controller=mockk<NodusController>()
        coEvery {controller.status()} returns NodusStatus(pairingPending=true)
        coEvery {controller.pair(any(),any(),true)} throws java.io.IOException("Pairing server unavailable (502)")
        val model=NodusSettingsViewModel(controller)
        model.pair("https://notes.example","23456-789AB")
        val failed=withTimeout(5000){model.state.first{!it.busy && it.message!=null}}
        assertEquals(R.string.nodus_pairing_failed_pending,failed.message)
        assertNotEquals(R.string.nodus_pairing_input_invalid,failed.message)
    }

    @Test fun initialStatusLoadDoesNotDisablePairingAndPairingReportsProgress():Unit=runBlocking {
        val controller=mockk<NodusController>()
        val statusGate=CompletableDeferred<Unit>()
        val pairGate=CompletableDeferred<Unit>()
        val pairStarted=CompletableDeferred<Unit>()
        coEvery {controller.status()} coAnswers {statusGate.await();NodusStatus()}
        coEvery {controller.pair(any(),any(),true)} coAnswers {pairStarted.complete(Unit);pairGate.await()}
        val model=NodusSettingsViewModel(controller)
        model.load()
        model.pair("https://notes.example","23456-789AB")
        withTimeout(5000){pairStarted.await()}
        assertTrue(model.state.value.busy)
        assertTrue(model.state.value.pairingBusy)
        statusGate.complete(Unit)
        pairGate.complete(Unit)
        val completed=withTimeout(5000){model.state.first{!it.busy && it.message==R.string.nodus_paired}}
        assertFalse(completed.pairingBusy)
    }

    @Test fun viewModelPairsWithoutExposingCredentialAndRoutesExplicitConflictActions():Unit=runBlocking {
        val controller=mockk<NodusController>()
        coEvery {controller.status()} returns NodusStatus(active=true,pending=2,blocked=1,unknown=1)
        coEvery {controller.pair(any(),any(),true)} just Runs
        val rows=listOf(NodusConflictView("conflict","pending","Checklist item","Choose which version to keep.","new","current"))
        every {controller.observeReview()} returns kotlinx.coroutines.flow.flowOf(NodusStatus(active=true,conflicted=1) to rows)
        coEvery {controller.refreshConflicts()} returns rows
        coEvery {controller.resolve("conflict",false,true)} just Runs
        coEvery {controller.conflictList()} returns emptyList()
        val model=NodusSettingsViewModel(controller)
        model.pair("https://notes.example","23456-789AB")
        withTimeout(5000){model.state.first{!it.busy && it.message==R.string.nodus_paired}}
        coVerify(exactly=1){controller.pair("https://notes.example","23456-789AB",true)}
        model.conflicts()
        val state=withTimeout(5000){model.state.first{!it.refreshing && it.conflicts.isNotEmpty()}}
        assertEquals("Checklist item",state.conflicts.single().title)
        assertEquals("new",state.conflicts.single().proposed)
        assertFalse(state.status.synchronized)
        model.resolve("conflict",false)
        withTimeout(5000){model.state.first{it.recording.isEmpty()}}
        coVerify(exactly=1){controller.resolve("conflict",false,true)}
        coVerify(exactly=0){controller.syncIfSelected()}
        coVerify(exactly=1){controller.refreshConflicts()}
    }

    @Test fun resolveAllKeepServerAndConflictErrorsMapToClearMessages():Unit=runBlocking {
        val controller=mockk<NodusController>()
        val rows=listOf(
            NodusConflictView("c1","pending","Note 1","Choose"),
            NodusConflictView("c2","pending","Note 2","Choose"),
        )
        every {controller.observeReview()} returns kotlinx.coroutines.flow.flowOf(NodusStatus(active=true,conflicted=2) to rows)
        coEvery {controller.refreshConflicts()} returns rows
        coEvery {controller.resolveAllKeepServer(true)} just Runs
        coEvery {controller.resolve("c1",true,true)} throws IllegalArgumentException("resolution_already_pending")
        val model=NodusSettingsViewModel(controller)
        model.conflicts()
        withTimeout(5000){model.state.first{!it.refreshing && it.conflicts.size==2}}
        model.resolve("c1",true)
        val pendingError=withTimeout(5000){model.state.first{it.recording.isEmpty() && it.message!=null}}
        assertEquals(R.string.nodus_conflict_resolution_pending,pendingError.message)
        model.resolveAllKeepServer()
        withTimeout(5000){model.state.first{it.recording.isEmpty() && it.message==null}}
        coVerify(exactly=1){controller.resolveAllKeepServer(true)}
    }

    @Test fun retainedChoicesAreAvailableBeforeNetworkRefreshCompletes():Unit=runBlocking {
        val controller=mockk<NodusController>()
        val release=CompletableDeferred<Unit>()
        val rows=listOf(NodusConflictView("c","pending","Title","Choose"))
        every {controller.observeReview()} returns kotlinx.coroutines.flow.flowOf(NodusStatus(active=true,conflicted=1) to rows)
        coEvery {controller.refreshConflicts()} coAnswers {release.await();rows}
        val model=NodusSettingsViewModel(controller)
        model.conflicts()
        val state=withTimeout(5000){model.state.first{it.refreshing && it.conflicts==rows}}
        assertTrue(state.status.active);assertFalse(state.busy)
        release.complete(Unit)
    }

    @Test fun pendingNativeDialogHasBothChoicesAndQueuedOrPausedDialogsExplainWhyTheyCannotResolve() {
        val activity=org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).get()
        activity.setTheme(R.style.AppTheme)
        val conflict=NodusConflictView("c","pending","Checklist item in a long note title","Choose which text to keep.","proposed","current")
        var chosen:Boolean?=null
        val dialog=buildNodusConflictDialog(activity,conflict,true){chosen=it}
        dialog.show()
        assertEquals(View.VISIBLE,dialog.getButton(DialogInterface.BUTTON_POSITIVE).visibility)
        assertEquals(View.VISIBLE,dialog.getButton(DialogInterface.BUTTON_NEGATIVE).visibility)
        assertTrue(dialog.findViewById<android.widget.TextView>(android.R.id.message)!!.text.contains("proposed"))
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(true,chosen)
        dialog.dismiss()
        val keep=buildNodusConflictDialog(activity,conflict,true){chosen=it}
        keep.show();keep.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(false,chosen);keep.dismiss()
        for(queued in listOf(false,true)) {
            val unavailable=buildNodusConflictDialog(activity,conflict.copy(resolutionPending=queued),queued){}
            unavailable.show()
            assertEquals(View.GONE,unavailable.getButton(DialogInterface.BUTTON_POSITIVE).visibility)
            assertEquals(View.GONE,unavailable.getButton(DialogInterface.BUTTON_NEGATIVE).visibility)
            val reason=activity.getString(if(queued)R.string.nodus_conflict_waiting else R.string.nodus_conflict_paused)
            assertTrue(unavailable.findViewById<android.widget.TextView>(android.R.id.message)!!.text.contains(reason))
            unavailable.dismiss()
        }
        val historical=buildNodusConflictDialog(activity,conflict.copy(historical=true),true){}
        historical.show()
        assertEquals(View.GONE,historical.getButton(DialogInterface.BUTTON_POSITIVE).visibility)
        assertEquals(View.VISIBLE,historical.getButton(DialogInterface.BUTTON_NEGATIVE).visibility)
        historical.dismiss()
    }

    @Test fun manualAndPeriodicWorkersPreserveRetryAndLegacyRouting():Unit=runBlocking {
        val controller=mockk<NodusController>()
        coEvery{controller.workerIfSelected()} returns ListenableWorker.Result.retry()
        val context=RuntimeEnvironment.getApplication() as android.content.Context
        val parameters=mockk<WorkerParameters>(relaxed=true)
        val preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true))
        val repository=mockk<NoteRepository>()
        val periodic=SyncWorker(preferences,repository,context,parameters,controller)
        val manual=NodusSyncWorker(context,parameters,controller)
        assertEquals(ListenableWorker.Result.retry(),periodic.doWork())
        assertEquals(ListenableWorker.Result.retry(),manual.doWork())
        coVerify(exactly=0){repository.syncNotes()}
        preferences.set(BackgroundSync.DISABLED)
        assertEquals(ListenableWorker.Result.failure(),periodic.doWork())
        assertEquals(ListenableWorker.Result.retry(),manual.doWork())
        preferences.set(BackgroundSync.ENABLED)
        coEvery{controller.workerIfSelected()} returns null
        coEvery{repository.syncNotes()} returns org.qosp.notes.data.sync.core.Success
        assertEquals(ListenableWorker.Result.success(),periodic.doWork())
        coVerify(exactly=1){repository.syncNotes()}
    }

    @Test fun manualSyncReportsClearOutcomeMessage():Unit=runBlocking {
        val controller=mockk<NodusController>()
        coEvery{controller.syncIfSelected(true)} returns org.qosp.notes.data.sync.core.Success
        coEvery{controller.status()} returnsMany listOf(
            NodusStatus(active=true),
            NodusStatus(active=true,blocked=1,issues=listOf("network_policy")),
            NodusStatus(active=true,pending=3,pendingSummary="local edits=3"),
        )
        val model=NodusSettingsViewModel(controller)

        model.sync()
        assertEquals(R.string.nodus_sync_done,withTimeout(5000){model.state.first{!it.busy && it.message!=null}}.message)

        model.sync()
        assertEquals(R.string.nodus_sync_wifi_only,withTimeout(5000){model.state.first{!it.busy && it.message==R.string.nodus_sync_wifi_only}}.message)

        model.sync()
        assertEquals(R.string.nodus_sync_incomplete,withTimeout(5000){model.state.first{!it.busy && it.message==R.string.nodus_sync_incomplete}}.message)
    }
}
