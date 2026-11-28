package org.qosp.notes.data.sync.nodus.integration

import androidx.lifecycle.viewModelScope
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.Reminder
import org.qosp.notes.data.model.ReminderAlarmState
import org.qosp.notes.data.repo.*
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.NodusDraft
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.*
import org.qosp.notes.ui.ActivityViewModel
import org.qosp.notes.ui.editor.EditorViewModel
import org.qosp.notes.ui.reminders.ReminderManager
import org.qosp.notes.ui.utils.Toaster
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue

/** Actual Activity VM/Room and shared production lifecycle-result callback, not native navigation. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusLifecycleCompletionTest(private val deleted:Boolean) {
    companion object {@JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name="trash={0}") fun cases()=listOf(arrayOf<Any>(true),arrayOf<Any>(false))}
    private lateinit var dir:File
    private lateinit var db:AppDatabase
    private lateinit var background:CoroutineScope
    private lateinit var bridge:NodusAppBridge
    private lateinit var notes:NoteRepositoryImpl
    private lateinit var manager:ReminderManager
    private lateinit var model:ActivityViewModel
    private lateinit var initial:Note
    private lateinit var frozen:NodusOutbox
    private lateinit var applied:ReminderAlarmState
    private lateinit var repository:NoteRepository
    private lateinit var preferences:PreferenceRepository
    private var selected=true
    private var individualActionGates=false
    private var holdText=false
    private val textCalls=Channel<TextWrite>(Channel.UNLIMITED)
    private val allTextWrites=java.util.concurrent.CopyOnWriteArrayList<TextWrite>()
    private val allActionWrites=java.util.concurrent.CopyOnWriteArrayList<Write>()
    private var editorStore:ViewModelStore?=null
    private var clockMocked=false
    private val calls=Channel<Write>(Channel.UNLIMITED)
    private val release=CompletableDeferred<Unit>()
    private val messages=ConcurrentLinkedQueue<String>()
    private val results=ConcurrentLinkedQueue<ActivityViewModel.NoteLifecycleResult>()
    private class Write(val owner:Job){val finished=CompletableDeferred<Throwable?>();val permit=CompletableDeferred<Unit>()}
    private class TextWrite(val owner:Job,val content:String?){val finished=CompletableDeferred<Throwable?>();val permit=CompletableDeferred<Unit>()}
    @Before fun setup():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());dir=Files.createTempDirectory("nodus-lifecycle-completion-room").toFile()
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(dir,"notes.db").path).allowMainThreadQueries().build()
        background=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        bridge=NodusAppBridge(db,{selected}){config};db.nodusDao.createConnection(NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="synthetic-realm"));bridge.activate("c")
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing}returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true),bridge)
        val id=notes.insertNote(Note(title="\uFEFFlifecycle title  ",content="\uFEFFcurrent raw source\r\n\u0000  ",isDeleted=!deleted,deletionDate=if(deleted)null else 150,creationDate=100,modifiedDate=200))
        ReminderRepository(db.reminderDao,bridge).insert(Reminder("retained intent",id,java.time.Instant.now().epochSecond+3600))
        val root=db.nodusDao.existingRootFixture(id,"completion-map","completion-wire","completion-key")
        val body=NodusJson.encode(V2EditNote.serializer(),V2EditNote("device","prior-request","1",text=WireField.Present("\uFEFFfrozen original"))).toByteArray()
        db.nodusDao.recordLocalChange("c",root.mappingId,0,"prior-intent",NodusJson.encode(NodusDraft.serializer(),NodusDraft("PATCH","/api/v2/notes/${root.wireId}",body,"device","prior-request","epoch",null)).toByteArray())
        db.nodusDao.prepare(NodusOutbox("c","prior-op","prior-intent",root.mappingId,1,"v2","PATCH","/api/v2/notes/${root.wireId}","application/json",body,null,null,null,"device","prior-request","epoch",NodusOutboxState.PREPARED))
        db.nodusDao.markAttempt("c","prior-op");db.nodusDao.recordOutcome(NodusEvidence("c","prior-unknown","prior-op","epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"manual:synthetic_unknown"));frozen=requireNotNull(db.nodusDao.outbox("c","prior-op"))
        initial=requireNotNull(notes.getById(id).first())
        manager=ReminderManager(RuntimeEnvironment.getApplication(),ReminderRepository(db.reminderDao,bridge),notes,db,bridge)
        val reminder=initial.reminders.single();manager.schedule(reminder.id,reminder.date,reminder.noteId,reminder.name,reminder.alarmFingerprint)
        applied=ReminderAlarmState(reminder.id,reminder.noteId,reminder.date,reminder.name,reminder.alarmFingerprint);db.reminderDao.appliedAlarm(applied)
        suspend fun held(action:suspend()->Unit){val w=Write(currentCoroutineContext()[Job]!!);allActionWrites+=w;calls.send(w);try{if(individualActionGates)w.permit.await()else release.await();action();w.finished.complete(null)}catch(t:Throwable){w.finished.complete(t);throw t}}
        val repo=object:NoteRepository by notes {
            override suspend fun trashNodusNote(target:NodusNoteTarget)=held{notes.trashNodusNote(target)}
            override suspend fun restoreNodusNote(target:NodusNoteTarget)=held{notes.restoreNodusNote(target)}
            override suspend fun patchEditorText(noteId:Long,title:String?,content:String?){
                val write=TextWrite(currentCoroutineContext()[Job]!!,content);allTextWrites+=write;textCalls.send(write)
                try{if(holdText)write.permit.await();notes.patchEditorText(noteId,title,content);write.finished.complete(null)}catch(t:Throwable){write.finished.complete(t);throw t}
            }
        }
        repository=repo
        val prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true));prefs.set(CloudService.NODUS);preferences=prefs
        val toaster=mockk<Toaster>(relaxed=true);every{toaster.showLong(any())}answers{messages+=firstArg<String>();Unit}
        model=ActivityViewModel(repo,NotebookRepository(db.notebookDao,notes,bridge),prefs,mockk(relaxed=true),manager,mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),toaster)
    }
    @After fun close():Unit=runBlocking {
        release.complete(Unit);allActionWrites.forEach{it.permit.complete(Unit)};allTextWrites.forEach{it.permit.complete(Unit)};editorStore?.clear();if(::model.isInitialized)model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();background.cancel();background.coroutineContext[Job]!!.join();db.close();if(clockMocked)unmockkStatic(java.time.Instant::class);Dispatchers.resetMain()
        println("LIFECYCLE_COMPLETION_PRIVATE_ROOM trash=$deleted path=${dir.path}")
    }
    private fun newActivity(reminders:ReminderManager=manager)=ActivityViewModel(repository,NotebookRepository(db.notebookDao,notes,bridge),preferences,mockk(relaxed=true),reminders,mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true))
    private suspend fun editor():EditorViewModel {
        val editor=EditorViewModel(repository,NotebookRepository(db.notebookDao,notes,bridge),preferences)
        val store=ViewModelStore().also{editorStore=it};val factory=object:ViewModelProvider.Factory{@Suppress("UNCHECKED_CAST")override fun<T:androidx.lifecycle.ViewModel>create(modelClass:Class<T>):T=editor as T}
        ViewModelProvider(store,factory)[EditorViewModel::class.java];editor.initialize(initial.id,"","",emptyList(),false,null)
        withTimeout(5000){editor.data.first{it.note?.id==initial.id}}
        return editor
    }
    private suspend fun retained(){val actual=requireNotNull(db.nodusDao.outbox("c","prior-op"));assertEquals(frozen.copy(body=null),actual.copy(body=null));assertArrayEquals(frozen.body,actual.body)
        db.idMappingDao.getAllByLocalId(initial.id).forEach { mapping -> assertEquals(org.qosp.notes.data.model.IdMapping(mappingId=mapping.mappingId,localNoteId=initial.id,remoteNoteId=42,provider=CloudService.NEXTCLOUD,extras=null,isDeletedLocally=false),mapping) }
    }
    @Test fun commandComposesNewerCurrentFieldsWhileItsLifecycleWriteWaits():Unit=runBlocking {
        val operation=model.requestNoteLifecycle(listOf(initial),deleted){results+=it};withTimeout(5000){calls.receive()}
        notes.patchEditorText(initial.id,title="\uFEFFnew current title",content="\uFEFFnew current body\r\n\u0000  ")
        val current=requireNotNull(notes.getById(initial.id).first());release.complete(Unit);val result=withTimeout(5000){operation.await()}
        val after=requireNotNull(notes.getById(initial.id).first());assertEquals(current.copy(isDeleted=deleted,deletionDate=if(deleted)after.deletionDate else null),after)
        assertEquals(listOf(initial.id),result.committedIds);assertTrue(result.failures.isEmpty());retained()
    }
    @Test fun reconcileFailureDoesNotUndoOrRepeatCommittedLifecycleMutation():Unit=runBlocking {
        model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();val error=java.io.IOException("synthetic_reconcile_pending")
        val failing=mockk<ReminderManager>(relaxed=true);coEvery{failing.reconcile(any())}throws error;model=newActivity(failing)
        val operation=model.requestNoteLifecycle(listOf(initial),deleted){results+=it};withTimeout(5000){calls.receive()};release.complete(Unit)
        val result=withTimeout(5000){operation.await()};assertEquals(listOf(initial.id),result.committedIds);assertTrue(result.failures.isEmpty());assertSame(error,result.reminderFailures[initial.id])
        assertEquals(deleted,notes.getById(initial.id).first()!!.isDeleted);assertTrue(calls.tryReceive().isFailure);assertEquals(1,results.size);retained()
    }
    @Test fun modeFlipWhileGuardedCommandWaitsCannotRerouteToLegacy():Unit=runBlocking {
        val operation=model.requestNoteLifecycle(listOf(initial),deleted,expectedNodus=true){results+=it};withTimeout(5000){calls.receive()}
        preferences.set(CloudService.NEXTCLOUD);selected=false;release.complete(Unit);val result=withTimeout(5000){operation.await()}
        assertTrue(result.committedIds.isEmpty());assertEquals("nodus_storage_selection_changed",result.failures[initial.id]?.message)
        assertEquals(initial,notes.getById(initial.id).first());assertEquals(listOf(applied),db.reminderDao.alarmStates());assertTrue(manager.isReminderSet(applied.id,applied.noteId));retained()
    }
    @Test fun partialBulkCommitsOnlyUnchangedSuccessfulRowsAndKeepsRealSqlFailure():Unit=runBlocking {
        model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin()
        val reminderError=java.io.IOException("synthetic_bulk_reminder_pending");val failing=mockk<ReminderManager>(relaxed=true)
        coEvery{failing.reconcile(any())}throws reminderError;model=newActivity(failing)
        val fixed=java.time.Instant.ofEpochSecond(150);mockkStatic(java.time.Instant::class);clockMocked=true;every{java.time.Instant.now()}returns fixed
        val second=notes.insertNote(Note(title="middle",isDeleted=!deleted,deletionDate=if(deleted)null else 150))
        val third=notes.insertNote(Note(title="last",isDeleted=!deleted,deletionDate=if(deleted)null else 150))
        val middle=requireNotNull(notes.getById(second).first());val last=requireNotNull(notes.getById(third).first())
        val changedMiddle=localJson.encodeToString(Note.serializer(),middle.copy(isDeleted=deleted,deletionDate=if(deleted)150 else null)).replace("'","''")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_middle_lifecycle BEFORE INSERT ON nodus_captures WHEN instr(NEW.afterBody,'$changedMiddle')>0 AND instr(NEW.beforeBody,'$changedMiddle')=0 BEGIN SELECT RAISE(ABORT,'synthetic_middle_rollback'); END")
        val operation=model.requestNoteLifecycle(listOf(initial,middle,last),deleted){results+=it};withTimeout(5000){calls.receive()};release.complete(Unit)
        val result=withTimeout(5000){operation.await()};assertEquals(listOf(initial.id,third),result.committedIds);assertEquals(setOf(second),result.failures.keys)
        assertEquals(setOf(initial.id,third),result.reminderFailures.keys);assertTrue(result.reminderFailures.values.all{it===reminderError})
        val resources=RuntimeEnvironment.getApplication().resources
        val message=org.qosp.notes.ui.common.noteLifecycleResultMessage(resources,result,deleted,3)
        assertTrue(message.contains(resources.getQuantityString(if(deleted)org.qosp.notes.R.plurals.nodus_notes_trashed else org.qosp.notes.R.plurals.nodus_notes_restored,2,2)))
        assertTrue(message.contains(resources.getQuantityString(org.qosp.notes.R.plurals.nodus_lifecycle_notes_kept,1,1)))
        assertTrue(message.contains(resources.getString(org.qosp.notes.R.string.nodus_lifecycle_reminders_pending)))
        assertTrue(result.failures[second] is android.database.sqlite.SQLiteException);assertTrue(result.failures[second]!!.message!!.contains("synthetic_middle_rollback"))
        assertEquals(middle,notes.getById(second).first());assertEquals(deleted,notes.getById(initial.id).first()!!.isDeleted);assertEquals(deleted,notes.getById(third).first()!!.isDeleted);retained()
        val selection=listOf(initial.id,second,third)
        assertEquals(listOf(initial.id,third),org.qosp.notes.ui.common.lifecycleSelectionToClear(10,10,selection,result.committedIds))
        assertTrue(org.qosp.notes.ui.common.lifecycleSelectionToClear(10,12,selection,result.committedIds).isEmpty()) // User off/on ABA is a newer selection despite equal IDs.
        assertEquals(listOf(third),org.qosp.notes.ui.common.lifecycleSelectionToClear(10,10,listOf(second,third),result.committedIds))
    }
    @Test fun cancellationBeforeMutationIsNeverCompletion():Unit=runBlocking {
        val operation=model.requestNoteLifecycle(listOf(initial),deleted){results+=it};val held=withTimeout(5000){calls.receive()}
        operation.cancelAndJoin();assertTrue(held.finished.await() is CancellationException);assertTrue(results.isEmpty());assertEquals(initial,notes.getById(initial.id).first());retained()
    }
    @Test fun cancellationAfterOneCommitDoesNotPublishBatchSuccessOrRunLaterRows():Unit=runBlocking {
        individualActionGates=true
        val second=notes.insertNote(Note(title="not yet committed",isDeleted=!deleted,deletionDate=if(deleted)null else 150))
        val third=notes.insertNote(Note(title="not yet submitted",isDeleted=!deleted,deletionDate=if(deleted)null else 150))
        val middle=requireNotNull(notes.getById(second).first());val last=requireNotNull(notes.getById(third).first())
        val operation=model.requestNoteLifecycle(listOf(initial,middle,last),deleted){results+=it}
        withTimeout(5000){calls.receive()}.permit.complete(Unit);val held=withTimeout(5000){calls.receive()}
        operation.cancelAndJoin();assertTrue(held.finished.await() is CancellationException);assertTrue(calls.tryReceive().isFailure);assertTrue(results.isEmpty())
        assertEquals(deleted,notes.getById(initial.id).first()!!.isDeleted);assertEquals(middle,notes.getById(second).first());assertEquals(last,notes.getById(third).first());retained()
        val text=RuntimeEnvironment.getApplication().resources.getString(org.qosp.notes.R.string.nodus_lifecycle_interrupted)
        assertTrue(text.contains("Some changes may already be saved"));assertFalse(text.contains("Could not move"));assertFalse(text.contains("Could not restore"))
    }
    @Test fun editorInputPrecedesLifecycleAndLaterInputFinishesBeforeNavigation():Unit=runBlocking {
        holdText=true;val editor=editor();val first="\uFEFFbefore lifecycle\r\n\u0000  ";val later="\uFEFFlater input while lifecycle waits\r\n\u0000  "
        editor.setNoteContent(first);val text=withTimeout(5000){textCalls.receive()};var navigated=false;val callbackDone=CompletableDeferred<Unit>();var action:Deferred<ActivityViewModel.NoteLifecycleResult>?=null
        val prepared=editor.onBackRequested(prepareLocalInput={editor.flushVisibleInput(initial.id,initial.title,first,null);true}) {
            action=model.requestNoteLifecycle(listOf(initial),deleted){result->
                results+=result
                if(initial.id in result.committedIds) editor.onBackRequested(prepareLocalInput={editor.flushVisibleInput(initial.id,initial.title,later,null);true}){navigated=true;editorStore!!.clear();callbackDone.complete(Unit);true}
            }
            false
        }
        assertTrue(calls.tryReceive().isFailure);assertFalse(navigated);text.permit.complete(Unit);withTimeout(5000){prepared!!.join();text.owner.join()}
        withTimeout(5000){calls.receive()};editor.setNoteContent(later);val next=withTimeout(5000){textCalls.receive()}
        release.complete(Unit);withTimeout(5000){action!!.await()};assertFalse("Later registered input is still held",navigated)
        next.permit.complete(Unit);withTimeout(5000){callbackDone.await();next.owner.join()}
        assertEquals(later,notes.getById(initial.id).first()!!.content);assertEquals(deleted,notes.getById(initial.id).first()!!.isDeleted);retained()
    }
    @Test fun failedEditorPreparationDoesNotSubmitLifecycleOrLoseRawInput():Unit=runBlocking {
        holdText=true;val editor=editor();val raw="\uFEFFfailed pre-action draft\r\n\u0000  "
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_preparation_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_preparation_rollback'); END")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_preparation_capture_update BEFORE UPDATE ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_preparation_rollback'); END")
        editor.setNoteContent(raw);val text=withTimeout(5000){textCalls.receive()};var submitted=false;val kept=CompletableDeferred<Unit>()
        val preparation=editor.onBackRequested(prepareLocalInput={editor.flushVisibleInput(initial.id,initial.title,raw,null);true},onLocalFailure={kept.complete(Unit)}){submitted=true;model.requestNoteLifecycle(listOf(initial),deleted){results+=it};false}
        text.permit.complete(Unit);withTimeout(5000){kept.await();preparation!!.join()}
        assertFalse(submitted);assertTrue(calls.tryReceive().isFailure);assertTrue(results.isEmpty());assertEquals(raw,editor.localContentInput(initial.id));assertEquals(initial,notes.getById(initial.id).first());retained()
    }
    @Test fun legacyRouteKeepsItsLocalBatchingPreferenceAndAlarmOrderWithTruthfulCompletion():Unit=runBlocking {
        preferences.set(CloudService.NEXTCLOUD);preferences.set(NoteDeletionTime.INSTANTLY);selected=false
        val result=withTimeout(5000){model.requestNoteLifecycle(listOf(initial),deleted,expectedNodus=false){results+=it}.await()}
        assertFalse(result.nodus);assertEquals(listOf(initial.id),result.committedIds);assertTrue(result.failures.isEmpty());assertTrue(calls.tryReceive().isFailure)
        if(deleted){assertTrue(result.permanent);assertNull(notes.getById(initial.id).first());assertFalse(manager.isReminderSet(applied.id,applied.noteId))}
        else{assertFalse(result.permanent);assertEquals(false,notes.getById(initial.id).first()!!.isDeleted)}
        retained()
    }
    @Test fun legacyLocalFailureIsNotAnEarlySuccessAndRetainsItsOriginalSqlError():Unit=runBlocking {
        preferences.set(CloudService.NEXTCLOUD);preferences.set(NoteDeletionTime.WEEK);selected=false
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_legacy_lifecycle BEFORE UPDATE ON notes BEGIN SELECT RAISE(ABORT,'synthetic_legacy_lifecycle'); END")
        val result=withTimeout(5000){model.requestNoteLifecycle(listOf(initial),deleted,expectedNodus=false){results+=it}.await()}
        assertTrue(result.committedIds.isEmpty());assertTrue(result.failures[initial.id] is android.database.sqlite.SQLiteException)
        assertTrue(result.failures[initial.id]!!.message!!.contains("synthetic_legacy_lifecycle"));assertEquals(initial,notes.getById(initial.id).first());retained()
        // Legacy's existing pre-cancel/batching policy is not silently replaced by this UI completion correction.
        assertTrue(results.none{initial.id in it.committedIds})
    }
    @Test fun legacyMappingCleanupFailureCannotBeReportedAsFailureAfterNoteAlreadyChanged():Unit=runBlocking {
        notes.setNodusNoteLocality(notes.observeNodusNoteTarget(initial),true)
        val current=requireNotNull(notes.getById(initial.id).first())
        db.idMappingDao.insert(org.qosp.notes.data.model.IdMapping(localNoteId=current.id,remoteNoteId=42,provider=CloudService.NEXTCLOUD,extras=null,isDeletedLocally=false))
        preferences.set(CloudService.NEXTCLOUD);preferences.set(NoteDeletionTime.WEEK);selected=false
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_mapping_cleanup BEFORE UPDATE ON cloud_ids BEGIN SELECT RAISE(ABORT,'synthetic_mapping_cleanup'); END")
        val result=withTimeout(5000){model.requestNoteLifecycle(listOf(current),deleted,expectedNodus=false){results+=it}.await()}
        assertTrue(result.committedIds.isEmpty());assertTrue(result.failures[current.id] is android.database.sqlite.SQLiteException)
        assertTrue(result.failures[current.id]!!.message!!.contains("synthetic_mapping_cleanup"))
        assertEquals("The local legacy mutation and its mapping cleanup must not split across a failed result",current,notes.getById(current.id).first());retained()
    }
    @Test fun lateCompletionCannotPublishIntoRecreatedViewOwnerOrSameDestinationEntry():Unit=runBlocking {
        individualActionGates=true
        for(changed in listOf("view","owner","entry")){
            val row=requireNotNull(notes.getById(initial.id).first())
            if(row.isDeleted==deleted){if(deleted)notes.restoreNodusNote(notes.observeNodusNoteTarget(row))else notes.trashNodusNote(notes.observeNodusNoteTarget(row))}
            val observed=requireNotNull(notes.getById(initial.id).first())
            val view=android.view.View(RuntimeEnvironment.getApplication());val owner=mockk<androidx.lifecycle.LifecycleOwner>();val entry=mockk<androidx.navigation.NavBackStackEntry>();val other=mockk<androidx.navigation.NavBackStackEntry>()
            every{entry.destination.id}returns org.qosp.notes.R.id.fragment_editor;every{other.destination.id}returns org.qosp.notes.R.id.fragment_editor
            var currentView:android.view.View?=view;var currentOwner:androidx.lifecycle.LifecycleOwner?=owner;var currentEntry:androidx.navigation.NavBackStackEntry?=entry
            fun valid()=org.qosp.notes.ui.common.isNoteLifecycleOriginCurrent(view,owner,entry,currentView,currentOwner,currentEntry)
            assertTrue(valid());var published=0
            val operation=model.requestNoteLifecycle(listOf(observed),deleted){if(valid())published++};val write=withTimeout(5000){calls.receive()}
            when(changed){"view"->currentView=android.view.View(RuntimeEnvironment.getApplication());"owner"->currentOwner=mockk();else->currentEntry=other}
            assertFalse(valid());write.permit.complete(Unit);val result=withTimeout(5000){operation.await()}
            assertEquals(listOf(initial.id),result.committedIds);assertEquals(0,published);assertEquals(deleted,notes.getById(initial.id).first()!!.isDeleted);retained()
        }
    }
    @Test fun successCallbackMustWaitForActualLocalLifecycleCommit():Unit=runBlocking {
        val job=model.requestNoteLifecycle(listOf(initial),deleted){results+=it}
        val write=withTimeout(5000){calls.receive()};val early=results.any{initial.id in it.committedIds}
        assertEquals(initial,notes.getById(initial.id).first());release.complete(Unit)
        withTimeout(5000){job.join();write.owner.join()};assertNull(write.finished.await());retained()
        val after=requireNotNull(notes.getById(initial.id).first())
        assertEquals(initial.copy(isDeleted=deleted,deletionDate=if(deleted)after.deletionDate else null),after)
        assertFalse("The production success/navigation callback must not run while local mutation is still held",early)
        assertEquals(listOf(initial.id),results.single().committedIds)
    }
    @Test fun failedCaptureMustNotEscapeOrPublishSuccessfulLocalCompletion() {
        var escaped:android.database.sqlite.SQLiteException?=null;var actualFailure:Throwable?=null;var rollbackChecked=false
        try{runTest {Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_lifecycle_completion BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_lifecycle_capture'); END")
            val job=model.requestNoteLifecycle(listOf(initial),deleted){results+=it}
            val write=withTimeout(5000){calls.receive()};release.complete(Unit)
            actualFailure=withTimeout(5000){write.finished.await()};withTimeout(5000){job.join();write.owner.join()}
            assertTrue(actualFailure is android.database.sqlite.SQLiteException);assertTrue(actualFailure!!.message!!.contains("synthetic_lifecycle_capture"))
            assertEquals(initial,notes.getById(initial.id).first());assertEquals(listOf(applied),db.reminderDao.alarmStates());assertTrue(manager.isReminderSet(applied.id,applied.noteId));retained();rollbackChecked=true
        }}}catch(error:android.database.sqlite.SQLiteException){escaped=error}
        println("LIFECYCLE_CAPTURE_FAILURE trash=$deleted rollback=$rollbackChecked original_uncaught=${escaped?.javaClass?.simpleName} callback_committed=${results.flatMap{it.committedIds}}")
        assertTrue(rollbackChecked)
        assertTrue("A failed mutation must not publish success or allow navigation",results.none{initial.id in it.committedIds})
        assertNull("Ordinary Nodus lifecycle failure must stay in the result, not crash the Activity VM",escaped)
        assertSame(actualFailure,results.single().failures[initial.id])
        assertTrue("Raw SQLite/guard identifiers are not owner-facing error copy",messages.none{it.contains("synthetic_lifecycle_capture")})
    }
}
