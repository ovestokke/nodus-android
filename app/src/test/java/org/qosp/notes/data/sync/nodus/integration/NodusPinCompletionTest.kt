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
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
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
import org.qosp.notes.ui.widget.NotesWidgetViewsFactory
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** Actual owned pin/Room/adapter and real one-shot widget factory read, not launcher delivery. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusPinCompletionTest(private val pinned:Boolean) {
    companion object {@JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name="pin={0}") fun cases()=listOf(arrayOf<Any>(true),arrayOf<Any>(false))}
    private lateinit var dir:File;private lateinit var db:AppDatabase;private lateinit var scope:CoroutineScope
    private lateinit var bridge:NodusAppBridge;private lateinit var notes:NoteRepositoryImpl;private lateinit var repository:NoteRepository
    private lateinit var model:ActivityViewModel;private lateinit var prefs:PreferenceRepository;private lateinit var manager:ReminderManager
    private lateinit var initial:Note;private lateinit var applied:ReminderAlarmState;private lateinit var frozen:NodusOutbox;private lateinit var factory:NotesWidgetViewsFactory
    private var selected=true;private val release=CompletableDeferred<Unit>();private val calls=Channel<Write>(Channel.UNLIMITED);private val writes=java.util.concurrent.CopyOnWriteArrayList<Write>()
    private val results=ConcurrentLinkedQueue<ActivityViewModel.NoteLifecycleResult>();private val refreshCount=AtomicInteger();private val refreshDone=CompletableDeferred<Unit>()
    private var refreshedIds=emptyList<Long>();private var clockMocked=false
    private lateinit var activity:org.robolectric.android.controller.ActivityController<androidx.activity.ComponentActivity>
    private lateinit var adapter:org.qosp.notes.ui.common.recycler.ExtendedListAdapter<Note,androidx.recyclerview.widget.RecyclerView.ViewHolder>
    private var revision=0L;private var last=emptyList<Long>()
    private class Write(val owner:Job,val id:Long){val finished=CompletableDeferred<Throwable?>();val permit=CompletableDeferred<Unit>()}
    private var individualGates=false;private var holdText=false;private var editorStore:androidx.lifecycle.ViewModelStore?=null
    private val textCalls=Channel<TextWrite>(Channel.UNLIMITED);private val textWrites=java.util.concurrent.CopyOnWriteArrayList<TextWrite>()
    private class TextWrite(val owner:Job){val finished=CompletableDeferred<Throwable?>();val permit=CompletableDeferred<Unit>()}
    @Before fun setup():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());dir=Files.createTempDirectory("nodus-pin-completion-room").toFile();db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(dir,"notes.db").path).allowMainThreadQueries().build();scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val cfg=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device");bridge=NodusAppBridge(db,{selected}){cfg};db.nodusDao.createConnection(NodusConnection("c",cfg.origin.toString(),"owner","device","epoch",realmId="synthetic-realm"));bridge.activate("c")
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing}returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),bridge)
        val id=notes.insertNote(Note(title="\uFEFFpin title  ",content="\uFEFFpin raw body\r\n\u0000  ",isPinned=!pinned,creationDate=100,modifiedDate=200));ReminderRepository(db.reminderDao,bridge).insert(Reminder("kept alarm",id,java.time.Instant.now().epochSecond+3600))
        val root=db.nodusDao.existingRootFixture(id,"pin-map","pin-wire","pin-key");val body=NodusJson.encode(V2EditNote.serializer(),V2EditNote("device","prior-request","1",text=WireField.Present("\uFEFFfrozen original"))).toByteArray();db.nodusDao.recordLocalChange("c",root.mappingId,0,"prior-intent",NodusJson.encode(NodusDraft.serializer(),NodusDraft("PATCH","/api/v2/notes/${root.wireId}",body,"device","prior-request","epoch",null)).toByteArray());db.nodusDao.prepare(NodusOutbox("c","prior-op","prior-intent",root.mappingId,1,"v2","PATCH","/api/v2/notes/${root.wireId}","application/json",body,null,null,null,"device","prior-request","epoch",NodusOutboxState.PREPARED));db.nodusDao.markAttempt("c","prior-op");db.nodusDao.recordOutcome(NodusEvidence("c","unknown","prior-op","epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"manual:synthetic_unknown"));frozen=requireNotNull(db.nodusDao.outbox("c","prior-op"))
        initial=requireNotNull(notes.getById(id).first());manager=ReminderManager(RuntimeEnvironment.getApplication(),ReminderRepository(db.reminderDao,bridge),notes,db,bridge);val reminder=initial.reminders.single();manager.schedule(reminder.id,reminder.date,reminder.noteId,reminder.name,reminder.alarmFingerprint);applied=ReminderAlarmState(reminder.id,reminder.noteId,reminder.date,reminder.name,reminder.alarmFingerprint);db.reminderDao.appliedAlarm(applied)
        repository=object:NoteRepository by notes {
            override suspend fun patchActivityPin(noteId:Long,pinned:Boolean){val w=Write(currentCoroutineContext()[Job]!!,noteId);writes+=w;calls.send(w);try{if(individualGates)w.permit.await()else release.await();notes.patchActivityPin(noteId,pinned);w.finished.complete(null)}catch(t:Throwable){w.finished.complete(t);throw t}}
            override suspend fun patchEditorText(noteId:Long,title:String?,content:String?){val w=TextWrite(currentCoroutineContext()[Job]!!);textWrites+=w;textCalls.send(w);try{if(holdText)w.permit.await();notes.patchEditorText(noteId,title,content);w.finished.complete(null)}catch(t:Throwable){w.finished.complete(t);throw t}}
        }
        prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true));prefs.set(CloudService.NODUS);model=ActivityViewModel(repository,NotebookRepository(db.notebookDao,notes,bridge),prefs,mockk(relaxed=true),manager,mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true))
        startKoin{modules(module{single<NoteRepository>{notes}})};factory=NotesWidgetViewsFactory(RuntimeEnvironment.getApplication())
        activity=org.robolectric.Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        adapter=object:org.qosp.notes.ui.common.recycler.ExtendedListAdapter<Note,androidx.recyclerview.widget.RecyclerView.ViewHolder>(object:androidx.recyclerview.widget.DiffUtil.ItemCallback<Note>(){override fun areItemsTheSame(oldItem:Note,newItem:Note)=oldItem.id==newItem.id;override fun areContentsTheSame(oldItem:Note,newItem:Note)=oldItem==newItem}){
            override fun getItemId(position:Int)=getItem(position).id
            override fun onCreateViewHolder(parent:android.view.ViewGroup,viewType:Int)=object:androidx.recyclerview.widget.RecyclerView.ViewHolder(android.view.View(parent.context)){}
            override fun onBindViewHolder(holder:androidx.recyclerview.widget.RecyclerView.ViewHolder,position:Int)=Unit
        };adapter.enableSelection(activity.get()){ids->if(last!=ids){revision++;last=ids.toList()}};adapter.toggleSelectionForItem(id)
    }
    @After fun close():Unit=runBlocking {release.complete(Unit);writes.forEach{it.permit.complete(Unit)};textWrites.forEach{it.permit.complete(Unit)};editorStore?.clear();model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();scope.cancel();scope.coroutineContext[Job]!!.join();factory.onDestroy();stopKoin();db.close();activity.pause().stop().destroy();if(clockMocked)unmockkStatic(java.time.Instant::class);Dispatchers.resetMain();println("PIN_COMPLETION_PRIVATE_ROOM pin=$pinned path=${dir.path}")}
    private fun refresh(){factory.onDataSetChanged();refreshedIds=(0 until factory.getCount()).map{factory.getItemId(it)};refreshCount.incrementAndGet();refreshDone.complete(Unit)}
    private suspend fun retained(){val actual=requireNotNull(db.nodusDao.outbox("c","prior-op"));assertEquals(frozen.copy(body=null),actual.copy(body=null));assertArrayEquals(frozen.body,actual.body);assertEquals(listOf(applied),db.reminderDao.alarmStates());assertTrue(manager.isReminderSet(applied.id,applied.noteId))}
    private fun selectedResult(submitted:Long,result:ActivityViewModel.NoteLifecycleResult){results+=result;org.qosp.notes.ui.common.lifecycleSelectionToClear(submitted,revision,adapter.selectedItemIds,result.committedIds).forEach{adapter.toggleSelectionForItem(it)}}
    private suspend fun editor():org.qosp.notes.ui.editor.EditorViewModel {
        val e=org.qosp.notes.ui.editor.EditorViewModel(repository,NotebookRepository(db.notebookDao,notes,bridge),prefs);val store=androidx.lifecycle.ViewModelStore().also{editorStore=it};val f=object:androidx.lifecycle.ViewModelProvider.Factory{@Suppress("UNCHECKED_CAST")override fun<T:androidx.lifecycle.ViewModel>create(modelClass:Class<T>):T=e as T};androidx.lifecycle.ViewModelProvider(store,f)[org.qosp.notes.ui.editor.EditorViewModel::class.java];e.initialize(initial.id,"","",emptyList(),false,null);withTimeout(5000){e.data.first{it.note?.id==initial.id}};return e
    }
    @Test fun mixedObservedInversesStayFrozenAndPreserveNewerUnrelatedFields():Unit=runBlocking {
        val second=notes.insertNote(Note(title="opposite observed pin",isPinned=pinned));val row=requireNotNull(notes.getById(second).first());val observed=listOf(initial,row)
        val action=model.requestNotePin(observed,afterCommit=::refresh){results+=it};withTimeout(5000){calls.receive()};notes.patchActivityPin(initial.id,pinned);notes.patchEditorText(initial.id,"\uFEFFnew current title","\uFEFFnew current body\r\n\u0000  ");val current=requireNotNull(notes.getById(initial.id).first());release.complete(Unit);val result=withTimeout(5000){action.await()};withTimeout(5000){refreshDone.await()}
        val after=requireNotNull(notes.getById(initial.id).first());assertEquals(current.copy(isPinned=pinned,modifiedDate=after.modifiedDate),after);assertEquals(!pinned,notes.getById(second).first()!!.isPinned);assertEquals(observed.map{it.id},result.committedIds)
        val resources=RuntimeEnvironment.getApplication().resources;val text=org.qosp.notes.ui.common.notePinResultMessage(resources,result,observed.associate{it.id to !it.isPinned},2);assertEquals(resources.getQuantityString(org.qosp.notes.R.plurals.nodus_notes_pinned,1,1)+" "+resources.getQuantityString(org.qosp.notes.R.plurals.nodus_notes_unpinned,1,1),text);retained()
    }
    @Test fun partialPinKeepsFailedSelectionAndRefreshesOnlyCommittedDatabaseState():Unit=runBlocking {
        val fixed=java.time.Instant.ofEpochSecond(150);mockkStatic(java.time.Instant::class);clockMocked=true;every{java.time.Instant.now()}returns fixed
        val second=notes.insertNote(Note(title="failed middle",isPinned=!pinned));val third=notes.insertNote(Note(title="opposite last",isPinned=pinned));val middle=requireNotNull(notes.getById(second).first());val lastRow=requireNotNull(notes.getById(third).first());val observed=listOf(initial,middle,lastRow);adapter.toggleSelectionForItem(second);adapter.toggleSelectionForItem(third)
        val changed=localJson.encodeToString(Note.serializer(),middle.copy(isPinned=pinned,modifiedDate=150)).replace("'","''");db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_middle_pin BEFORE INSERT ON nodus_captures WHEN instr(NEW.afterBody,'$changed')>0 AND instr(NEW.beforeBody,'$changed')=0 BEGIN SELECT RAISE(ABORT,'synthetic_middle_pin'); END")
        val submitted=revision;val action=model.requestNotePin(observed,afterCommit=::refresh){selectedResult(submitted,it)};withTimeout(5000){calls.receive()};release.complete(Unit);val result=withTimeout(5000){action.await();refreshDone.await();results.single()};assertEquals(listOf(initial.id,third),result.committedIds);assertEquals(setOf(second),result.failures.keys);assertTrue(result.failures[second] is android.database.sqlite.SQLiteException);assertEquals(listOf(second),adapter.selectedItemIds);assertEquals(middle,notes.getById(second).first());assertEquals(1,refreshCount.get())
        assertEquals(observed.map{notes.getById(it.id).first()!!}.filter{it.isPinned}.map{it.id}.toSet(),refreshedIds.toSet());val resources=RuntimeEnvironment.getApplication().resources;val message=org.qosp.notes.ui.common.notePinResultMessage(resources,result,observed.associate{it.id to !it.isPinned},3);assertTrue(message.contains(resources.getQuantityString(org.qosp.notes.R.plurals.nodus_notes_pinned,1,1)));assertTrue(message.contains(resources.getQuantityString(org.qosp.notes.R.plurals.nodus_notes_unpinned,1,1)));assertTrue(message.contains(resources.getQuantityString(org.qosp.notes.R.plurals.nodus_lifecycle_notes_kept,1,1)));retained()
    }
    @Test fun modeFlipHasNoLegacyFallbackAndNoRefreshWithoutCommit():Unit=runBlocking {
        val action=model.requestNotePin(listOf(initial),expectedNodus=true,afterCommit=::refresh){results+=it};withTimeout(5000){calls.receive()};prefs.set(CloudService.NEXTCLOUD);selected=false;release.complete(Unit);val result=withTimeout(5000){action.await()};assertTrue(result.committedIds.isEmpty());assertEquals("nodus_storage_selection_changed",result.failures[initial.id]?.message);assertEquals(0,refreshCount.get());assertEquals(initial,notes.getById(initial.id).first());val resources=RuntimeEnvironment.getApplication().resources;assertEquals(resources.getQuantityString(org.qosp.notes.R.plurals.nodus_pin_failed,1),org.qosp.notes.ui.common.notePinResultMessage(resources,result,mapOf(initial.id to pinned),1));retained()
    }
    @Test fun cancellationBeforeMutationHasNoSuccessOrWidgetWork():Unit=runBlocking {
        val action=model.requestNotePin(listOf(initial),afterCommit=::refresh){results+=it};val write=withTimeout(5000){calls.receive()};action.cancelAndJoin();assertTrue(write.finished.await() is CancellationException);assertTrue(results.isEmpty());assertEquals(0,refreshCount.get());assertEquals(initial,notes.getById(initial.id).first());retained()
    }
    @Test fun cancelledPartialCommandStillSchedulesApplicationRefreshForCommittedPrefix():Unit=runBlocking {
        individualGates=true;val second=notes.insertNote(Note(title="held middle",isPinned=!pinned));val third=notes.insertNote(Note(title="not run",isPinned=!pinned));val middle=requireNotNull(notes.getById(second).first());val lastRow=requireNotNull(notes.getById(third).first());val action=model.requestNotePin(listOf(initial,middle,lastRow),afterCommit=::refresh){results+=it};withTimeout(5000){calls.receive()}.permit.complete(Unit);val write=withTimeout(5000){calls.receive()};action.cancelAndJoin();assertTrue(write.finished.await() is CancellationException);withTimeout(5000){refreshDone.await()};assertEquals(1,refreshCount.get());assertTrue(results.isEmpty());assertTrue(calls.tryReceive().isFailure);assertEquals(pinned,notes.getById(initial.id).first()!!.isPinned);assertEquals(middle,notes.getById(second).first());assertEquals(lastRow,notes.getById(third).first());retained()
    }
    @Test fun failedApplicationRefreshDoesNotReclassifyOrReplayCommittedSql():Unit=runBlocking {
        val attempted=CompletableDeferred<Unit>();val error=java.io.IOException("synthetic_widget_failure");val action=model.requestNotePin(listOf(initial),afterCommit={attempted.complete(Unit);throw error}){results+=it};withTimeout(5000){calls.receive()};release.complete(Unit);val result=withTimeout(5000){action.await();attempted.await();results.single()};assertEquals(listOf(initial.id),result.committedIds);assertTrue(result.failures.isEmpty());assertEquals(1,writes.size);assertTrue(calls.tryReceive().isFailure);assertEquals(pinned,notes.getById(initial.id).first()!!.isPinned);retained()
    }
    @Test fun losingRequestingViewAwaitDoesNotLoseCommittedPinOrApplicationRefresh():Unit=runBlocking {
        val visible=CoroutineScope(SupervisorJob()+Dispatchers.Main);val actual=model.requestNotePin(listOf(initial),afterCommit=::refresh);val waiting=visible.launch{actual.await()};withTimeout(5000){calls.receive()};visible.cancel();waiting.join();release.complete(Unit);withTimeout(5000){actual.await();refreshDone.await()};assertEquals(1,refreshCount.get());assertEquals(if(pinned)listOf(initial.id)else emptyList<Long>(),refreshedIds);retained()
    }
    @Test fun applicationRefreshAlreadyStartedIsNotCancelledWithActivityVm():Unit=runBlocking {
        val started=CompletableDeferred<Unit>();val permit=CompletableDeferred<Unit>();val action=model.requestNotePin(listOf(initial),afterCommit={started.complete(Unit);runBlocking{withTimeout(5000){permit.await()}};refresh()})
        withTimeout(5000){calls.receive()};release.complete(Unit);withTimeout(5000){started.await()};model.viewModelScope.coroutineContext[Job]!!.cancel();permit.complete(Unit);withTimeout(5000){refreshDone.await();action.join()};assertEquals(1,refreshCount.get());assertEquals(pinned,notes.getById(initial.id).first()!!.isPinned);retained()
    }
    @Test fun legacyOrderedPrefixRetainsInverseIntentAndStopsBeforeUnprocessedRows():Unit=runBlocking {
        val second=notes.insertNote(Note(title="legacy failed",isPinned=pinned));val third=notes.insertNote(Note(title="legacy unprocessed",isPinned=!pinned));val middle=requireNotNull(notes.getById(second).first());val lastRow=requireNotNull(notes.getById(third).first());prefs.set(CloudService.NEXTCLOUD);selected=false;db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_legacy_pin BEFORE UPDATE ON notes WHEN NEW.id=$second BEGIN SELECT RAISE(ABORT,'synthetic_legacy_pin'); END")
        val result=withTimeout(5000){model.requestNotePin(listOf(initial,middle,lastRow),expectedNodus=false,afterCommit=::refresh){results+=it}.await()};withTimeout(5000){refreshDone.await()};assertFalse(result.nodus);assertEquals(listOf(initial.id),result.committedIds);assertEquals(setOf(second,third),result.failures.keys);assertTrue(result.failures[second] is android.database.sqlite.SQLiteException);assertSame(result.failures[second],result.failures[third]);assertEquals(pinned,notes.getById(initial.id).first()!!.isPinned);assertEquals(middle,notes.getById(second).first());assertEquals(lastRow,notes.getById(third).first());assertTrue(calls.tryReceive().isFailure);retained()
    }
    @Test fun newerOffOnSelectionCannotBeClearedByOldPinCompletion():Unit=runBlocking {
        val submitted=revision;val action=model.requestNotePin(listOf(initial),afterCommit=::refresh){selectedResult(submitted,it)};withTimeout(5000){calls.receive()};adapter.toggleSelectionForItem(initial.id);adapter.toggleSelectionForItem(initial.id);release.complete(Unit);withTimeout(5000){action.await();refreshDone.await()};assertEquals(listOf(initial.id),adapter.selectedItemIds);retained()
    }
    @Test fun editorPreparationAndLaterInputStayOpenWithoutChangingObservedPinIntent():Unit=runBlocking {
        holdText=true;val editor=editor();val first="\uFEFFbefore pin\r\n\u0000  ";val later="\uFEFFlater input\r\n\u0000  ";editor.setNoteContent(first);val text=withTimeout(5000){textCalls.receive()};var action:Deferred<ActivityViewModel.NoteLifecycleResult>?=null
        val preparation=editor.onBackRequested(prepareLocalInput={editor.flushVisibleInput(initial.id,initial.title,first,null);true}){action=model.requestNotePin(listOf(initial),afterCommit=::refresh){results+=it};false};assertTrue(calls.tryReceive().isFailure);notes.patchActivityPin(initial.id,pinned);text.permit.complete(Unit);withTimeout(5000){preparation!!.join();text.owner.join()};withTimeout(5000){calls.receive()};editor.setNoteContent(later);val next=withTimeout(5000){textCalls.receive()};release.complete(Unit);withTimeout(5000){action!!.await();refreshDone.await()};assertEquals(later,editor.localContentInput(initial.id));next.permit.complete(Unit);withTimeout(5000){next.owner.join()};assertEquals(later,notes.getById(initial.id).first()!!.content);assertEquals(pinned,notes.getById(initial.id).first()!!.isPinned);retained()
    }
    @Test fun failedEditorPreparationKeepsRawInputAndSubmitsNoPinOrWidgetWork():Unit=runBlocking {
        holdText=true;val editor=editor();val raw="\uFEFFkept pre-pin input\r\n\u0000  ";db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_pin_prep_insert BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_pin_prep'); END");db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_pin_prep_update BEFORE UPDATE ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_pin_prep'); END");editor.setNoteContent(raw);val text=withTimeout(5000){textCalls.receive()};var submitted=false;val kept=CompletableDeferred<Unit>();val prep=editor.onBackRequested(prepareLocalInput={editor.flushVisibleInput(initial.id,initial.title,raw,null);true},onLocalFailure={kept.complete(Unit)}){submitted=true;model.requestNotePin(listOf(initial),afterCommit=::refresh);false};text.permit.complete(Unit);withTimeout(5000){kept.await();prep!!.join()};assertFalse(submitted);assertTrue(calls.tryReceive().isFailure);assertEquals(0,refreshCount.get());assertEquals(raw,editor.localContentInput(initial.id));assertEquals(initial,notes.getById(initial.id).first());retained()
    }
    @Test fun realWidgetFactoryRefreshMustReadCommittedPinState():Unit=runBlocking {
        val job=model.requestNotePin(listOf(initial),afterCommit=::refresh){results+=it};val write=withTimeout(5000){calls.receive()};assertEquals(initial,notes.getById(initial.id).first());release.complete(Unit);withTimeout(5000){job.join();write.owner.join();refreshDone.await()};assertNull(write.finished.await());retained()
        val after=requireNotNull(notes.getById(initial.id).first());assertEquals(initial.copy(isPinned=pinned,modifiedDate=after.modifiedDate),after)
        assertEquals("The actual one-shot widget factory refresh must observe the locally committed pin state",if(pinned)listOf(initial.id)else emptyList<Long>(),refreshedIds);assertEquals(1,refreshCount.get())
    }
    @Test fun actualSelectionMustNotClearWhileOwnedPinIsHeld():Unit=runBlocking {
        val submitted=revision;val job=model.requestNotePin(listOf(initial)){selectedResult(submitted,it)};val write=withTimeout(5000){calls.receive()};val early=adapter.selectedItemIds.isEmpty();release.complete(Unit);withTimeout(5000){job.join();write.owner.join()};retained();assertEquals(pinned,notes.getById(initial.id).first()!!.isPinned);assertFalse("Pin must not clear affected selection before LOCAL commit",early);assertTrue(adapter.selectedItemIds.isEmpty())
    }
    @Test fun captureRollbackMustNotRefreshWidgetsOrClearActualSelection() {
        var escaped:android.database.sqlite.SQLiteException?=null;var error:Throwable?=null;var checked=false
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_pin_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_pin_capture'); END")
            val submitted=revision;val job=model.requestNotePin(listOf(initial),afterCommit=::refresh){selectedResult(submitted,it)};val write=withTimeout(5000){calls.receive()};release.complete(Unit);error=withTimeout(5000){write.finished.await()};withTimeout(5000){job.join();write.owner.join()};assertTrue(error is android.database.sqlite.SQLiteException);assertTrue(error!!.message!!.contains("synthetic_pin_capture"));assertEquals(initial,notes.getById(initial.id).first());retained();checked=true
        }}}catch(t:android.database.sqlite.SQLiteException){escaped=t}
        println("PIN_CAPTURE_FAILURE pin=$pinned rollback=$checked original_uncaught=${escaped?.javaClass?.simpleName} refreshes=${refreshCount.get()} selected=${adapter.selectedItemIds}")
        assertTrue(checked);assertEquals("Rollback must not announce a postcommit widget refresh",0,refreshCount.get());assertEquals(listOf(initial.id),adapter.selectedItemIds);assertNull(escaped);assertSame(error,results.single().failures[initial.id])
    }
}
