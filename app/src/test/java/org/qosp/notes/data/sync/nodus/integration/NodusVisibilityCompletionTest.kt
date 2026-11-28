package org.qosp.notes.data.sync.nodus.integration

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
import org.qosp.notes.ui.reminders.ReminderManager
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue

/** Actual owned hidden-field/Room/VM and adapter selection callbacks, not native toolbar/touch. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusVisibilityCompletionTest(private val hidden:Boolean) {
    companion object {@JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name="hidden={0}") fun cases()=listOf(arrayOf<Any>(true),arrayOf<Any>(false))}
    private lateinit var dir:File;private lateinit var db:AppDatabase;private lateinit var scope:CoroutineScope
    private lateinit var notes:NoteRepositoryImpl;private lateinit var repository:NoteRepository;private lateinit var model:ActivityViewModel
    private lateinit var prefs:PreferenceRepository;private lateinit var bridge:NodusAppBridge;private lateinit var manager:ReminderManager
    private lateinit var initial:Note;private lateinit var applied:ReminderAlarmState;private lateinit var frozen:NodusOutbox
    private var selected=true;private val release=CompletableDeferred<Unit>();private val calls=Channel<Write>(Channel.UNLIMITED)
    private val writes=java.util.concurrent.CopyOnWriteArrayList<Write>();private val results=ConcurrentLinkedQueue<ActivityViewModel.NoteLifecycleResult>()
    private lateinit var activity:org.robolectric.android.controller.ActivityController<androidx.activity.ComponentActivity>
    private lateinit var adapter:org.qosp.notes.ui.common.recycler.ExtendedListAdapter<Note,androidx.recyclerview.widget.RecyclerView.ViewHolder>
    private var revision=0L;private var last=emptyList<Long>();private var clockMocked=false
    private var individualGates=false;private var holdText=false;private var editorStore:androidx.lifecycle.ViewModelStore?=null
    private val textCalls=Channel<TextWrite>(Channel.UNLIMITED);private val textWrites=java.util.concurrent.CopyOnWriteArrayList<TextWrite>()
    private class TextWrite(val owner:Job){val finished=CompletableDeferred<Throwable?>();val permit=CompletableDeferred<Unit>()}
    private class Write(val owner:Job,val id:Long){val finished=CompletableDeferred<Throwable?>();val permit=CompletableDeferred<Unit>()}
    @Before fun setup():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());dir=Files.createTempDirectory("nodus-visibility-completion-room").toFile()
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(dir,"notes.db").path).allowMainThreadQueries().build();scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val cfg=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device");bridge=NodusAppBridge(db,{selected}){cfg}
        db.nodusDao.createConnection(NodusConnection("c",cfg.origin.toString(),"owner","device","epoch",realmId="synthetic-realm"));bridge.activate("c")
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing}returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),bridge)
        val id=notes.insertNote(Note(title="\uFEFFvisibility title  ",content="\uFEFFraw source\r\n\u0000  ",isHidden=!hidden,creationDate=100,modifiedDate=200));ReminderRepository(db.reminderDao,bridge).insert(Reminder("unchanged intent",id,java.time.Instant.now().epochSecond+3600))
        val root=db.nodusDao.existingRootFixture(id,"visibility-map","visibility-wire","visibility-key");val body=NodusJson.encode(V2EditNote.serializer(),V2EditNote("device","prior-request","1",text=WireField.Present("\uFEFFfrozen original"))).toByteArray()
        db.nodusDao.recordLocalChange("c",root.mappingId,0,"prior-intent",NodusJson.encode(NodusDraft.serializer(),NodusDraft("PATCH","/api/v2/notes/${root.wireId}",body,"device","prior-request","epoch",null)).toByteArray());db.nodusDao.prepare(NodusOutbox("c","prior-op","prior-intent",root.mappingId,1,"v2","PATCH","/api/v2/notes/${root.wireId}","application/json",body,null,null,null,"device","prior-request","epoch",NodusOutboxState.PREPARED));db.nodusDao.markAttempt("c","prior-op");db.nodusDao.recordOutcome(NodusEvidence("c","unknown","prior-op","epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"manual:synthetic_unknown"));frozen=requireNotNull(db.nodusDao.outbox("c","prior-op"))
        initial=requireNotNull(notes.getById(id).first());manager=ReminderManager(RuntimeEnvironment.getApplication(),ReminderRepository(db.reminderDao,bridge),notes,db,bridge);val reminder=initial.reminders.single();manager.schedule(reminder.id,reminder.date,reminder.noteId,reminder.name,reminder.alarmFingerprint);applied=ReminderAlarmState(reminder.id,reminder.noteId,reminder.date,reminder.name,reminder.alarmFingerprint);db.reminderDao.appliedAlarm(applied)
        repository=object:NoteRepository by notes {
            override suspend fun patchActivityHidden(noteId:Long,hidden:Boolean){val w=Write(currentCoroutineContext()[Job]!!,noteId);writes+=w;calls.send(w);try{if(individualGates)w.permit.await()else release.await();notes.patchActivityHidden(noteId,hidden);w.finished.complete(null)}catch(t:Throwable){w.finished.complete(t);throw t}}
            override suspend fun patchEditorText(noteId:Long,title:String?,content:String?){val w=TextWrite(currentCoroutineContext()[Job]!!);textWrites+=w;textCalls.send(w);try{if(holdText)w.permit.await();notes.patchEditorText(noteId,title,content);w.finished.complete(null)}catch(t:Throwable){w.finished.complete(t);throw t}}
        }
        prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true));prefs.set(CloudService.NODUS);model=ActivityViewModel(repository,NotebookRepository(db.notebookDao,notes,bridge),prefs,mockk(relaxed=true),manager,mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true))
        activity=org.robolectric.Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        adapter=object:org.qosp.notes.ui.common.recycler.ExtendedListAdapter<Note,androidx.recyclerview.widget.RecyclerView.ViewHolder>(object:androidx.recyclerview.widget.DiffUtil.ItemCallback<Note>(){
            override fun areItemsTheSame(oldItem:Note,newItem:Note)=oldItem.id==newItem.id
            override fun areContentsTheSame(oldItem:Note,newItem:Note)=oldItem==newItem
        }){
            override fun getItemId(position:Int)=getItem(position).id
            override fun onCreateViewHolder(parent:android.view.ViewGroup,viewType:Int)=object:androidx.recyclerview.widget.RecyclerView.ViewHolder(android.view.View(parent.context)){}
            override fun onBindViewHolder(holder:androidx.recyclerview.widget.RecyclerView.ViewHolder,position:Int)=Unit
        }
        adapter.enableSelection(activity.get()){ids->if(last!=ids){revision++;last=ids.toList()}};adapter.toggleSelectionForItem(id)
    }
    @After fun close():Unit=runBlocking {release.complete(Unit);writes.forEach{it.permit.complete(Unit)};textWrites.forEach{it.permit.complete(Unit)};editorStore?.clear();model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();scope.cancel();scope.coroutineContext[Job]!!.join();db.close();activity.pause().stop().destroy();if(clockMocked)unmockkStatic(java.time.Instant::class);Dispatchers.resetMain();println("VISIBILITY_COMPLETION_PRIVATE_ROOM hidden=$hidden path=${dir.path}")}
    private suspend fun retained(){val actual=requireNotNull(db.nodusDao.outbox("c","prior-op"));assertEquals(frozen.copy(body=null),actual.copy(body=null));assertArrayEquals(frozen.body,actual.body);assertEquals(listOf(applied),db.reminderDao.alarmStates());assertTrue(manager.isReminderSet(applied.id,applied.noteId))}
    private fun selectedResult(submittedRevision:Long,result:ActivityViewModel.NoteLifecycleResult){results+=result;org.qosp.notes.ui.common.lifecycleSelectionToClear(submittedRevision,revision,adapter.selectedItemIds,result.committedIds).forEach{adapter.toggleSelectionForItem(it)}}
    private suspend fun editor():org.qosp.notes.ui.editor.EditorViewModel {
        val e=org.qosp.notes.ui.editor.EditorViewModel(repository,NotebookRepository(db.notebookDao,notes,bridge),prefs);val store=androidx.lifecycle.ViewModelStore().also{editorStore=it}
        val factory=object:androidx.lifecycle.ViewModelProvider.Factory{@Suppress("UNCHECKED_CAST")override fun<T:androidx.lifecycle.ViewModel>create(modelClass:Class<T>):T=e as T};androidx.lifecycle.ViewModelProvider(store,factory)[org.qosp.notes.ui.editor.EditorViewModel::class.java];e.initialize(initial.id,"","",emptyList(),false,null);withTimeout(5000){e.data.first{it.note?.id==initial.id}};return e
    }
    @Test fun newerCurrentFieldsComposeWithVisibilityWithoutAlarmWork():Unit=runBlocking {
        val action=model.requestNoteVisibility(listOf(initial),hidden){results+=it};withTimeout(5000){calls.receive()};notes.patchEditorText(initial.id,"\uFEFFnew title","\uFEFFnew body\r\n\u0000  ");notes.patchActivityPin(initial.id,true)
        val current=requireNotNull(notes.getById(initial.id).first());release.complete(Unit);val result=withTimeout(5000){action.await()};val after=requireNotNull(notes.getById(initial.id).first());assertEquals(current.copy(isHidden=hidden,modifiedDate=after.modifiedDate),after);assertEquals(listOf(initial.id),result.committedIds);assertTrue(result.reminderFailures.isEmpty());retained()
    }
    @Test fun partialNodusVisibilityKeepsFailedSelectionAndFormatsOnlyActualCommits():Unit=runBlocking {
        val fixed=java.time.Instant.ofEpochSecond(150);mockkStatic(java.time.Instant::class);clockMocked=true;every{java.time.Instant.now()}returns fixed
        val second=notes.insertNote(Note(title="middle",isHidden=!hidden));val third=notes.insertNote(Note(title="last",isHidden=!hidden));val middle=requireNotNull(notes.getById(second).first());val lastRow=requireNotNull(notes.getById(third).first());adapter.toggleSelectionForItem(second);adapter.toggleSelectionForItem(third)
        val changed=localJson.encodeToString(Note.serializer(),middle.copy(isHidden=hidden,modifiedDate=150)).replace("'","''");db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_middle_visibility BEFORE INSERT ON nodus_captures WHEN instr(NEW.afterBody,'$changed')>0 AND instr(NEW.beforeBody,'$changed')=0 BEGIN SELECT RAISE(ABORT,'synthetic_middle_visibility'); END")
        val submitted=revision;val action=model.requestNoteVisibility(listOf(initial,middle,lastRow),hidden){selectedResult(submitted,it)};withTimeout(5000){calls.receive()};release.complete(Unit);val result=withTimeout(5000){action.await()}
        assertEquals(listOf(initial.id,third),result.committedIds);assertEquals(setOf(second),result.failures.keys);assertTrue(result.failures[second] is android.database.sqlite.SQLiteException);assertEquals(listOf(second),adapter.selectedItemIds);assertEquals(middle,notes.getById(second).first());retained()
        val resources=RuntimeEnvironment.getApplication().resources;assertEquals(resources.getQuantityString(if(hidden)org.qosp.notes.R.plurals.nodus_notes_hidden else org.qosp.notes.R.plurals.nodus_notes_shown,2,2)+" "+resources.getQuantityString(org.qosp.notes.R.plurals.nodus_lifecycle_notes_kept,1,1),org.qosp.notes.ui.common.noteVisibilityResultMessage(resources,result,hidden,3))
    }
    @Test fun modeFlipWhileOwnedWriteWaitsHasNoLegacyFallbackOrRawGuardCopy():Unit=runBlocking {
        val action=model.requestNoteVisibility(listOf(initial),hidden,expectedNodus=true){results+=it};withTimeout(5000){calls.receive()};prefs.set(CloudService.NEXTCLOUD);selected=false;release.complete(Unit);val result=withTimeout(5000){action.await()};assertTrue(result.committedIds.isEmpty());assertEquals("nodus_storage_selection_changed",result.failures[initial.id]?.message);assertEquals(initial,notes.getById(initial.id).first());retained()
        val resources=RuntimeEnvironment.getApplication().resources;val text=org.qosp.notes.ui.common.noteVisibilityResultMessage(resources,result,hidden,1);assertEquals(resources.getQuantityString(if(hidden)org.qosp.notes.R.plurals.nodus_hide_failed else org.qosp.notes.R.plurals.nodus_show_failed,1),text);assertFalse(text.contains("nodus_storage"))
    }
    @Test fun cancellationBeforeMutationNeverClearsSelection():Unit=runBlocking {
        val submitted=revision;val action=model.requestNoteVisibility(listOf(initial),hidden){selectedResult(submitted,it)};val write=withTimeout(5000){calls.receive()};action.cancelAndJoin();assertTrue(write.finished.await() is CancellationException);assertTrue(results.isEmpty());assertEquals(listOf(initial.id),adapter.selectedItemIds);assertEquals(initial,notes.getById(initial.id).first());retained()
    }
    @Test fun cancellationAfterFirstCommitDoesNotClaimTheBatchOrRunLaterRows():Unit=runBlocking {
        individualGates=true;val second=notes.insertNote(Note(title="held middle",isHidden=!hidden));val third=notes.insertNote(Note(title="not yet run",isHidden=!hidden));val middle=requireNotNull(notes.getById(second).first());val lastRow=requireNotNull(notes.getById(third).first())
        val action=model.requestNoteVisibility(listOf(initial,middle,lastRow),hidden){results+=it};withTimeout(5000){calls.receive()}.permit.complete(Unit);val write=withTimeout(5000){calls.receive()};action.cancelAndJoin();assertTrue(write.finished.await() is CancellationException);assertTrue(calls.tryReceive().isFailure);assertTrue(results.isEmpty());assertEquals(hidden,notes.getById(initial.id).first()!!.isHidden);assertEquals(middle,notes.getById(second).first());assertEquals(lastRow,notes.getById(third).first());retained()
    }
    @Test fun externalOffOnSelectionCannotBeClearedByOldVisibilityResult():Unit=runBlocking {
        val submitted=revision;val action=model.requestNoteVisibility(listOf(initial),hidden){selectedResult(submitted,it)};withTimeout(5000){calls.receive()};adapter.toggleSelectionForItem(initial.id);adapter.toggleSelectionForItem(initial.id);release.complete(Unit);withTimeout(5000){action.await()};assertEquals(listOf(initial.id),adapter.selectedItemIds);assertEquals(hidden,notes.getById(initial.id).first()!!.isHidden);retained()
    }
    @Test fun legacyVisibilityKeepsCommittedPrefixAndOrderedStopAfterSqlFailure():Unit=runBlocking {
        val second=notes.insertNote(Note(title="legacy failed",isHidden=!hidden));val third=notes.insertNote(Note(title="legacy unprocessed",isHidden=!hidden));val middle=requireNotNull(notes.getById(second).first());val lastRow=requireNotNull(notes.getById(third).first());prefs.set(CloudService.NEXTCLOUD);selected=false
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_legacy_visibility BEFORE UPDATE ON notes WHEN NEW.id=$second BEGIN SELECT RAISE(ABORT,'synthetic_legacy_visibility'); END")
        val result=withTimeout(5000){model.requestNoteVisibility(listOf(initial,middle,lastRow),hidden,expectedNodus=false){results+=it}.await()};assertFalse(result.nodus);assertEquals(listOf(initial.id),result.committedIds);assertEquals(setOf(second,third),result.failures.keys);assertTrue(result.failures[second] is android.database.sqlite.SQLiteException);assertSame(result.failures[second],result.failures[third]);assertEquals(hidden,notes.getById(initial.id).first()!!.isHidden);assertEquals(middle,notes.getById(second).first());assertEquals(lastRow,notes.getById(third).first());assertTrue(calls.tryReceive().isFailure);retained()
    }
    @Test fun editorInputPreparationPrecedesVisibilityAndLaterInputStaysInOpenEditor():Unit=runBlocking {
        holdText=true;val editor=editor();val first="\uFEFFbefore visibility\r\n\u0000  ";val later="\uFEFFlater input\r\n\u0000  ";editor.setNoteContent(first);val text=withTimeout(5000){textCalls.receive()};var action:Deferred<ActivityViewModel.NoteLifecycleResult>?=null;var completed=false
        val preparation=editor.onBackRequested(prepareLocalInput={editor.flushVisibleInput(initial.id,initial.title,first,null);true}){action=model.requestNoteVisibility(listOf(initial),hidden){completed=true;results+=it};false}
        assertTrue(calls.tryReceive().isFailure);text.permit.complete(Unit);withTimeout(5000){preparation!!.join();text.owner.join()};withTimeout(5000){calls.receive()};editor.setNoteContent(later);val next=withTimeout(5000){textCalls.receive()};release.complete(Unit);withTimeout(5000){action!!.await()};assertTrue(completed);assertEquals(later,editor.localContentInput(initial.id));next.permit.complete(Unit);withTimeout(5000){next.owner.join()};assertEquals(later,notes.getById(initial.id).first()!!.content);assertEquals(hidden,notes.getById(initial.id).first()!!.isHidden);retained()
    }
    @Test fun failedEditorPreparationRetainsRawInputAndSubmitsNoVisibilityAction():Unit=runBlocking {
        holdText=true;val editor=editor();val raw="\uFEFFkept unsaved input\r\n\u0000  ";db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_visibility_prep_insert BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_visibility_prep'); END");db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_visibility_prep_update BEFORE UPDATE ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_visibility_prep'); END")
        editor.setNoteContent(raw);val text=withTimeout(5000){textCalls.receive()};var submitted=false;val kept=CompletableDeferred<Unit>();val prep=editor.onBackRequested(prepareLocalInput={editor.flushVisibleInput(initial.id,initial.title,raw,null);true},onLocalFailure={kept.complete(Unit)}){submitted=true;model.requestNoteVisibility(listOf(initial),hidden){results+=it};false};text.permit.complete(Unit);withTimeout(5000){kept.await();prep!!.join()};assertFalse(submitted);assertTrue(calls.tryReceive().isFailure);assertEquals(raw,editor.localContentInput(initial.id));assertEquals(initial,notes.getById(initial.id).first());retained()
    }
    @Test fun lateCompletionCannotPublishIntoAnotherViewOwnerOrSameDestinationEntry():Unit=runBlocking {
        val view=android.view.View(RuntimeEnvironment.getApplication());val owner=mockk<androidx.lifecycle.LifecycleOwner>();val entry=mockk<androidx.navigation.NavBackStackEntry>();val other=mockk<androidx.navigation.NavBackStackEntry>();every{entry.destination.id}returns org.qosp.notes.R.id.fragment_editor;every{other.destination.id}returns org.qosp.notes.R.id.fragment_editor
        var currentView:android.view.View?=view;var currentOwner:androidx.lifecycle.LifecycleOwner?=owner;var currentEntry:androidx.navigation.NavBackStackEntry?=entry
        fun valid()=org.qosp.notes.ui.common.isNoteLifecycleOriginCurrent(view,owner,entry,currentView,currentOwner,currentEntry)
        var published=0;val action=model.requestNoteVisibility(listOf(initial),hidden){if(valid())published++};withTimeout(5000){calls.receive()};currentView=android.view.View(RuntimeEnvironment.getApplication());assertFalse(valid());currentView=view;currentOwner=mockk();assertFalse(valid());currentOwner=owner;currentEntry=other;assertFalse(valid());release.complete(Unit);withTimeout(5000){action.await()};assertEquals(0,published);assertEquals(hidden,notes.getById(initial.id).first()!!.isHidden);retained()
    }
    @Test fun actualSelectionMustNotClearBeforeOwnedVisibilityCommit():Unit=runBlocking {
        val submittedRevision=revision;val job=model.requestNoteVisibility(listOf(initial),hidden){selectedResult(submittedRevision,it)};val write=withTimeout(5000){calls.receive()};val early=adapter.selectedItemIds.isEmpty()
        assertEquals(initial,notes.getById(initial.id).first());release.complete(Unit);withTimeout(5000){job.join();write.owner.join()};assertNull(write.finished.await());retained()
        val after=requireNotNull(notes.getById(initial.id).first());assertEquals(initial.copy(isHidden=hidden,modifiedDate=after.modifiedDate),after)
        assertFalse("Actual selection must stay while the owned hidden-field mutation is held",early);assertTrue(adapter.selectedItemIds.isEmpty());assertEquals(listOf(initial.id),results.single().committedIds)
    }
    @Test fun captureRollbackMustKeepActualSelectionAndNotEscapeAsOrdinaryUiFailure() {
        var escaped:android.database.sqlite.SQLiteException?=null;var error:Throwable?=null;var checked=false
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_visibility BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_visibility'); END")
            val submittedRevision=revision;val job=model.requestNoteVisibility(listOf(initial),hidden){selectedResult(submittedRevision,it)};val write=withTimeout(5000){calls.receive()};release.complete(Unit);error=withTimeout(5000){write.finished.await()};withTimeout(5000){job.join();write.owner.join()}
            assertTrue(error is android.database.sqlite.SQLiteException);assertTrue(error!!.message!!.contains("synthetic_visibility"));assertEquals(initial,notes.getById(initial.id).first());retained();checked=true
        }}}catch(t:android.database.sqlite.SQLiteException){escaped=t}
        println("VISIBILITY_CAPTURE_FAILURE hidden=$hidden rollback=$checked original_uncaught=${escaped?.javaClass?.simpleName} selected=${adapter.selectedItemIds}")
        assertTrue(checked);assertEquals("Capture rollback cannot clear the actual affected selection",listOf(initial.id),adapter.selectedItemIds);assertNull(escaped);assertSame(error,results.single().failures[initial.id]);assertTrue(results.single().committedIds.isEmpty())
    }
}
