package org.qosp.notes.data.sync.nodus.integration

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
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

/** Actual owned archive patch/Room/VM/result seam, not rendered menu or native navigation. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusArchiveCompletionTest(private val archived:Boolean) {
    companion object {@JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name="archive={0}") fun cases()=listOf(arrayOf<Any>(true),arrayOf<Any>(false))}
    private lateinit var dir:File
    private lateinit var db:AppDatabase
    private lateinit var background:CoroutineScope
    private lateinit var bridge:NodusAppBridge
    private lateinit var notes:NoteRepositoryImpl
    private lateinit var repository:NoteRepository
    private lateinit var preferences:PreferenceRepository
    private lateinit var manager:ReminderManager
    private lateinit var model:ActivityViewModel
    private lateinit var initial:Note
    private lateinit var frozen:NodusOutbox
    private lateinit var applied:ReminderAlarmState
    private var selected=true
    private var individualGates=false
    private var holdText=false
    private var editorStore:ViewModelStore?=null
    private var clockMocked=false
    private val release=CompletableDeferred<Unit>()
    private val calls=Channel<Write>(Channel.UNLIMITED)
    private val textCalls=Channel<TextWrite>(Channel.UNLIMITED)
    private val writes=java.util.concurrent.CopyOnWriteArrayList<Write>()
    private val textWrites=java.util.concurrent.CopyOnWriteArrayList<TextWrite>()
    private val results=ConcurrentLinkedQueue<ActivityViewModel.NoteLifecycleResult>()
    private val messages=ConcurrentLinkedQueue<String>()
    private class Write(val owner:Job,val id:Long){val finished=CompletableDeferred<Throwable?>();val permit=CompletableDeferred<Unit>()}
    private class TextWrite(val owner:Job){val finished=CompletableDeferred<Throwable?>();val permit=CompletableDeferred<Unit>()}
    @Before fun setup():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());dir=Files.createTempDirectory("nodus-archive-completion-room").toFile()
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(dir,"notes.db").path).allowMainThreadQueries().build()
        background=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        bridge=NodusAppBridge(db,{selected}){config};db.nodusDao.createConnection(NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="synthetic-realm"));bridge.activate("c")
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing}returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true),bridge)
        val id=notes.insertNote(Note(title="\uFEFFarchive title  ",content="\uFEFFraw source\r\n\u0000  ",isArchived=!archived,creationDate=100,modifiedDate=200))
        ReminderRepository(db.reminderDao,bridge).insert(Reminder("archive retains reminder",id,java.time.Instant.now().epochSecond+3600))
        val root=db.nodusDao.existingRootFixture(id,"archive-map","archive-wire","archive-key")
        val body=NodusJson.encode(V2EditNote.serializer(),V2EditNote("device","prior-request","1",text=WireField.Present("\uFEFFfrozen original"))).toByteArray()
        db.nodusDao.recordLocalChange("c",root.mappingId,0,"prior-intent",NodusJson.encode(NodusDraft.serializer(),NodusDraft("PATCH","/api/v2/notes/${root.wireId}",body,"device","prior-request","epoch",null)).toByteArray())
        db.nodusDao.prepare(NodusOutbox("c","prior-op","prior-intent",root.mappingId,1,"v2","PATCH","/api/v2/notes/${root.wireId}","application/json",body,null,null,null,"device","prior-request","epoch",NodusOutboxState.PREPARED))
        db.nodusDao.markAttempt("c","prior-op");db.nodusDao.recordOutcome(NodusEvidence("c","prior-unknown","prior-op","epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"manual:synthetic_unknown"));frozen=requireNotNull(db.nodusDao.outbox("c","prior-op"))
        initial=requireNotNull(notes.getById(id).first());manager=ReminderManager(RuntimeEnvironment.getApplication(),ReminderRepository(db.reminderDao,bridge),notes,db,bridge)
        val reminder=initial.reminders.single();manager.schedule(reminder.id,reminder.date,reminder.noteId,reminder.name,reminder.alarmFingerprint)
        applied=ReminderAlarmState(reminder.id,reminder.noteId,reminder.date,reminder.name,reminder.alarmFingerprint);db.reminderDao.appliedAlarm(applied)
        repository=object:NoteRepository by notes {
            override suspend fun patchActivityArchive(noteId:Long,archived:Boolean){
                val w=Write(currentCoroutineContext()[Job]!!,noteId);writes+=w;calls.send(w)
                try{if(individualGates)w.permit.await()else release.await();notes.patchActivityArchive(noteId,archived);w.finished.complete(null)}catch(t:Throwable){w.finished.complete(t);throw t}
            }
            override suspend fun patchEditorText(noteId:Long,title:String?,content:String?){
                val w=TextWrite(currentCoroutineContext()[Job]!!);textWrites+=w;textCalls.send(w)
                try{if(holdText)w.permit.await();notes.patchEditorText(noteId,title,content);w.finished.complete(null)}catch(t:Throwable){w.finished.complete(t);throw t}
            }
        }
        preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true));preferences.set(CloudService.NODUS)
        val toaster=mockk<Toaster>(relaxed=true);every{toaster.showLong(any())}answers{messages+=firstArg<String>();Unit}
        model=ActivityViewModel(repository,NotebookRepository(db.notebookDao,notes,bridge),preferences,mockk(relaxed=true),manager,mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),toaster)
    }
    @After fun close():Unit=runBlocking {
        release.complete(Unit);writes.forEach{it.permit.complete(Unit)};textWrites.forEach{it.permit.complete(Unit)};editorStore?.clear();model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();background.cancel();background.coroutineContext[Job]!!.join();db.close();if(clockMocked)unmockkStatic(java.time.Instant::class);Dispatchers.resetMain()
        println("ARCHIVE_COMPLETION_PRIVATE_ROOM archive=$archived path=${dir.path}")
    }
    private suspend fun retained(){val actual=requireNotNull(db.nodusDao.outbox("c","prior-op"));assertEquals(frozen.copy(body=null),actual.copy(body=null));assertArrayEquals(frozen.body,actual.body);assertEquals(listOf(applied),db.reminderDao.alarmStates());assertTrue(manager.isReminderSet(applied.id,applied.noteId))}
    private suspend fun editor():EditorViewModel {
        val e=EditorViewModel(repository,NotebookRepository(db.notebookDao,notes,bridge),preferences);val store=ViewModelStore().also{editorStore=it}
        val factory=object:ViewModelProvider.Factory{@Suppress("UNCHECKED_CAST")override fun<T:androidx.lifecycle.ViewModel>create(modelClass:Class<T>):T=e as T};ViewModelProvider(store,factory)[EditorViewModel::class.java];e.initialize(initial.id,"","",emptyList(),false,null);withTimeout(5000){e.data.first{it.note?.id==initial.id}};return e
    }
    @Test fun ownedArchiveComposesNewerCurrentFieldsWithoutTouchingReminderAccounting():Unit=runBlocking {
        val action=model.requestNoteArchive(listOf(initial),archived){results+=it};withTimeout(5000){calls.receive()}
        notes.patchEditorText(initial.id,"\uFEFFnew current title","\uFEFFnew current raw body\r\n\u0000  ");notes.patchActivityPin(initial.id,true)
        val current=requireNotNull(notes.getById(initial.id).first());release.complete(Unit);val result=withTimeout(5000){action.await()}
        val after=requireNotNull(notes.getById(initial.id).first());assertEquals(current.copy(isArchived=archived,modifiedDate=after.modifiedDate),after)
        assertEquals(listOf(initial.id),result.committedIds);assertTrue(result.failures.isEmpty());assertTrue(result.reminderFailures.isEmpty());retained()
    }
    @Test fun modeFlipWhileOwnedPatchWaitsCannotRerouteOrPublishRawGuardError():Unit=runBlocking {
        val action=model.requestNoteArchive(listOf(initial),archived,expectedNodus=true){results+=it};withTimeout(5000){calls.receive()}
        preferences.set(CloudService.NEXTCLOUD);selected=false;release.complete(Unit);val result=withTimeout(5000){action.await()}
        assertTrue(result.committedIds.isEmpty());assertEquals("nodus_storage_selection_changed",result.failures[initial.id]?.message);assertEquals(initial,notes.getById(initial.id).first());retained()
        val resources=RuntimeEnvironment.getApplication().resources;val message=org.qosp.notes.ui.common.noteArchiveResultMessage(resources,result,archived,1)
        assertEquals(resources.getQuantityString(if(archived)org.qosp.notes.R.plurals.nodus_archive_failed else org.qosp.notes.R.plurals.nodus_unarchive_failed,1),message);assertFalse(message.contains("nodus_storage"))
    }
    @Test fun staleLegacyModeAssertionCannotUseWholeNoteWriterOnSelectedNodus():Unit=runBlocking {
        val result=withTimeout(5000){model.requestNoteArchive(listOf(initial),archived,expectedNodus=false){results+=it}.await()}
        assertTrue(result.committedIds.isEmpty());assertEquals("nodus_storage_selection_changed",result.failures[initial.id]?.message);assertTrue(calls.tryReceive().isFailure);assertEquals(initial,notes.getById(initial.id).first());retained()
    }
    @Test fun partialNodusBatchContinuesAfterRealMiddleCaptureFailureAndFormatsActualCounts():Unit=runBlocking {
        val fixed=java.time.Instant.ofEpochSecond(150);mockkStatic(java.time.Instant::class);clockMocked=true;every{java.time.Instant.now()}returns fixed
        val second=notes.insertNote(Note(title="middle",isArchived=!archived));val third=notes.insertNote(Note(title="last",isArchived=!archived))
        val middle=requireNotNull(notes.getById(second).first());val last=requireNotNull(notes.getById(third).first())
        val changed=localJson.encodeToString(Note.serializer(),middle.copy(isArchived=archived,modifiedDate=150)).replace("'","''")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_middle_archive BEFORE INSERT ON nodus_captures WHEN instr(NEW.afterBody,'$changed')>0 AND instr(NEW.beforeBody,'$changed')=0 BEGIN SELECT RAISE(ABORT,'synthetic_middle_archive'); END")
        val action=model.requestNoteArchive(listOf(initial,middle,last),archived){results+=it};withTimeout(5000){calls.receive()};release.complete(Unit);val result=withTimeout(5000){action.await()}
        assertEquals(listOf(initial.id,third),result.committedIds);assertEquals(setOf(second),result.failures.keys);assertTrue(result.failures[second] is android.database.sqlite.SQLiteException);assertTrue(result.failures[second]!!.message!!.contains("synthetic_middle_archive"))
        assertEquals(middle,notes.getById(second).first());assertEquals(archived,notes.getById(initial.id).first()!!.isArchived);assertEquals(archived,notes.getById(third).first()!!.isArchived);retained()
        val resources=RuntimeEnvironment.getApplication().resources;val message=org.qosp.notes.ui.common.noteArchiveResultMessage(resources,result,archived,3)
        assertEquals(resources.getQuantityString(if(archived)org.qosp.notes.R.plurals.nodus_notes_archived else org.qosp.notes.R.plurals.nodus_notes_unarchived,2,2)+" "+resources.getQuantityString(org.qosp.notes.R.plurals.nodus_lifecycle_notes_kept,1,1),message)
        assertEquals(listOf(initial.id,third),org.qosp.notes.ui.common.lifecycleSelectionToClear(10,10,listOf(initial.id,second,third),result.committedIds));assertTrue(org.qosp.notes.ui.common.lifecycleSelectionToClear(10,12,listOf(initial.id,second,third),result.committedIds).isEmpty())
    }
    @Test fun cancellationBeforeLocalMutationIsNotCompletion():Unit=runBlocking {
        val action=model.requestNoteArchive(listOf(initial),archived){results+=it};val write=withTimeout(5000){calls.receive()};action.cancelAndJoin()
        assertTrue(write.finished.await() is CancellationException);assertTrue(results.isEmpty());assertEquals(initial,notes.getById(initial.id).first());retained()
    }
    @Test fun cancellationAfterFirstCommitKeepsPrefixButNeverPublishesBatchSuccess():Unit=runBlocking {
        individualGates=true;val second=notes.insertNote(Note(title="held middle",isArchived=!archived));val third=notes.insertNote(Note(title="not submitted",isArchived=!archived))
        val middle=requireNotNull(notes.getById(second).first());val last=requireNotNull(notes.getById(third).first());val action=model.requestNoteArchive(listOf(initial,middle,last),archived){results+=it}
        withTimeout(5000){calls.receive()}.permit.complete(Unit);val write=withTimeout(5000){calls.receive()};action.cancelAndJoin()
        assertTrue(write.finished.await() is CancellationException);assertTrue(calls.tryReceive().isFailure);assertTrue(results.isEmpty());assertEquals(archived,notes.getById(initial.id).first()!!.isArchived);assertEquals(middle,notes.getById(second).first());assertEquals(last,notes.getById(third).first());retained()
    }
    @Test fun editorPreparationPrecedesArchiveAndLaterInputDrainsBeforeBack():Unit=runBlocking {
        holdText=true;val editor=editor();val first="\uFEFFbefore archive\r\n\u0000  ";val later="\uFEFFlater while archive waits\r\n\u0000  "
        editor.setNoteContent(first);val text=withTimeout(5000){textCalls.receive()};var navigated=false;val done=CompletableDeferred<Unit>();var action:Deferred<ActivityViewModel.NoteLifecycleResult>?=null
        val prepared=editor.onBackRequested(prepareLocalInput={editor.flushVisibleInput(initial.id,initial.title,first,null);true}){
            action=model.requestNoteArchive(listOf(initial),archived){result->results+=result;if(initial.id in result.committedIds)editor.onBackRequested(prepareLocalInput={editor.flushVisibleInput(initial.id,initial.title,later,null);true}){navigated=true;editorStore!!.clear();done.complete(Unit);true}};false
        }
        assertTrue(calls.tryReceive().isFailure);assertFalse(navigated);text.permit.complete(Unit);withTimeout(5000){prepared!!.join();text.owner.join()};withTimeout(5000){calls.receive()}
        editor.setNoteContent(later);val next=withTimeout(5000){textCalls.receive()};release.complete(Unit);withTimeout(5000){action!!.await()};assertFalse(navigated);next.permit.complete(Unit);withTimeout(5000){done.await();next.owner.join()}
        assertEquals(later,notes.getById(initial.id).first()!!.content);assertEquals(archived,notes.getById(initial.id).first()!!.isArchived);retained()
    }
    @Test fun failedEditorPreparationKeepsRawDraftAndSubmitsNoArchive():Unit=runBlocking {
        holdText=true;val editor=editor();val raw="\uFEFFkept draft\r\n\u0000  "
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_archive_prep_insert BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_archive_prep'); END")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_archive_prep_update BEFORE UPDATE ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_archive_prep'); END")
        editor.setNoteContent(raw);val text=withTimeout(5000){textCalls.receive()};var submitted=false;val kept=CompletableDeferred<Unit>()
        val prep=editor.onBackRequested(prepareLocalInput={editor.flushVisibleInput(initial.id,initial.title,raw,null);true},onLocalFailure={kept.complete(Unit)}){submitted=true;model.requestNoteArchive(listOf(initial),archived){results+=it};false}
        text.permit.complete(Unit);withTimeout(5000){kept.await();prep!!.join()};assertFalse(submitted);assertTrue(calls.tryReceive().isFailure);assertTrue(results.isEmpty());assertEquals(raw,editor.localContentInput(initial.id));assertEquals(initial,notes.getById(initial.id).first());retained()
    }
    @Test fun legacySuccessfulOrderedBatchRetainsItsWholeNoteRouteAndReminders():Unit=runBlocking {
        val second=notes.insertNote(Note(title="legacy second",isArchived=!archived));val row=requireNotNull(notes.getById(second).first());preferences.set(CloudService.NEXTCLOUD);selected=false
        val result=withTimeout(5000){model.requestNoteArchive(listOf(initial,row),archived,expectedNodus=false){results+=it}.await()}
        assertFalse(result.nodus);assertEquals(listOf(initial.id,second),result.committedIds);assertTrue(result.failures.isEmpty());assertTrue(calls.tryReceive().isFailure);assertEquals(archived,notes.getById(initial.id).first()!!.isArchived);assertEquals(archived,notes.getById(second).first()!!.isArchived);retained()
    }
    @Test fun lateResultCannotPublishToAnotherViewOwnerOrSameDestinationEntry():Unit=runBlocking {
        individualGates=true
        for(changed in listOf("view","owner","entry")){
            val before=requireNotNull(notes.getById(initial.id).first());if(before.isArchived==archived)notes.patchActivityArchive(initial.id,!archived)
            val observed=requireNotNull(notes.getById(initial.id).first());val view=android.view.View(RuntimeEnvironment.getApplication());val owner=mockk<androidx.lifecycle.LifecycleOwner>();val entry=mockk<androidx.navigation.NavBackStackEntry>();val other=mockk<androidx.navigation.NavBackStackEntry>()
            every{entry.destination.id}returns org.qosp.notes.R.id.fragment_editor;every{other.destination.id}returns org.qosp.notes.R.id.fragment_editor
            var currentView:android.view.View?=view;var currentOwner:androidx.lifecycle.LifecycleOwner?=owner;var currentEntry:androidx.navigation.NavBackStackEntry?=entry
            fun valid()=org.qosp.notes.ui.common.isNoteLifecycleOriginCurrent(view,owner,entry,currentView,currentOwner,currentEntry)
            assertTrue(valid());var published=0;val action=model.requestNoteArchive(listOf(observed),archived){if(valid())published++};val write=withTimeout(5000){calls.receive()}
            when(changed){"view"->currentView=android.view.View(RuntimeEnvironment.getApplication());"owner"->currentOwner=mockk();else->currentEntry=other};assertFalse(valid());write.permit.complete(Unit);val result=withTimeout(5000){action.await()}
            assertEquals(listOf(initial.id),result.committedIds);assertEquals(0,published);assertEquals(archived,notes.getById(initial.id).first()!!.isArchived);retained()
        }
    }
    @Test fun legacyPartialBatchKeepsEarlierLocalCommitAndStopsAfterFirstFailure():Unit=runBlocking {
        val second=notes.insertNote(Note(title="legacy middle",isArchived=!archived));val third=notes.insertNote(Note(title="legacy last",isArchived=!archived))
        val middle=requireNotNull(notes.getById(second).first());val last=requireNotNull(notes.getById(third).first())
        preferences.set(CloudService.NEXTCLOUD);selected=false
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_legacy_middle_archive BEFORE UPDATE ON notes WHEN NEW.id=$second BEGIN SELECT RAISE(ABORT,'synthetic_legacy_middle_archive'); END")
        val result=withTimeout(5000){model.requestNoteArchive(listOf(initial,middle,last),archived,expectedNodus=false){results+=it}.await()}
        assertEquals(archived,notes.getById(initial.id).first()!!.isArchived);assertEquals(middle,notes.getById(second).first());assertEquals(last,notes.getById(third).first())
        assertEquals("Legacy updateNotes is an ordered per-row loop, not an atomic batch; keep its actual committed prefix",listOf(initial.id),result.committedIds)
        assertEquals(setOf(second,third),result.failures.keys);assertTrue(result.failures[second] is android.database.sqlite.SQLiteException);assertTrue(result.failures[second]!!.message!!.contains("synthetic_legacy_middle_archive"));assertSame(result.failures[second],result.failures[third]);retained()
    }
    @Test fun successCallbackMustWaitForActualOwnedArchiveCommit():Unit=runBlocking {
        val job=model.requestNoteArchive(listOf(initial),archived){results+=it};val write=withTimeout(5000){calls.receive()};val early=results.any{initial.id in it.committedIds}
        assertEquals(initial,notes.getById(initial.id).first());release.complete(Unit);withTimeout(5000){job.join();write.owner.join()};assertNull(write.finished.await());retained()
        val after=requireNotNull(notes.getById(initial.id).first());assertEquals(initial.copy(isArchived=archived,modifiedDate=after.modifiedDate),after)
        assertFalse("No success/navigation/selection callback before owned local archive commit",early);assertEquals(listOf(initial.id),results.single().committedIds)
    }
    @Test fun failedCaptureMustNotEscapeOrPublishSuccessfulArchiveCompletion() {
        var escaped:android.database.sqlite.SQLiteException?=null;var actualFailure:Throwable?=null;var rollbackChecked=false
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_archive_completion BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_archive_capture'); END")
            val job=model.requestNoteArchive(listOf(initial),archived){results+=it};val write=withTimeout(5000){calls.receive()};release.complete(Unit)
            actualFailure=withTimeout(5000){write.finished.await()};withTimeout(5000){job.join();write.owner.join()}
            assertTrue(actualFailure is android.database.sqlite.SQLiteException);assertTrue(actualFailure!!.message!!.contains("synthetic_archive_capture"));assertEquals(initial,notes.getById(initial.id).first());retained();rollbackChecked=true
        }}}catch(t:android.database.sqlite.SQLiteException){escaped=t}
        println("ARCHIVE_CAPTURE_FAILURE archive=$archived rollback=$rollbackChecked original_uncaught=${escaped?.javaClass?.simpleName} callback_committed=${results.flatMap{it.committedIds}}")
        assertTrue(rollbackChecked);assertTrue("Failed capture cannot publish success/navigation/selection clearing",results.none{initial.id in it.committedIds});assertNull("Ordinary owned-field failure must be returned, not crash the Activity VM",escaped);assertSame(actualFailure,results.single().failures[initial.id]);assertTrue(messages.none{it.contains("synthetic_archive_capture")})
    }
}
