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
import org.qosp.notes.data.model.*
import org.qosp.notes.data.model.NoteColor
import org.qosp.notes.data.model.Reminder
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
import java.nio.file.attribute.PosixFilePermissions

/** Actual VM / Room current-graph composition. Synthetic state only; never transport,
 * a physical alarm, canonical purge, native UI or remote-save acceptance.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusLocalityLifecycleRegressionTest(private val action:Action) {
    enum class Action { LOCAL, SYNCABLE, TRASH, RESTORE }
    companion object {@JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name="{0}") fun cases()=Action.entries.map{arrayOf<Any>(it)}}
    private lateinit var db:AppDatabase
    private lateinit var dir:File
    private lateinit var background:CoroutineScope
    private lateinit var bridge:NodusAppBridge
    private var selected=true
    private var configuration:NodusConfiguration?=null
    private lateinit var notes:NoteRepositoryImpl
    private lateinit var prefs:PreferenceRepository
    private lateinit var activity:ActivityViewModel
    private lateinit var initial:Note
    private lateinit var frozen:NodusOutbox
    private val calls=Channel<Write>(Channel.UNLIMITED)
    private var active:Write?=null
    private val raw="\uFEFF\uFEFFN0 e\u0301 🌲\r\n\t\u0000tail  "
    private class Write(val target:NodusNoteTarget,val owner:Job){val permit=CompletableDeferred<Unit>();val done=CompletableDeferred<Unit>()}
    @Before fun setup():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        dir=Files.createTempDirectory("nodus-locality-lifecycle-room").toFile();Files.setPosixFilePermissions(dir.toPath(),PosixFilePermissions.fromString("rwx------"))
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(dir,"notes.db").path).allowMainThreadQueries().build()
        background=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        configuration=config
        bridge=NodusAppBridge(db,{selected}){configuration};db.nodusDao.createConnection(NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="realm-fixture"));bridge.activate("c")
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing}returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true),bridge)
        val id=notes.insertNote(Note(title=raw,content=raw,creationDate=100,modifiedDate=200,isDeleted=action==Action.RESTORE,deletionDate=if(action==Action.RESTORE)150 else null,
            color=NoteColor.Teal,attachments=listOf(Attachment(Attachment.Type.GENERIC,"content://unit/old","old","old.bin"))))
        val reminders=ReminderRepository(db.reminderDao,bridge)
        reminders.insert(Reminder("future",id,java.time.Instant.now().epochSecond+3600));reminders.insert(Reminder("overdue",id,1))
        val root=db.nodusDao.existingRootFixture(id,"old-map","old-wire","old-key")
        val body=NodusJson.encode(V2EditNote.serializer(),V2EditNote("device","old-request","1",title=WireField.Present(raw))).toByteArray()
        db.nodusDao.recordLocalChange("c",root.mappingId,0,"old-intent",NodusJson.encode(NodusDraft.serializer(),NodusDraft("PATCH","/api/v2/notes/${root.wireId}",body,"device","old-request","epoch",null)).toByteArray())
        frozen=NodusOutbox("c","old-op","old-intent",root.mappingId,1,"v2","PATCH","/api/v2/notes/${root.wireId}","application/json",body,null,null,null,"device","old-request","epoch",NodusOutboxState.PREPARED)
        db.nodusDao.prepare(frozen)
        db.nodusDao.markAttempt("c","old-op")
        db.nodusDao.recordOutcome(NodusEvidence("c","old-unknown","old-op","epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"manual:fixture_unknown"))
        frozen=requireNotNull(db.nodusDao.outbox("c","old-op"))
        assertEquals(NodusOutboxState.UNKNOWN,frozen.state)
        if(action==Action.SYNCABLE)notes.updateNotes(requireNotNull(db.noteDao.getById(id).first()).copy(isLocalOnly=true))
        initial=requireNotNull(db.noteDao.getById(id).first())
        prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(CloudService.NODUS);it.set(NoteDeletionTime.WEEK)}
        suspend fun held(target:NodusNoteTarget,run:suspend()->Unit){val w=Write(target,currentCoroutineContext()[Job]!!);calls.send(w);try{w.permit.await();run();w.done.complete(Unit)}catch(t:Throwable){w.done.completeExceptionally(t);throw t}}
        val wrapper=object:NoteRepository by notes {
            override suspend fun setNodusNoteLocality(target:NodusNoteTarget,localOnly:Boolean)=held(target){notes.setNodusNoteLocality(target,localOnly)}
            override suspend fun trashNodusNote(target:NodusNoteTarget)=held(target){notes.trashNodusNote(target)}
            override suspend fun restoreNodusNote(target:NodusNoteTarget)=held(target){notes.restoreNodusNote(target)}
        }
        activity=ActivityViewModel(wrapper,NotebookRepository(db.notebookDao,notes,bridge),prefs,mockk(relaxed=true),mockk<ReminderManager>(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true))
    }
    @After fun close():Unit=runBlocking {active?.permit?.complete(Unit);activity.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();background.cancel();background.coroutineContext[Job]!!.join();db.close();Dispatchers.resetMain();println("LOCALITY_LIFECYCLE_PRIVATE_ROOM action=$action path=${dir.path}")}
    private suspend fun row()=requireNotNull(db.noteDao.getById(initial.id).first())
    private suspend fun begin():Write {
        when(action){Action.LOCAL->activity.makeNotesLocal(initial);Action.SYNCABLE->activity.makeNotesSyncable(initial);Action.TRASH->activity.deleteNotes(initial);Action.RESTORE->activity.restoreNotes(initial)}
        return withTimeout(5000){calls.receive()}.also{active=it;assertFalse(it.owner.isCompleted);assertEquals(initial.id,it.target.noteId);assertEquals(initial.creationDate,it.target.creationDate);assertEquals(initial.isLocalOnly,it.target.localOnly)}
    }
    private suspend fun finish(w:Write){w.permit.complete(Unit);withTimeout(5000){w.done.await();w.owner.join()}}
    private fun effect(note:Note)=when(action){Action.LOCAL->note.copy(isLocalOnly=true);Action.SYNCABLE->note.copy(isLocalOnly=false);Action.TRASH->note.copy(isDeleted=true);Action.RESTORE->note.copy(isDeleted=false,deletionDate=null)}
    private fun scalarExpected(before:Note,after:Note)=effect(before).copy(deletionDate=if(action==Action.TRASH)after.deletionDate else effect(before).deletionDate)
    private suspend fun retained(){val actual=requireNotNull(db.nodusDao.outbox("c","old-op"));assertEquals(frozen.copy(body=null),actual.copy(body=null));assertArrayEquals(frozen.body,actual.body)}
    @Test fun currentGraphMustSurviveLocalityAndLifecycleWithoutLosingReminderIntent():Unit=runBlocking {
        val w=begin()
        notes.patchEditorText(initial.id,raw+"N1 title",raw+"N1 body");notes.patchEditorColor(initial.id,NoteColor.Purple)
        notes.appendEditorAttachments(initial.id,listOf(Attachment(Attachment.Type.GENERIC,"content://unit/new","new","new.bin")))
        val before=row();finish(w);val after=row();retained()
        assertEquals("$action must compose current fields and retain reminder rows/IDs",scalarExpected(before,after),after)
        assertEquals(2,after.reminders.size)
        if(action==Action.LOCAL)assertTrue(db.nodusDao.mapping("c",frozen.mappingId)!!.localRowDetached)
        if(action==Action.SYNCABLE)assertTrue(db.nodusDao.mapping("c",frozen.mappingId)!!.localRowDetached)
    }
    private suspend fun apply(target:NodusNoteTarget) {when(action){Action.LOCAL->notes.setNodusNoteLocality(target,true);Action.SYNCABLE->notes.setNodusNoteLocality(target,false);Action.TRASH->notes.trashNodusNote(target);Action.RESTORE->notes.restoreNodusNote(target)}}
    @Test fun commandTargetRejectsModePrivateStateAndRootLifetimeChangesWithoutWrites():Unit=runBlocking {
        assertEquals("nodus_note_scope_changed",runCatching{notes.observeNodusNoteTarget(initial.copy(creationDate=101))}.exceptionOrNull()?.message)
        var target=notes.observeNodusNoteTarget(row())
        selected=false
        assertEquals("nodus_storage_selection_changed",runCatching{apply(target)}.exceptionOrNull()?.message);selected=true
        target=notes.observeNodusNoteTarget(row())
        db.noteDao.updateNodusPreservingText(row().copy(isLocalOnly=!row().isLocalOnly).toEntity()) // Controlled state change, no upload.
        var before=row();var captures=db.nodusDao.captures("c");var integration=db.nodusDao.integration()
        assertEquals("nodus_note_scope_changed",runCatching{apply(target)}.exceptionOrNull()?.message)
        assertEquals(before,row());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
        target=notes.observeNodusNoteTarget(row())
        val roots=db.nodusDao.noteMappings(initial.id)
        if(roots.isEmpty())db.nodusDao.addMappings("c",listOf(NodusMapping("c","changed-root",NodusResourceType.NOTE,"","changed-wire","changed-key",initial.id)))
        else roots.forEach{db.nodusDao.releaseLocalRow(it.connectionId,it.mappingId,initial.id)}
        before=row();captures=db.nodusDao.captures("c");integration=db.nodusDao.integration()
        assertEquals("nodus_note_scope_changed",runCatching{apply(target)}.exceptionOrNull()?.message)
        assertEquals(before,row());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());retained()
        target=notes.observeNodusNoteTarget(row())
        val installed=db.nodusDao.integration()!!
        db.nodusDao.putIntegration(installed.copy(installationDeviceId="different-installation"))
        assertEquals("nodus_note_scope_changed",runCatching{apply(target)}.exceptionOrNull()?.message)
        assertEquals(before,row());assertEquals(captures,db.nodusDao.captures("c"));retained()
        db.nodusDao.putIntegration(installed)
        target=notes.observeNodusNoteTarget(row())
        configuration=NodusConfiguration(configuration!!.origin,"synthetic","changed-after-observation","device")
        assertEquals("nodus_note_scope_changed",runCatching{apply(target)}.exceptionOrNull()?.message)
        assertEquals(before,row());assertEquals(captures,db.nodusDao.captures("c"));retained()
    }
    @Test fun unvalidatedConnectionIsExplicitAndCannotGrantSyncOrLifecycleWrite():Unit=runBlocking {
        configuration=NodusConfiguration(configuration!!.origin,"synthetic","different-epoch","device")
        val target=notes.observeNodusNoteTarget(row());assertFalse(target.scope.validated)
        val before=row();val captures=db.nodusDao.captures("c")
        if(action==Action.LOCAL){apply(target);assertEquals(before.copy(isLocalOnly=true),row())}
        else{assertEquals("nodus_sync_scope_unavailable",runCatching{apply(target)}.exceptionOrNull()?.message);assertEquals(before,row())}
        assertEquals(captures,db.nodusDao.captures("c"));retained()
    }
    @Test fun noNewerEditScalarControlKeepsIntentAndExactRawFields():Unit=runBlocking {
        val w=begin();finish(w);val after=row();retained()
        assertEquals(scalarExpected(initial,after).toEntity(),after.toEntity())
    }
}
