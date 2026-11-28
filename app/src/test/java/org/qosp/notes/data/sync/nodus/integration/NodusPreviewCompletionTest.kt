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
import org.qosp.notes.data.dao.NoteDao
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.Reminder
import org.qosp.notes.data.model.ReminderAlarmState
import org.qosp.notes.data.repo.*
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.data.sync.nodus.engine.NodusDraft
import org.qosp.notes.ui.reminders.ReminderManager
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.*
import org.qosp.notes.ui.ActivityViewModel
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue

/** Source-traced selected/context dispatch with the real adapter, owned patch and Room; not native toolbar/touch. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusPreviewCompletionTest(private val compact:Boolean) {
    companion object {@JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name="compact={0}") fun cases()=listOf(arrayOf<Any>(true),arrayOf<Any>(false))}
    private lateinit var dir:File;private lateinit var db:AppDatabase;private lateinit var scope:CoroutineScope
    private lateinit var notes:NoteRepositoryImpl;private lateinit var repository:NoteRepository;private lateinit var model:ActivityViewModel
    private lateinit var prefs:PreferenceRepository;private lateinit var initial:Note
    private lateinit var activity:org.robolectric.android.controller.ActivityController<androidx.activity.ComponentActivity>
    private lateinit var adapter:org.qosp.notes.ui.common.recycler.ExtendedListAdapter<Note,androidx.recyclerview.widget.RecyclerView.ViewHolder>
    private var selected=true;private var revision=0L;private var last=emptyList<Long>();private var individualGates=false
    private lateinit var manager:ReminderManager;private lateinit var applied:ReminderAlarmState;private lateinit var frozen:NodusOutbox
    private val backend=mockk<BackendProvider>(relaxed=true)
    private val remote=mockk<org.qosp.notes.data.sync.core.ProcessRemoteActions>(relaxed=true)
    private val legacyWrites=ConcurrentLinkedQueue<Note>();private val legacyAssertions=ConcurrentLinkedQueue<Boolean?>()
    private var heldLegacyId:Long?=null;private val legacyArrived=CompletableDeferred<Unit>();private val legacyRelease=CompletableDeferred<Unit>()
    private val release=CompletableDeferred<Unit>();private val calls=Channel<Write>(Channel.UNLIMITED)
    private val writes=java.util.concurrent.CopyOnWriteArrayList<Write>();private val results=ConcurrentLinkedQueue<ActivityViewModel.NoteLifecycleResult>()
    private val failAfterSql=mutableSetOf<Long>();private val actualSql=ConcurrentLinkedQueue<Long>()
    private lateinit var integration:NodusIntegrationState;private lateinit var captures:List<NodusLocalCapture>
    private class Write(val owner:Job,val id:Long,val desired:Boolean){val finished=CompletableDeferred<Throwable?>();val permit=CompletableDeferred<Unit>()}
    @Before fun setup():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());dir=Files.createTempDirectory("nodus-preview-completion-room").toFile()
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(dir,"notes.db").path).allowMainThreadQueries().build();scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val cfg=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device");val bridge=NodusAppBridge(db,{selected}){cfg}
        db.nodusDao.createConnection(NodusConnection("c",cfg.origin.toString(),"owner","device","epoch",realmId="synthetic-realm"));bridge.activate("c")
        val dao=object:NoteDao by db.noteDao {
            override suspend fun patchActivityCompactPreview(noteId:Long,compact:Boolean):Int {
                val count=db.noteDao.patchActivityCompactPreview(noteId,compact);actualSql+=noteId
                if(noteId in failAfterSql){assertEquals(compact,db.noteDao.getById(noteId).first()!!.isCompactPreview);throw android.database.sqlite.SQLiteException("synthetic_after_preview_sql")}
                return count
            }
        }
        notes=NoteRepositoryImpl(dao,db.idMappingDao,db.reminderDao,backend.also{every{it.isSyncing}returns false},mockk(relaxed=true),remote,SyncScope(scope),mockk(relaxed=true),bridge)
        val id=notes.insertNote(Note(title="\uFEFFpreview title  ",content="\uFEFFraw source\r\n\u0000  ",isCompactPreview=!compact,creationDate=100,modifiedDate=200));db.nodusDao.existingRootFixture(id,"preview-map","preview-wire","preview-key")
        ReminderRepository(db.reminderDao,bridge).insert(Reminder("unchanged intent",id,java.time.Instant.now().epochSecond+3600))
        val root=requireNotNull(db.nodusDao.mappingByLocalRow("c",NodusResourceType.NOTE,id));val body=NodusJson.encode(V2EditNote.serializer(),V2EditNote("device","prior-request","1",text=WireField.Present("\uFEFFfrozen preview"))).toByteArray()
        db.nodusDao.recordLocalChange("c",root.mappingId,0,"prior-intent",NodusJson.encode(NodusDraft.serializer(),NodusDraft("PATCH","/api/v2/notes/${root.wireId}",body,"device","prior-request","epoch",null)).toByteArray());db.nodusDao.prepare(NodusOutbox("c","prior-op","prior-intent",root.mappingId,1,"v2","PATCH","/api/v2/notes/${root.wireId}","application/json",body,null,null,null,"device","prior-request","epoch",NodusOutboxState.PREPARED));db.nodusDao.markAttempt("c","prior-op");db.nodusDao.recordOutcome(NodusEvidence("c","unknown","prior-op","epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"manual:synthetic_unknown"));frozen=requireNotNull(db.nodusDao.outbox("c","prior-op"))
        initial=requireNotNull(notes.getById(id).first());manager=ReminderManager(RuntimeEnvironment.getApplication(),ReminderRepository(db.reminderDao,bridge),notes,db,bridge);val reminder=initial.reminders.single();manager.schedule(reminder.id,reminder.date,reminder.noteId,reminder.name,reminder.alarmFingerprint);applied=ReminderAlarmState(reminder.id,reminder.noteId,reminder.date,reminder.name,reminder.alarmFingerprint);db.reminderDao.appliedAlarm(applied)
        snapshotDeviceOnly()
        repository=object:NoteRepository by notes {
            override suspend fun patchActivityCompactPreview(noteId:Long,compact:Boolean){val w=Write(currentCoroutineContext()[Job]!!,noteId,compact);writes+=w;calls.send(w);try{if(individualGates)w.permit.await()else release.await();notes.patchActivityCompactPreview(noteId,compact);w.finished.complete(null)}catch(t:Throwable){w.finished.complete(t);throw t}}
            override suspend fun updateNotes(vararg notes:Note,sync:Boolean,expectedStorage:Boolean?){legacyWrites.addAll(notes);legacyAssertions+=expectedStorage;if(notes.any{it.id==heldLegacyId}){legacyArrived.complete(Unit);legacyRelease.await()};this@NodusPreviewCompletionTest.notes.updateNotes(*notes,sync=sync,expectedStorage=expectedStorage)}
        }
        prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true));prefs.set(CloudService.NODUS)
        model=ActivityViewModel(repository,NotebookRepository(db.notebookDao,notes,bridge),prefs,mockk(relaxed=true),manager,mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true))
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
    @After fun close():Unit=runBlocking {release.complete(Unit);legacyRelease.complete(Unit);writes.forEach{it.permit.complete(Unit)};model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();scope.cancel();scope.coroutineContext[Job]!!.join();db.close();activity.pause().stop().destroy();Dispatchers.resetMain();println("PREVIEW_COMPLETION_PRIVATE_ROOM compact=$compact path=${dir.path}")}
    private suspend fun snapshotDeviceOnly(){integration=requireNotNull(db.nodusDao.integration());captures=db.nodusDao.allCaptures()}
    private suspend fun deviceOnly(){
        assertEquals(integration,db.nodusDao.integration());assertEquals(captures,db.nodusDao.allCaptures());assertEquals(listOf(applied),db.reminderDao.alarmStates());assertTrue(manager.isReminderSet(applied.id,applied.noteId))
        val actual=requireNotNull(db.nodusDao.outbox("c","prior-op"));assertEquals(frozen.copy(body=null),actual.copy(body=null));assertArrayEquals(frozen.body,actual.body)
    }
    private fun selectedSubmit():Job {
        val submitted=revision
        return model.requestNotePreview(listOf(initial),compact){result->
            results+=result
            org.qosp.notes.ui.common.lifecycleSelectionToClear(submitted,revision,adapter.selectedItemIds,result.committedIds).forEach{adapter.toggleSelectionForItem(it)}
        }
    }
    private fun contextSubmit():Job=model.requestNotePreview(listOf(initial),compact){results+=it}
    @Test fun selectionRemainsUntilActualOwnedPreviewCommit():Unit=runBlocking {
        val job=selectedSubmit();val write=withTimeout(5000){calls.receive()};val early=adapter.selectedItemIds.isEmpty()
        assertEquals(initial,notes.getById(initial.id).first());release.complete(Unit);withTimeout(5000){job.join();write.owner.join()};assertNull(write.finished.await())
        assertEquals(initial.copy(isCompactPreview=compact),notes.getById(initial.id).first());deviceOnly()
        assertFalse("Actual selection must remain while owned preview SQL is held",early);assertTrue(adapter.selectedItemIds.isEmpty());assertEquals(listOf(initial.id),results.single().committedIds)
    }
    @Test fun postSqlRollbackRetainsActualSelectionAndReturnsHonestFailure() {
        var escaped:android.database.sqlite.SQLiteException?=null;var error:Throwable?=null;var checked=false
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            failAfterSql+=initial.id;val job=selectedSubmit();val write=withTimeout(5000){calls.receive()};release.complete(Unit);error=withTimeout(5000){write.finished.await()};withTimeout(5000){job.join();write.owner.join()}
            assertTrue(error is android.database.sqlite.SQLiteException);assertEquals("synthetic_after_preview_sql",error!!.message);assertEquals(listOf(initial.id),actualSql.toList());assertEquals(initial,notes.getById(initial.id).first());deviceOnly();checked=true
        }}}catch(t:android.database.sqlite.SQLiteException){escaped=t}
        println("PREVIEW_ROLLBACK compact=$compact sql=$checked uncaught=${escaped?.javaClass?.simpleName} selected=${adapter.selectedItemIds}")
        assertTrue(checked);assertEquals(listOf(initial.id),adapter.selectedItemIds);assertNull(escaped);assertSame(error,results.single().failures[initial.id]);assertTrue(results.single().committedIds.isEmpty())
    }
    @Test fun contextProviderFlipKeepsCurrentFieldsAndReportsFailureInsteadOfEscaping() {
        var escaped:IllegalStateException?=null;var error:Throwable?=null;var checked=false
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            val job=contextSubmit();val write=withTimeout(5000){calls.receive()};prefs.set(CloudService.NEXTCLOUD);selected=false;release.complete(Unit);error=withTimeout(5000){write.finished.await()};withTimeout(5000){job.join();write.owner.join()}
            assertEquals("nodus_storage_selection_changed",error?.message);assertTrue(actualSql.isEmpty());assertEquals(initial,notes.getById(initial.id).first());deviceOnly();checked=true
        }}}catch(t:IllegalStateException){escaped=t}
        println("PREVIEW_CONTEXT_FAILURE compact=$compact checked=$checked uncaught=${escaped?.javaClass?.simpleName}")
        assertTrue(checked);assertNull("Context preview failure must be an honest local result, not an uncaught launch",escaped);assertSame(error,results.single().failures[initial.id]);assertTrue(results.single().committedIds.isEmpty())
    }
    @Test fun freshOwnedFieldsAndFrozenUnknownSurviveWithoutSharedOrAlarmWork():Unit=runBlocking {
        val action=model.requestNotePreview(listOf(initial),compact);val held=withTimeout(5000){calls.receive()};assertEquals(compact,held.desired)
        notes.patchEditorText(initial.id,"\uFEFFnewer title","\uFEFFnewer body\r\n\u0000  ");notes.patchActivityPin(initial.id,true);val current=requireNotNull(notes.getById(initial.id).first());snapshotDeviceOnly()
        release.complete(Unit);val result=withTimeout(5000){action.await()};assertEquals(listOf(initial.id),result.committedIds);assertEquals(current.copy(isCompactPreview=compact),notes.getById(initial.id).first());assertTrue(result.reminderFailures.isEmpty());deviceOnly();verify{remote wasNot Called}
    }
    @Test fun nodusPartialCommitClearsOnlyActualStillOwnedRowsAndFormatsLocalCounts():Unit=runBlocking {
        val second=notes.insertNote(Note(title="failed",isCompactPreview=!compact,modifiedDate=333));val third=notes.insertNote(Note(title="last",isCompactPreview=!compact,modifiedDate=444));val middle=requireNotNull(notes.getById(second).first());val lastRow=requireNotNull(notes.getById(third).first());adapter.toggleSelectionForItem(second);adapter.toggleSelectionForItem(third);failAfterSql+=second;snapshotDeviceOnly()
        val submitted=revision;val action=model.requestNotePreview(listOf(initial,middle,lastRow),compact){result->results+=result;org.qosp.notes.ui.common.lifecycleSelectionToClear(submitted,revision,adapter.selectedItemIds,result.committedIds).forEach{adapter.toggleSelectionForItem(it)}}
        withTimeout(5000){calls.receive()};release.complete(Unit);val result=withTimeout(5000){action.await()};assertEquals(listOf(initial.id,third),result.committedIds);assertEquals(setOf(second),result.failures.keys);assertEquals("synthetic_after_preview_sql",result.failures[second]?.message);assertEquals(listOf(second),adapter.selectedItemIds);assertEquals(middle,notes.getById(second).first());assertEquals(lastRow.copy(isCompactPreview=compact),notes.getById(third).first());deviceOnly()
        val resources=RuntimeEnvironment.getApplication().resources;assertEquals(resources.getQuantityString(if(compact)org.qosp.notes.R.plurals.nodus_notes_compact_preview else org.qosp.notes.R.plurals.nodus_notes_full_preview,2,2)+" "+resources.getQuantityString(org.qosp.notes.R.plurals.nodus_lifecycle_notes_kept,1,1),org.qosp.notes.ui.common.notePreviewResultMessage(resources,result,compact,3))
    }
    @Test fun cancellationBeforeSqlKeepsSelectionAndNeverReportsSuccess():Unit=runBlocking {
        val action=selectedSubmit();val held=withTimeout(5000){calls.receive()};action.cancelAndJoin();assertTrue(held.finished.await() is CancellationException);assertTrue(results.isEmpty());assertEquals(listOf(initial.id),adapter.selectedItemIds);assertEquals(initial,notes.getById(initial.id).first());assertTrue(actualSql.isEmpty());deviceOnly()
    }
    @Test fun cancellationAfterCommittedPrefixDoesNotReplayOrRunLaterRows():Unit=runBlocking {
        individualGates=true;val second=notes.insertNote(Note(title="waiting",isCompactPreview=!compact,modifiedDate=333));val third=notes.insertNote(Note(title="not run",isCompactPreview=!compact,modifiedDate=444));val middle=requireNotNull(notes.getById(second).first());val lastRow=requireNotNull(notes.getById(third).first());snapshotDeviceOnly()
        val action=model.requestNotePreview(listOf(initial,middle,lastRow),compact){results+=it};withTimeout(5000){calls.receive()}.permit.complete(Unit);val held=withTimeout(5000){calls.receive()};action.cancelAndJoin();assertTrue(held.finished.await() is CancellationException);assertTrue(calls.tryReceive().isFailure);assertTrue(results.isEmpty());assertEquals(listOf(initial.id),actualSql.toList());assertEquals(initial.copy(isCompactPreview=compact),notes.getById(initial.id).first());assertEquals(middle,notes.getById(second).first());assertEquals(lastRow,notes.getById(third).first());deviceOnly()
    }
    @Test fun offOnSelectionAbaCannotBeClearedByEarlierPreviewResult():Unit=runBlocking {
        val action=selectedSubmit();withTimeout(5000){calls.receive()};adapter.toggleSelectionForItem(initial.id);adapter.toggleSelectionForItem(initial.id);release.complete(Unit);withTimeout(5000){action.join()};assertEquals(listOf(initial.id),adapter.selectedItemIds);assertEquals(initial.copy(isCompactPreview=compact),notes.getById(initial.id).first());deviceOnly()
    }
    @Test fun newerSelectedRowsCannotBeClearedByEarlierPreviewResult():Unit=runBlocking {
        val second=notes.insertNote(Note(title="new selection",isCompactPreview=!compact));val row=requireNotNull(notes.getById(second).first());snapshotDeviceOnly();val action=selectedSubmit();withTimeout(5000){calls.receive()};adapter.toggleSelectionForItem(second);release.complete(Unit);withTimeout(5000){action.join()};assertEquals(listOf(initial.id,second),adapter.selectedItemIds);assertEquals(row,notes.getById(second).first());deviceOnly()
    }
    @Test fun legacyUpfrontSnapshotsForwardCommittedPrefixAndStopWithoutDateChanges():Unit=runBlocking {
        val ids=(1..3).map{notes.insertNote(Note(title="legacy $it",content="plain $it",isCompactPreview=!compact,modifiedDate=300+it.toLong()))};val rows=ids.map{requireNotNull(notes.getById(it).first())};prefs.set(CloudService.NEXTCLOUD);selected=false;every{backend.isSyncing}returns true;snapshotDeviceOnly()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_legacy_preview BEFORE UPDATE ON notes WHEN NEW.id=${ids[1]} BEGIN SELECT RAISE(ABORT,'synthetic_legacy_preview'); END")
        val result=withTimeout(5000){model.requestNotePreview(rows,compact,expectedNodus=false).await()};assertFalse(result.nodus);assertEquals(listOf(ids[0]),result.committedIds);assertEquals(setOf(ids[1],ids[2]),result.failures.keys);assertTrue(result.failures[ids[1]] is android.database.sqlite.SQLiteException);assertSame(result.failures[ids[1]],result.failures[ids[2]]);assertEquals(rows.take(2).map{it.copy(isCompactPreview=compact)},legacyWrites.toList());assertEquals(listOf(false,false),legacyAssertions.toList());assertEquals(rows[0].copy(isCompactPreview=compact),notes.getById(ids[0]).first());assertEquals(rows[1],notes.getById(ids[1]).first());assertEquals(rows[2],notes.getById(ids[2]).first());assertTrue(calls.tryReceive().isFailure);deviceOnly()
        verify(exactly=1){remote(ids[0],org.qosp.notes.data.sync.core.RemoteOperation.Update(rows[0].copy(isCompactPreview=compact)))};verify(exactly=0){remote(ids[1],any())};verify(exactly=0){remote(ids[2],any())}
    }
    @Test fun legacyIntentAndSnapshotsStayFrozenAcrossInterveningCallerAndRoomChanges():Unit=runBlocking {
        val ids=(1..2).map{notes.insertNote(Note(title="observed $it",content="source $it",isCompactPreview=!compact,modifiedDate=500+it.toLong()))};val rows=ids.map{requireNotNull(notes.getById(it).first())};val submitted=rows.toMutableList();prefs.set(CloudService.NEXTCLOUD);selected=false;heldLegacyId=ids[0];snapshotDeviceOnly()
        val action=model.requestNotePreview(submitted,compact,expectedNodus=false);withTimeout(5000){legacyArrived.await()};submitted[1]=rows[1].copy(title="later caller intent",isCompactPreview=compact,modifiedDate=999)
        db.noteDao.update(rows[1].copy(title="intervening Room title",content="different current body",modifiedDate=888).toEntity());assertEquals("intervening Room title",notes.getById(ids[1]).first()!!.title);legacyRelease.complete(Unit)
        val result=withTimeout(5000){action.await()};assertEquals(ids,result.committedIds);assertTrue(result.failures.isEmpty());assertEquals(rows.map{it.copy(isCompactPreview=compact)},legacyWrites.toList());assertEquals(rows[1].copy(isCompactPreview=compact),notes.getById(ids[1]).first());assertEquals(listOf(false,false),legacyAssertions.toList());deviceOnly()
    }
    @Test fun expectedLegacyCannotFallThroughToSelectedNodus():Unit=runBlocking {
        val result=withTimeout(5000){model.requestNotePreview(listOf(initial),compact,expectedNodus=false).await()};assertTrue(result.committedIds.isEmpty());assertEquals("nodus_storage_selection_changed",result.failures[initial.id]?.message);assertTrue(legacyWrites.isEmpty());assertTrue(calls.tryReceive().isFailure);assertEquals(initial,notes.getById(initial.id).first());deviceOnly()
    }
    @Test fun alreadyDesiredPreviewIsSuccessfulLocalNoopWithoutSharedDateWork():Unit=runBlocking {
        notes.patchActivityCompactPreview(initial.id,compact);val current=requireNotNull(notes.getById(initial.id).first());snapshotDeviceOnly();val action=model.requestNotePreview(listOf(initial),compact);withTimeout(5000){calls.receive()};release.complete(Unit);val result=withTimeout(5000){action.await()};assertEquals(listOf(initial.id),result.committedIds);assertTrue(result.failures.isEmpty());assertEquals(current,notes.getById(initial.id).first());deviceOnly()
    }
    @Test fun replacedViewOwnerOrSameDestinationEntryCannotReceiveContextCompletion():Unit=runBlocking {
        val view=android.view.View(RuntimeEnvironment.getApplication());val owner=mockk<androidx.lifecycle.LifecycleOwner>();val entry=mockk<androidx.navigation.NavBackStackEntry>();val other=mockk<androidx.navigation.NavBackStackEntry>();every{entry.destination.id}returns org.qosp.notes.R.id.fragment_editor;every{other.destination.id}returns org.qosp.notes.R.id.fragment_editor
        var currentView:android.view.View?=view;var currentOwner:androidx.lifecycle.LifecycleOwner?=owner;var currentEntry:androidx.navigation.NavBackStackEntry?=entry
        fun valid()=org.qosp.notes.ui.common.isNoteLifecycleOriginCurrent(view,owner,entry,currentView,currentOwner,currentEntry)
        var presented=0;val action=model.requestNotePreview(listOf(initial),compact){if(valid())presented++};withTimeout(5000){calls.receive()};currentView=android.view.View(RuntimeEnvironment.getApplication());assertFalse(valid());currentView=view;currentOwner=mockk();assertFalse(valid());currentOwner=owner;currentEntry=other;assertFalse(valid());release.complete(Unit);withTimeout(5000){action.await()};assertEquals(0,presented);assertEquals(initial.copy(isCompactPreview=compact),notes.getById(initial.id).first());deviceOnly()
    }
    @Test fun failureCopyIsLocalAndNeverPrintsInternalGuard():Unit=runBlocking {
        val result=ActivityViewModel.NoteLifecycleResult(emptyList(),mapOf(initial.id to IllegalStateException("nodus_storage_selection_changed")),emptyMap());val resources=RuntimeEnvironment.getApplication().resources;val message=org.qosp.notes.ui.common.notePreviewResultMessage(resources,result,compact,1);assertEquals(resources.getQuantityString(if(compact)org.qosp.notes.R.plurals.nodus_compact_preview_failed else org.qosp.notes.R.plurals.nodus_full_preview_failed,1),message);assertFalse(message.contains("nodus_storage"));assertTrue(message.contains("on this device"));deviceOnly()
    }
}
