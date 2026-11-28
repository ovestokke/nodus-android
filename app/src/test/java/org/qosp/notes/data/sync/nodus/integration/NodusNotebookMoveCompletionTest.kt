package org.qosp.notes.data.sync.nodus.integration

import androidx.lifecycle.viewModelScope
import androidx.lifecycle.lifecycleScope
import org.qosp.notes.ui.common.awaitNotebookMove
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
import org.qosp.notes.data.model.Notebook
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
import org.qosp.notes.ui.common.NotebookMoveDialogState
import org.qosp.notes.ui.reminders.ReminderManager
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue

/** Actual production chooser callbacks/VM/owned notebook patch/Room, not native dialog rendering. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusNotebookMoveCompletionTest(private val sameNotebook:Boolean) {
    companion object {@JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name="same-notebook={0}") fun cases()=listOf(arrayOf<Any>(true),arrayOf<Any>(false))}
    private lateinit var dir:File;private lateinit var db:AppDatabase;private lateinit var scope:CoroutineScope
    private lateinit var bridge:NodusAppBridge;private lateinit var notes:NoteRepositoryImpl;private lateinit var model:ActivityViewModel
    private lateinit var prefs:PreferenceRepository;private lateinit var manager:ReminderManager;private lateinit var original:List<Note>
    private lateinit var frozen:NodusOutbox;private lateinit var applied:ReminderAlarmState
    private var selected=true;private var closed=false;private var stateChanges=0;private var moveCallbacks=0;private var expectedNodus=true;private var clockMocked=false
    private val memberships=java.util.concurrent.CopyOnWriteArrayList<List<Long>>()
    private var command:Job?=null;private val release=CompletableDeferred<Unit>();private val calls=Channel<Write>(Channel.UNLIMITED)
    private val results=ConcurrentLinkedQueue<ActivityViewModel.NoteLifecycleResult>();private val writes=java.util.concurrent.CopyOnWriteArrayList<Write>()
    private var a=0L;private var b=0L;private var target=0L
    private class Write(val owner:Job,val id:Long){val finished=CompletableDeferred<Throwable?>()}
    @Before fun setup():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());dir=Files.createTempDirectory("nodus-notebook-move-room").toFile()
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(dir,"notes.db").path).allowMainThreadQueries().build();scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        a=db.notebookDao.insert(Notebook("first"));b=db.notebookDao.insert(Notebook("second"));target=db.notebookDao.insert(Notebook("chosen"))
        val cfg=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device");bridge=NodusAppBridge(db,{selected}){cfg}
        db.nodusDao.createConnection(NodusConnection("c",cfg.origin.toString(),"owner","device","epoch",realmId="synthetic-realm"));bridge.activate("c")
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing}returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),bridge)
        val id=notes.insertNote(Note(title="\uFEFFmove title",content="\uFEFFraw move source\r\n\u0000  ",creationDate=100,modifiedDate=200,notebookId=a))
        ReminderRepository(db.reminderDao,bridge).insert(Reminder("kept alarm",id,java.time.Instant.now().epochSecond+3600))
        val second=if(sameNotebook)null else notes.insertNote(Note(title="different notebook",notebookId=b))
        val root=db.nodusDao.existingRootFixture(id,"move-map","move-wire","move-key")
        val body=NodusJson.encode(V2EditNote.serializer(),V2EditNote("device","prior-request","1",text=WireField.Present("\uFEFFfrozen original"))).toByteArray()
        db.nodusDao.recordLocalChange("c",root.mappingId,0,"prior-intent",NodusJson.encode(NodusDraft.serializer(),NodusDraft("PATCH","/api/v2/notes/${root.wireId}",body,"device","prior-request","epoch",null)).toByteArray())
        db.nodusDao.prepare(NodusOutbox("c","prior-op","prior-intent",root.mappingId,1,"v2","PATCH","/api/v2/notes/${root.wireId}","application/json",body,null,null,null,"device","prior-request","epoch",NodusOutboxState.PREPARED));db.nodusDao.markAttempt("c","prior-op");db.nodusDao.recordOutcome(NodusEvidence("c","unknown","prior-op","epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"manual:synthetic_unknown"));frozen=requireNotNull(db.nodusDao.outbox("c","prior-op"))
        original=listOfNotNull(requireNotNull(notes.getById(id).first()),second?.let{notes.getById(it).first()})
        manager=ReminderManager(RuntimeEnvironment.getApplication(),ReminderRepository(db.reminderDao,bridge),notes,db,bridge);val reminder=original.first().reminders.single();manager.schedule(reminder.id,reminder.date,reminder.noteId,reminder.name,reminder.alarmFingerprint)
        applied=ReminderAlarmState(reminder.id,reminder.noteId,reminder.date,reminder.name,reminder.alarmFingerprint);db.reminderDao.appliedAlarm(applied)
        val repository=object:NoteRepository by notes {override suspend fun patchActivityNotebook(noteId:Long,notebookId:Long?){val w=Write(currentCoroutineContext()[Job]!!,noteId);writes+=w;calls.send(w);try{release.await();notes.patchActivityNotebook(noteId,notebookId);w.finished.complete(null)}catch(t:Throwable){w.finished.complete(t);throw t}}}
        prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true));prefs.set(CloudService.NODUS)
        model=ActivityViewModel(repository,NotebookRepository(db.notebookDao,notes,bridge),prefs,mockk(relaxed=true),manager,mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true))
    }
    @After fun close():Unit=runBlocking {release.complete(Unit);model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();scope.cancel();scope.coroutineContext[Job]!!.join();db.close();if(clockMocked)unmockkStatic(java.time.Instant::class);Dispatchers.resetMain();println("NOTEBOOK_MOVE_PRIVATE_ROOM same=$sameNotebook path=${dir.path}")}
    private fun chooser(members:List<Note> = original,targets:List<Long?> = listOf(null,a,b,target),onMoved:(ActivityViewModel.NoteLifecycleResult)->Unit={moveCallbacks++})=NotebookMoveDialogState(members,targets,if(sameNotebook)1 else null,
        { membership,destination,result,finished->memberships+=membership.map{it.id};command=model.requestNoteNotebookMove(membership,destination,expectedNodus=expectedNodus){results+=it;result(it)};command!!.invokeOnCompletion{finished()} },
        {closed=true},onMoved,{stateChanges++})
    private suspend fun retained(){val actual=requireNotNull(db.nodusDao.outbox("c","prior-op"));assertEquals(frozen.copy(body=null),actual.copy(body=null));assertArrayEquals(frozen.body,actual.body);assertEquals(listOf(applied),db.reminderDao.alarmStates());assertTrue(manager.isReminderSet(applied.id,applied.noteId))}
    private suspend fun actualToolbarSelectionRetry(external:String) {
        val fixed=java.time.Instant.ofEpochSecond(150);mockkStatic(java.time.Instant::class);clockMocked=true;every{java.time.Instant.now()}returns fixed
        if(original.size==1){val id=notes.insertNote(Note(title="toolbar failed row",notebookId=b));original=original+requireNotNull(notes.getById(id).first())}
        val failed=original.last();val changed=localJson.encodeToString(Note.serializer(),failed.copy(notebookId=target,modifiedDate=150)).replace("'","''")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_toolbar_notebook BEFORE INSERT ON nodus_captures WHEN instr(NEW.afterBody,'$changed')>0 AND instr(NEW.beforeBody,'$changed')=0 BEGIN SELECT RAISE(ABORT,'synthetic_toolbar_notebook'); END")
        val activity=org.robolectric.Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        try {
            var revision=0L;var last=emptyList<Long>()
            val adapter=object:org.qosp.notes.ui.common.recycler.ExtendedListAdapter<Note,androidx.recyclerview.widget.RecyclerView.ViewHolder>(object:androidx.recyclerview.widget.DiffUtil.ItemCallback<Note>(){
                override fun areItemsTheSame(oldItem:Note,newItem:Note)=oldItem.id==newItem.id
                override fun areContentsTheSame(oldItem:Note,newItem:Note)=oldItem==newItem
            }){
                override fun getItemId(position:Int)=getItem(position).id
                override fun onCreateViewHolder(parent:android.view.ViewGroup,viewType:Int)=object:androidx.recyclerview.widget.RecyclerView.ViewHolder(android.view.View(parent.context)){}
                override fun onBindViewHolder(holder:androidx.recyclerview.widget.RecyclerView.ViewHolder,position:Int)=Unit
            }
            adapter.enableSelection(activity.get()){ids->if(last!=ids){revision++;last=ids.toList()}}
            original.forEach{adapter.toggleSelectionForItem(it.id)}
            var injected=false
            val onMoved=org.qosp.notes.ui.common.notebookMoveSelectionCallback(revision,{revision},{adapter.selectedItemIds}){id->
                adapter.toggleSelectionForItem(id)
                if(external=="during"&&!injected){injected=true;adapter.toggleSelectionForItem(failed.id);adapter.toggleSelectionForItem(failed.id)}
            }
            val state=chooser(onMoved=onMoved);state.choose(3);state.done();withTimeout(5000){calls.receive()};release.complete(Unit);withTimeout(5000){command!!.join()}
            assertEquals(listOf(original.first().id),results.single().committedIds);assertEquals(setOf(failed.id),results.single().failures.keys)
            assertEquals(listOf(failed.id),adapter.selectedItemIds);assertFalse(closed)
            if(external=="between"){adapter.toggleSelectionForItem(failed.id);adapter.toggleSelectionForItem(failed.id)}
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_toolbar_notebook");state.done();withTimeout(5000){command!!.join()}
            assertTrue(closed);assertEquals(listOf(original.map{it.id},listOf(failed.id)),memberships.toList())
            if(external=="none")assertTrue("The actual toolbar callback must clear its own successful retry after deselecting the committed prefix",adapter.selectedItemIds.isEmpty())
            else assertEquals("External/off-on selection must never be adopted by the dialog callback",listOf(failed.id),adapter.selectedItemIds)
            retained()
        }finally{activity.pause().stop().destroy()}
    }
    @Test fun actualToolbarSelectionClearsCommittedPrefixAndSameDialogRetry():Unit=runBlocking{actualToolbarSelectionRetry("none")}
    @Test fun actualToolbarSelectionDoesNotClearExternalOffOnSelectionOnRetry():Unit=runBlocking{actualToolbarSelectionRetry("between")}
    @Test fun actualToolbarSelectionCannotAdoptReentrantExternalAbaDuringOwnDeselect():Unit=runBlocking{actualToolbarSelectionRetry("during")}
    private suspend fun pausedDeliveryScenario(partial:Boolean) {
        if(partial){
            val fixed=java.time.Instant.ofEpochSecond(150);mockkStatic(java.time.Instant::class);clockMocked=true;every{java.time.Instant.now()}returns fixed
            if(original.size==1){val id=notes.insertNote(Note(title="paused failed row",notebookId=b));original=original+requireNotNull(notes.getById(id).first())}
            val changed=localJson.encodeToString(Note.serializer(),original.last().copy(notebookId=target,modifiedDate=150)).replace("'","''")
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_paused_notebook BEFORE INSERT ON nodus_captures WHEN instr(NEW.afterBody,'$changed')>0 AND instr(NEW.beforeBody,'$changed')=0 BEGIN SELECT RAISE(ABORT,'synthetic_paused_notebook'); END")
        }
        lateinit var registry:androidx.lifecycle.LifecycleRegistry
        val owner=object:androidx.lifecycle.LifecycleOwner{override val lifecycle get()=registry}
        registry=androidx.lifecycle.LifecycleRegistry.createUnsafe(owner);registry.currentState=androidx.lifecycle.Lifecycle.State.RESUMED
        fun resumed()=registry.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        var button=false;var deliveredUi=0;lateinit var state:NotebookMoveDialogState;var waiting:Job?=null
        state=NotebookMoveDialogState(original,listOf(null,a,b,target),if(sameNotebook)1 else null,
            { members,destination,result,finished->
                memberships+=members.map{it.id};val actual=model.requestNoteNotebookMove(members,destination,expectedNodus=true)
                waiting=owner.lifecycleScope.awaitNotebookMove(actual,{true},{results+=it;result(it)},{},finished)
            },{if(resumed())closed=true},{if(resumed())moveCallbacks++},{if(resumed())button=state.canConfirm},canPresent=::resumed,presented={_,_->deliveredUi++})
        state.choose(3);state.done();withTimeout(5000){calls.receive()};assertFalse(button)
        registry.currentState=androidx.lifecycle.Lifecycle.State.STARTED;release.complete(Unit);withTimeout(5000){waiting!!.join()}
        assertEquals(target,notes.getById(original.first().id).first()!!.notebookId);assertFalse(closed);assertEquals(0,moveCallbacks);assertEquals(0,deliveredUi)
        registry.currentState=androidx.lifecycle.Lifecycle.State.RESUMED;state.onResume()
        if(partial){
            assertTrue("Resuming the surviving dialog must restore Done without losing accounting",button)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_paused_notebook");state.done();withTimeout(5000){waiting!!.join()}
            assertEquals(listOf(original.map{it.id},listOf(original.last().id)),memberships.toList());assertTrue(closed)
        }else{
            assertTrue("All-success completion must close on resume without another write",closed);assertEquals(1,memberships.size)
        }
        retained();registry.currentState=androidx.lifecycle.Lifecycle.State.DESTROYED
    }
    @Test fun pausedPartialCompletionRetainsPrefixAndRestoresDoneOnResume():Unit=runBlocking{pausedDeliveryScenario(true)}
    @Test fun pausedSuccessfulCompletionClosesOnResumeWithoutResubmission():Unit=runBlocking{pausedDeliveryScenario(false)}
    @Test fun unchangedInitialChoiceDoesNotRevertNewerRemoteNotebookAndMixedHasNoImplicitChoice():Unit=runBlocking {
        val state=chooser();notes.patchActivityNotebook(original.first().id,b);val current=requireNotNull(notes.getById(original.first().id).first());state.done()
        assertEquals(sameNotebook,closed);assertNull(command);assertTrue(calls.tryReceive().isFailure);assertTrue(results.isEmpty());assertEquals(current,notes.getById(current.id).first());retained()
    }
    @Test fun explicitUnassignedIsNotMissingChoiceAndSelectionIsOnlyStaged():Unit=runBlocking {
        val state=chooser();state.choose(0);assertNull(command);assertFalse(closed);state.done();withTimeout(5000){calls.receive()};release.complete(Unit);withTimeout(5000){command!!.join()}
        assertTrue(closed);original.forEach{assertNull(notes.getById(it.id).first()!!.notebookId)};assertEquals(original.map{it.id},results.single().committedIds);retained()
    }
    @Test fun newerChoiceAndOffOnAbaCannotInheritOldCompletionOrLoseFrozenMembership():Unit=runBlocking {
        val state=chooser();state.choose(3);state.done();withTimeout(5000){calls.receive()};state.choose(2);state.choose(3);release.complete(Unit);withTimeout(5000){command!!.join()}
        assertFalse(closed);assertEquals(0,moveCallbacks);assertEquals(3,state.selectedIndex);assertTrue(state.canConfirm)
        state.done();withTimeout(5000){command!!.join()};assertTrue(closed);assertEquals(listOf(original.map{it.id},original.map{it.id}),memberships.toList());retained()
    }
    @Test fun sameChoicePartialRetryDoesNotReplayAlreadyCommittedRows():Unit=runBlocking {
        val fixed=java.time.Instant.ofEpochSecond(150);mockkStatic(java.time.Instant::class);clockMocked=true;every{java.time.Instant.now()}returns fixed
        if(original.size==1){val second=notes.insertNote(Note(title="failed second",notebookId=b));original=original+requireNotNull(notes.getById(second).first())}
        val second=original.last();val changed=localJson.encodeToString(Note.serializer(),second.copy(notebookId=target,modifiedDate=150)).replace("'","''")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_partial_notebook BEFORE INSERT ON nodus_captures WHEN instr(NEW.afterBody,'$changed')>0 AND instr(NEW.beforeBody,'$changed')=0 BEGIN SELECT RAISE(ABORT,'synthetic_partial_notebook'); END")
        val state=chooser();state.choose(3);state.done();withTimeout(5000){calls.receive()};release.complete(Unit);withTimeout(5000){command!!.join()}
        val result=results.single();assertEquals(listOf(original.first().id),result.committedIds);assertEquals(setOf(second.id),result.failures.keys);assertFalse(closed);assertEquals(second,notes.getById(second.id).first())
        val resources=RuntimeEnvironment.getApplication().resources;assertEquals(resources.getQuantityString(org.qosp.notes.R.plurals.nodus_notes_moved_notebook,1,1)+" "+resources.getQuantityString(org.qosp.notes.R.plurals.nodus_lifecycle_notes_kept,1,1),org.qosp.notes.ui.common.noteNotebookMoveResultMessage(resources,result,2))
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_partial_notebook");state.done();withTimeout(5000){command!!.join()};assertTrue(closed);assertEquals(listOf(original.map{it.id},listOf(second.id)),memberships.toList());retained()
    }
    @Test fun deletedFrozenTargetFailsWithoutRetargetingAndKeepsChoice():Unit=runBlocking {
        val state=chooser();state.choose(3);state.done();withTimeout(5000){calls.receive()};db.notebookDao.delete(Notebook("chosen",target));release.complete(Unit);withTimeout(5000){command!!.join()}
        assertFalse(closed);assertEquals(3,state.selectedIndex);assertEquals(0,moveCallbacks);val result=results.single();assertTrue(result.committedIds.isEmpty());assertTrue(result.failures.values.all{it is android.database.sqlite.SQLiteException});original.forEach{assertEquals(it,notes.getById(it.id).first())};retained()
        val resources=RuntimeEnvironment.getApplication().resources;assertEquals(resources.getQuantityString(org.qosp.notes.R.plurals.nodus_notebook_move_failed,original.size),org.qosp.notes.ui.common.noteNotebookMoveResultMessage(resources,result,original.size))
    }
    @Test fun modeFlipAndCancellationCannotCloseOrClearChooser():Unit=runBlocking {
        val state=chooser();state.choose(3);state.done();val write=withTimeout(5000){calls.receive()};command!!.cancelAndJoin();assertTrue(write.finished.await() is CancellationException);assertFalse(closed);assertEquals(0,moveCallbacks);assertTrue(results.isEmpty());assertTrue(state.canConfirm)
        prefs.set(CloudService.NEXTCLOUD);selected=false;state.done();withTimeout(5000){command!!.join()};assertFalse(closed);assertTrue(results.single().committedIds.isEmpty());assertTrue(results.single().failures.values.all{it.message=="nodus_storage_selection_changed"});original.forEach{assertEquals(it,notes.getById(it.id).first())};retained()
    }
    @Test fun legacyOrderedPrefixIsNotReplayedOnSameChoiceRetry():Unit=runBlocking {
        if(original.size==1){val second=notes.insertNote(Note(title="legacy second",notebookId=b));original=original+requireNotNull(notes.getById(second).first())}
        val failed=original.last();prefs.set(CloudService.NEXTCLOUD);selected=false;expectedNodus=false
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_legacy_notebook BEFORE UPDATE ON notes WHEN NEW.id=${failed.id} BEGIN SELECT RAISE(ABORT,'synthetic_legacy_notebook'); END")
        val state=chooser();state.choose(3);state.done();withTimeout(5000){command!!.join()};assertFalse(closed);assertEquals(listOf(original.first().id),results.single().committedIds);assertSame(results.single().failures[failed.id],results.single().failures.values.first());assertEquals(failed,notes.getById(failed.id).first())
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_legacy_notebook");state.done();withTimeout(5000){command!!.join()};assertTrue(closed);assertEquals(listOf(original.map{it.id},listOf(failed.id)),memberships.toList());retained()
    }
    @Test fun targetAndMembershipListsAreFrozenRatherThanRefreshedOnDone():Unit=runBlocking {
        val targets=mutableListOf<Long?>(null,a,b,target);val members=original.toMutableList();val state=chooser(members,targets);state.choose(3);targets[3]=b;members.clear();state.done();withTimeout(5000){calls.receive()};release.complete(Unit);withTimeout(5000){command!!.join()}
        assertEquals(original.map{it.id},memberships.single());original.forEach{assertEquals(target,notes.getById(it.id).first()!!.notebookId)};retained()
    }
    @Test fun actualChooserSubmissionCannotCloseBeforeOwnedLocalMoveCommits():Unit=runBlocking {
        val state=chooser();state.choose(3);state.done();val write=withTimeout(5000){calls.receive()};val early=closed
        assertEquals(original.first(),notes.getById(original.first().id).first());release.complete(Unit);withTimeout(5000){command!!.join();write.owner.join()};assertNull(write.finished.await());retained()
        original.forEach{before->val after=requireNotNull(notes.getById(before.id).first());assertEquals(before.copy(notebookId=target,modifiedDate=after.modifiedDate),after)}
        assertFalse("Actual chooser must keep choice/dialog until LOCAL completion",early);assertTrue(closed);assertEquals(original.map{it.id},results.single().committedIds)
    }
    @Test fun actualChooserCaptureFailureKeepsChoiceDialogAndOriginalData() {
        var escaped:android.database.sqlite.SQLiteException?=null;var originalError:Throwable?=null;var checked=false
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_notebook_move BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_notebook_move'); END")
            val state=chooser();state.choose(3);state.done();val write=withTimeout(5000){calls.receive()};release.complete(Unit)
            originalError=withTimeout(5000){write.finished.await()};withTimeout(5000){command!!.join();write.owner.join()};assertTrue(originalError is android.database.sqlite.SQLiteException);assertTrue(originalError!!.message!!.contains("synthetic_notebook_move"));original.forEach{assertEquals(it,notes.getById(it.id).first())};retained();assertEquals(3,state.selectedIndex);checked=true
        }}}catch(t:android.database.sqlite.SQLiteException){escaped=t}
        println("NOTEBOOK_CAPTURE_FAILURE same=$sameNotebook rollback=$checked original_uncaught=${escaped?.javaClass?.simpleName} closed=$closed")
        assertTrue(checked);assertFalse("Rollback cannot close the actual chooser or clear its affected selection",closed);assertEquals(0,moveCallbacks);assertNull(escaped);assertSame(originalError,results.single().failures[original.first().id]);assertTrue(results.single().committedIds.isEmpty())
    }
}
