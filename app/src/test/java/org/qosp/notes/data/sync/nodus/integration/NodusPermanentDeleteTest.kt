package org.qosp.notes.data.sync.nodus.integration

import androidx.room.Room
import androidx.lifecycle.viewModelScope
import io.mockk.verify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.*
import org.qosp.notes.data.model.Reminder
import org.qosp.notes.data.repo.*
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.NodusDraft
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.PreferenceRepository
import org.qosp.notes.ui.ActivityViewModel
import org.qosp.notes.ui.reminders.ReminderManager
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/** Actual Room/capture/current-target proof. Synthetic state only; no HTTP or real deletion. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusPermanentDeleteTest {
    private lateinit var db:AppDatabase
    private lateinit var dir:File
    private lateinit var background:CoroutineScope
    private lateinit var bridge:NodusAppBridge
    private lateinit var notes:NoteRepositoryImpl
    private lateinit var observed:Note
    private lateinit var frozen:NodusOutbox
    private var selected=true
    private var configuration:NodusConfiguration?=null
    private val activities=mutableListOf<ActivityViewModel>()
    private var gate:CompletableDeferred<Unit>?=null
    private var entered=CompletableDeferred<Unit>()
    private var pending:Deferred<Result<Unit>>?=null
    @Before fun setup():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        dir=Files.createTempDirectory("nodus-permanent-delete-room").toFile()
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(dir,"notes.db").path).allowMainThreadQueries().build()
        background=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        configuration=config
        bridge=NodusAppBridge(db,{
            val hold=gate
            if(hold!=null){gate=null;entered.complete(Unit);hold.await()}
            selected
        }){configuration}
        db.nodusDao.createConnection(NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="synthetic-realm"));bridge.activate("c")
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing}returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true),bridge)
        val id=notes.insertNote(Note(title="\uFEFFconfirmation title  ",content="\uFEFForiginal body\r\n\u0000  ",isDeleted=true,deletionDate=150,creationDate=100,modifiedDate=200,
            attachments=listOf(Attachment(Attachment.Type.GENERIC,"content://synthetic/retained","original description","retained.bin"))))
        ReminderRepository(db.reminderDao,bridge).insert(Reminder("retained intent",id,java.time.Instant.now().epochSecond+3600))
        val root=db.nodusDao.existingRootFixture(id,"purge-map","purge-wire","purge-key")
        val body=NodusJson.encode(V2EditNote.serializer(),V2EditNote("device","prior-request","1",text=WireField.Present("\uFEFForiginal frozen body"))).toByteArray()
        db.nodusDao.recordLocalChange("c",root.mappingId,0,"prior-intent",NodusJson.encode(NodusDraft.serializer(),NodusDraft("PATCH","/api/v2/notes/${root.wireId}",body,"device","prior-request","epoch",null)).toByteArray())
        db.nodusDao.prepare(NodusOutbox("c","prior-op","prior-intent",root.mappingId,1,"v2","PATCH","/api/v2/notes/${root.wireId}","application/json",body,null,null,null,"device","prior-request","epoch",NodusOutboxState.PREPARED))
        db.nodusDao.markAttempt("c","prior-op");db.nodusDao.recordOutcome(NodusEvidence("c","prior-unknown","prior-op","epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"manual:synthetic_unknown"))
        frozen=requireNotNull(db.nodusDao.outbox("c","prior-op"));observed=requireNotNull(notes.getById(id).first())
    }
    @After fun close():Unit=runBlocking {
        gate?.complete(Unit);pending?.cancelAndJoin();activities.forEach{it.viewModelScope.coroutineContext[Job]!!.cancelAndJoin()};background.cancel();background.coroutineContext[Job]!!.join();db.close();Dispatchers.resetMain()
        println("PERMANENT_DELETE_PRIVATE_ROOM path=${dir.path}")
    }
    private suspend fun activity(manager:ReminderManager=mockk(relaxed=true),repository:NoteRepository=notes):ActivityViewModel {
        val prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true));prefs.set(CloudService.NODUS)
        return ActivityViewModel(repository,NotebookRepository(db.notebookDao,notes,bridge),prefs,mockk(relaxed=true),manager,mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true)).also{activities+=it}
    }
    private suspend fun retainUnknown(){val actual=requireNotNull(db.nodusDao.outbox("c","prior-op"));assertEquals(frozen.copy(body=null),actual.copy(body=null));assertArrayEquals(frozen.body,actual.body)}
    @Test fun confirmationFreezesBinMembershipInsteadOfDeletingNewlyTrashedNotes():Unit=runBlocking {
        val model=activity();val request=model.preparePermanentDelete();assertEquals(1,request.count)
        val newId=notes.insertNote(Note(title="newly trashed after dialog",content="\uFEFFnew body",isDeleted=true,deletionDate=151,creationDate=101))
        val newer=requireNotNull(notes.getById(newId).first())
        val result=withTimeout(5000){model.permanentlyDeleteConfirmed(request).await()}
        assertEquals(1,result.deleted);assertEquals(0,result.kept);assertNull(notes.getById(observed.id).first());assertEquals(newer,notes.getById(newId).first());retainUnknown()
    }
    @Test fun changedGraphAndReminderUnderOpenConfirmationIsKept():Unit=runBlocking {
        val manager=mockk<ReminderManager>(relaxed=true);val model=activity(manager);val request=model.preparePermanentDelete(listOf(observed))
        notes.patchEditorText(observed.id,content="\uFEFFnew confirmed-later body\r\n\u0000  ")
        ReminderRepository(db.reminderDao,bridge).insert(Reminder("new intent",observed.id,java.time.Instant.now().epochSecond+7200))
        val current=requireNotNull(notes.getById(observed.id).first());val captures=db.nodusDao.captures("c")
        val result=withTimeout(5000){model.permanentlyDeleteConfirmed(request).await()}
        assertEquals(0,result.deleted);assertEquals(1,result.kept);assertEquals(current,notes.getById(observed.id).first());assertEquals(captures,db.nodusDao.captures("c"));retainUnknown()
        verify(exactly=0){manager.cancel(any(),any(),any())}
    }
    @Test fun replacedRootWithIdenticalVisibleGraphCannotInheritConfirmation():Unit=runBlocking {
        val model=activity();val request=model.preparePermanentDelete(listOf(observed));val roots=db.nodusDao.noteMappings(observed.id)
        roots.forEach{db.nodusDao.releaseLocalRow(it.connectionId,it.mappingId,observed.id)}
        db.nodusDao.addMappings("c",listOf(NodusMapping("c","replacement-map",NodusResourceType.NOTE,"","replacement-wire","enrollment:replacement",observed.id)))
        val captures=db.nodusDao.captures("c");val result=withTimeout(5000){model.permanentlyDeleteConfirmed(request).await()}
        assertEquals(0,result.deleted);assertEquals(1,result.kept);assertEquals(observed,notes.getById(observed.id).first());assertEquals(captures,db.nodusDao.captures("c"));retainUnknown()
    }
    @Test fun providerFlipCannotRerouteConfirmedNodusDeleteThroughLegacyWriter():Unit=runBlocking {
        val model=activity();val request=model.preparePermanentDelete(listOf(observed));selected=false
        val captures=db.nodusDao.captures("c");val result=withTimeout(5000){model.permanentlyDeleteConfirmed(request).await()}
        assertEquals(0,result.deleted);assertEquals(1,result.kept);assertEquals(observed,notes.getById(observed.id).first());assertEquals(captures,db.nodusDao.captures("c"));retainUnknown()
    }
    @Test fun credentialScopeChangeCannotReuseConfirmation():Unit=runBlocking {
        val model=activity();val request=model.preparePermanentDelete(listOf(observed));configuration=NodusConfiguration(configuration!!.origin,"synthetic","next-epoch","device")
        val captures=db.nodusDao.captures("c");val result=withTimeout(5000){model.permanentlyDeleteConfirmed(request).await()}
        assertEquals(0,result.deleted);assertEquals(1,result.kept);assertEquals(observed,notes.getById(observed.id).first());assertEquals(captures,db.nodusDao.captures("c"));retainUnknown()
    }
    @Test fun bulkConfirmationKeepsChangedRowButDeletesUnchangedRow():Unit=runBlocking {
        val other=notes.insertNote(Note(title="unchanged second row",isDeleted=true,deletionDate=152,isLocalOnly=true))
        val model=activity();val request=model.preparePermanentDelete();assertEquals(2,request.count)
        notes.patchEditorText(observed.id,title="\uFEFFnew title under dialog")
        val current=requireNotNull(notes.getById(observed.id).first());val result=withTimeout(5000){model.permanentlyDeleteConfirmed(request).await()}
        assertEquals(1,result.deleted);assertEquals(1,result.kept);assertEquals(current,notes.getById(observed.id).first());assertNull(notes.getById(other).first());retainUnknown()
    }
    @Test fun preparingThenCancellingHasNoMutationOrAlarmSideEffect():Unit=runBlocking {
        val manager=mockk<ReminderManager>(relaxed=true);val model=activity(manager)
        val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration();val mappings=db.nodusDao.mappings("c")
        val request=model.preparePermanentDelete(listOf(observed));assertEquals(1,request.count) // No confirm call: cancel/dismiss.
        assertEquals(observed,notes.getById(observed.id).first());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertEquals(mappings,db.nodusDao.mappings("c"));retainUnknown()
        verify(exactly=0){manager.cancel(any(),any(),any())}
    }
    @Test fun deleteRollbackLeavesAlarmAndIntentUntilCommittedPurgeThenReconcilesAndRetainsBytesAndDraft():Unit=runBlocking {
        val payload=File(dir,"retained-payload.bin").also{it.writeBytes(byteArrayOf(0,1,2,3,127,-1))};val bytes=payload.readBytes()
        notes.appendEditorAttachments(observed.id,listOf(Attachment(Attachment.Type.GENERIC,payload.toURI().toString(),"retained bytes","retained-payload.bin")))
        val current=requireNotNull(notes.getById(observed.id).first())
        val draftStore=NodusAttachmentDrafts(File(dir,"drafts")){}
        val scope=NodusDraftScope("c",configuration!!.origin.toString(),"synthetic-realm","epoch","device",observed.id,frozen.path.substringAfterLast('/'),frozen.mappingId)
        val draft=NodusAttachmentDraft(scope=scope,observedRevision="1",kind="metadata",references=listOf(NodusDraftReference("ref1","blob1",current.attachments.first().localKey!!,"ref-map","GENERIC","retained.bin","original description")),attachmentId="ref1",inputVersion=9,fileName="\uFEFFunsubmitted name  ",description="\uFEFFunsubmitted description\r\n\u0000  ",frozen=NodusFrozenAttachmentEdit("prior-op","prior-request","PATCH",frozen.path,String(frozen.body!!),8))
        draftStore.create(draft);val draftFile=File(dir,"drafts").listFiles()!!.single();val draftBytes=draftFile.readBytes()
        val manager=ReminderManager(RuntimeEnvironment.getApplication(),ReminderRepository(db.reminderDao,bridge),notes,db,bridge)
        val reminder=current.reminders.single();manager.schedule(reminder.id,reminder.date,reminder.noteId,reminder.name,reminder.alarmFingerprint)
        val applied=ReminderAlarmState(reminder.id,reminder.noteId,reminder.date,reminder.name,reminder.alarmFingerprint);db.reminderDao.appliedAlarm(applied)
        var actualFailure:Throwable?=null
        val watched=object:NoteRepository by notes {override suspend fun purgeNodusNote(target:NodusPurgeTarget){try{notes.purgeNodusNote(target)}catch(t:Throwable){actualFailure=t;throw t}}}
        val model=activity(manager,watched);val request=model.preparePermanentDelete(listOf(current));val captures=db.nodusDao.captures("c")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_confirmed_purge BEFORE DELETE ON reminders BEGIN SELECT RAISE(ABORT,'synthetic_purge_rollback'); END")
        val failed=withTimeout(5000){model.permanentlyDeleteConfirmed(request).await()}
        assertEquals(0,failed.deleted);assertEquals(1,failed.kept);assertTrue(actualFailure is android.database.sqlite.SQLiteException);assertTrue(actualFailure!!.message!!.contains("synthetic_purge_rollback"))
        assertEquals(current,notes.getById(observed.id).first());assertTrue(manager.isReminderSet(reminder.id,reminder.noteId));assertEquals(listOf(applied),db.reminderDao.alarmStates());assertEquals(captures,db.nodusDao.captures("c"));retainUnknown()
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_confirmed_purge")
        val confirmed=model.preparePermanentDelete(listOf(current));val result=withTimeout(5000){model.permanentlyDeleteConfirmed(confirmed).await()}
        assertEquals(1,result.deleted);assertEquals(0,result.kept);assertFalse(result.reminderCleanupPending);assertNull(notes.getById(observed.id).first())
        assertFalse(manager.isReminderSet(reminder.id,reminder.noteId));assertTrue(db.reminderDao.alarmStates().isEmpty());retainUnknown()
        assertArrayEquals(bytes,payload.readBytes());assertArrayEquals(draftBytes,draftFile.readBytes());assertTrue(bridge.retainedAttachmentPaths().contains(payload.toURI().toString()))
    }
    @Test fun stalePermanentDeleteMustNotRemoveNewerGraphUnderSameId():Unit=runBlocking {
        val release=CompletableDeferred<Unit>();gate=release
        val operation=background.async{runCatching{notes.deleteNotes(observed)}}.also{pending=it}
        withTimeout(5000){entered.await()}
        notes.patchEditorText(observed.id,content="\uFEFFnew body after confirmation snapshot\r\n\u0000  ")
        notes.appendEditorAttachments(observed.id,listOf(Attachment(Attachment.Type.GENERIC,"content://synthetic/new","new description","new.bin")))
        val current=requireNotNull(notes.getById(observed.id).first());val captures=db.nodusDao.captures("c")
        release.complete(Unit);val outcome=withTimeout(5000){operation.await()};retainUnknown()
        assertEquals("Permanent deletion must not use only an old Note ID to remove newer input",current,notes.getById(observed.id).first())
        assertTrue(outcome.isFailure);assertEquals(captures,db.nodusDao.captures("c"))
    }
    @Test fun emptyBinMustNotRemoveTargetRestoredBeforeDeletionTransaction():Unit=runBlocking {
        val release=CompletableDeferred<Unit>();gate=release
        val operation=background.async{runCatching{notes.permanentlyDeleteNotesInBin()}}.also{pending=it}
        withTimeout(5000){entered.await()}
        notes.restoreNodusNote(notes.observeNodusNoteTarget(observed))
        val restored=requireNotNull(notes.getById(observed.id).first());val captures=db.nodusDao.captures("c")
        release.complete(Unit);withTimeout(5000){operation.await()};retainUnknown()
        assertEquals("An empty-bin candidate restored before SQL is not still authorized for permanent deletion",restored,notes.getById(observed.id).first())
        assertEquals(captures,db.nodusDao.captures("c"))
    }
}
