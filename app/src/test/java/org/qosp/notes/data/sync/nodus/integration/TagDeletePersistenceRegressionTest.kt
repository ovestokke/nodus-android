package org.qosp.notes.data.sync.nodus.integration

import androidx.room.Room
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.*
import org.qosp.notes.data.model.NoteColor
import org.qosp.notes.data.repo.*
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.nodus.NodusConfiguration
import org.qosp.notes.data.sync.nodus.NodusOrigin
import org.qosp.notes.data.sync.nodus.storage.NodusLocalCapture
import org.qosp.notes.di.SyncScope
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentLinkedQueue

/** Actual default-sync TagRepository deletion and real NoteRepository/Room/bridge.
 * A deterministic follow-up dispatcher delays the real legacy job; the wrapper only
 * records and delegates the production whole writer unchanged.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class TagDeletePersistenceRegressionTest {
    private lateinit var db:AppDatabase
    private lateinit var directory:File
    private lateinit var scope:CoroutineScope
    private lateinit var bridge:NodusAppBridge
    private lateinit var notes:NoteRepositoryImpl
    private lateinit var held:HeldRepository
    private lateinit var scheduler:TestCoroutineScheduler
    private lateinit var followups:CoroutineScope
    private val asyncFailures=ConcurrentLinkedQueue<Throwable>()
    @Volatile private var selected=true
    private var selectionRead:suspend()->Boolean={selected}
    private lateinit var tags:TagRepository
    private lateinit var removed:Tag
    private lateinit var kept:Tag
    private var noteId=0L
    private val raw="\uFEFF\uFEFFN0 e\u0301 🌲\r\n\t\u0000tail\u0000  "
    private val title="\uFEFF\uFEFFN1 title e\u0301 🌿\u0000  "
    private val source="\uFEFF\uFEFFN1 source e\u0301 🌿\r\n\t\u0000trailing\u0000  "
    private class Pending(val notes:List<Note>,val sync:Boolean,val expectedStorage:Boolean?,val owner:Job)
    private class HeldRepository(private val actual:NoteRepository):NoteRepository by actual {
        val calls=ConcurrentLinkedQueue<Pending>()
        var afterWrite:(Pending)->Unit={}
        override suspend fun updateNotes(vararg notes:Note,sync:Boolean,expectedStorage:Boolean?) {
            val pending=Pending(notes.toList(),sync,expectedStorage,currentCoroutineContext()[Job]!!)
            calls.add(pending)
            actual.updateNotes(*pending.notes.toTypedArray(),sync=sync,expectedStorage=expectedStorage)
            afterWrite(pending)
        }
    }
    @Before fun setup():Unit=runBlocking {
        directory=Files.createTempDirectory("nodus-tag-delete-room").toFile()
        Files.setPosixFilePermissions(directory.toPath(),PosixFilePermissions.fromString("rwx------"))
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(directory,"notes.db").path).allowMainThreadQueries().build()
        scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        scheduler=TestCoroutineScheduler()
        // Test observer only: production keeps its existing uncaught asynchronous policy.
        followups=CoroutineScope(SupervisorJob()+StandardTestDispatcher(scheduler)+CoroutineExceptionHandler{_,error->asyncFailures.add(error)})
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        bridge=NodusAppBridge(db,{selectionRead()}){config}
        val backend=mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing} returns false}
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,backend,mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),bridge)
        db.nodusDao.createConnection(org.qosp.notes.data.sync.nodus.storage.NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="realm-fixture"))
        bridge.activate("c")
        noteId=notes.insertNote(Note(title=raw,content=raw,color=NoteColor.Teal,modifiedDate=200,creationDate=100,
            taskList=listOf(NoteTask(7,"inactive",true,"task-key")),attachments=listOf(Attachment(Attachment.Type.GENERIC,"content://unit/synthetic","retained","original.bin","ref-key"))))
        bridge.mutate {
            removed=Tag("removed tag",db.tagDao.insert(Tag("removed tag")))
            kept=Tag("kept tag",db.tagDao.insert(Tag("kept tag")))
            db.noteTagDao.insert(NoteTagJoin(removed.id,noteId),NoteTagJoin(kept.id,noteId))
        }
        held=HeldRepository(notes)
        tags=TagRepository(db.tagDao,db.noteTagDao,held,SyncScope(followups),bridge)
    }
    @After fun close():Unit=runBlocking {
        if(this@TagDeletePersistenceRegressionTest::followups.isInitialized){followups.cancel();drainFollowups()}
        if(this@TagDeletePersistenceRegressionTest::scope.isInitialized){scope.cancel();withTimeout(5000){scope.coroutineContext[Job]!!.join()}}
        if(this@TagDeletePersistenceRegressionTest::db.isInitialized)db.close()
        // Retain owned synthetic DB/captures for this data-loss evidence; no cleanup.
        if(this@TagDeletePersistenceRegressionTest::directory.isInitialized)println("TAG_DELETE_PRIVATE_ROOM_FIXTURE=${directory.path}")
    }
    private suspend fun row()=requireNotNull(db.noteDao.getById(noteId).first())
    private suspend fun assertDeletionStillApplied() {
        assertNull(db.tagDao.getById(removed.id).first())
        assertEquals(kept,db.tagDao.getById(kept.id).first())
        assertEquals(listOf(kept),db.noteTagDao.getByNoteId(noteId).first())
        assertFalse(db.noteTagDao.getAllNoteTagRelations().first().any{it.tagId==removed.id})
        assertEquals(listOf(kept),row().tags)
    }
    private fun graph(body:String)=Json.decodeFromString<LocalGraph>(body)
    private fun captured(capture:NodusLocalCapture,after:Boolean)=graph(if(after)capture.afterBody else capture.beforeBody).notes.single{it.id==noteId}
    private fun hex(note:Note)=listOf(note.title,note.content).map{v->v.toByteArray(Charsets.UTF_8).joinToString(""){"%02X".format(it.toInt() and 255)}}
    private suspend fun deleteAndRecord() {
        val original=row();assertEquals(setOf(removed,kept),original.tags.toSet())
        tags.delete(removed) // Intentionally omit shouldSync: exercise the actual DEFAULT TRUE path.
        assertDeletionStillApplied()
        val deletion=requireNotNull(db.nodusDao.latestCapture("c"))
        assertEquals(original,captured(deletion,false))
        assertTrue(captured(deletion,false).tags.any{it.id==removed.id})
        assertFalse(captured(deletion,true).tags.any{it.id==removed.id})
    }
    private suspend fun drainFollowups() {
        withTimeout(5000){
            while(true){scheduler.runCurrent();if(followups.coroutineContext[Job]!!.children.none())break;delay(5)}
        }
    }
    @Test fun defaultDeleteFollowUpMustKeepNewerRawFieldsAndCurrentNoteState():Unit=runBlocking {
        deleteAndRecord()
        try{
            notes.patchEditorText(noteId,title=title);notes.patchEditorText(noteId,content=source)
            notes.patchEditorColor(noteId,NoteColor.Purple)
            val before=row();assertEquals(listOf(title,source),listOf(before.title,before.content));assertEquals(NoteColor.Purple,before.color)
            val captures=db.nodusDao.captures("c");val integration=requireNotNull(db.nodusDao.integration())
            drainFollowups()
            val after=row();assertDeletionStillApplied() // Whole NoteEntity writes DO NOT restore tag joins.
            val afterCaptures=db.nodusDao.captures("c");val afterIntegration=requireNotNull(db.nodusDao.integration())
            val extra=afterCaptures.filter{new->captures.none{it.id==new.id}}
            for(delta in extra){
                assertEquals(before,captured(delta,false));assertEquals(after,captured(delta,true))
                assertFalse(graph(delta.afterBody).tags.any{it.id==removed.id})
            }
            println("TAG_DELETE_FOLLOWUP expected_title_source_utf8=${hex(before)} actual_title_source_utf8=${hex(after)} expected_color=${before.color} actual_color=${after.color} current_date=${before.modifiedDate} actual_date=${after.modifiedDate} actual_extra_captures=${extra.size} actual_generation_delta=${afterIntegration.generation-integration.generation} deleted_tag_and_membership_still_absent=true")
            val failures=buildList {
                if(hex(before)!=hex(after))add("new raw title/source overwritten")
                if(before.toEntity()!=after.toEntity())add("current NoteEntity fields overwritten")
                if(captures!=afterCaptures || integration!=afterIntegration)add("extra shared graph delta from follow-up")
            }
            assertTrue("default tag-delete follow-up must retain current fields/deletion effect: $failures",failures.isEmpty())
            assertTrue(held.calls.isEmpty());assertTrue(asyncFailures.isEmpty())
        }finally{drainFollowups()}
    }
    @Test fun stableLegacyDefaultTrueKeepsItsAsyncWholeNoteNudgeAndPrivateFilter():Unit=runBlocking {
        notes.patchEditorText(noteId,title="legacy title",content="legacy source")
        val privateId=notes.insertNote(Note(title=raw,content=raw,isLocalOnly=true))
        bridge.mutate{db.noteTagDao.insert(NoteTagJoin(removed.id,privateId))}
        val original=row();selected=false
        tags.delete(removed) // Default true; must remain asynchronous for legacy.
        assertTrue(held.calls.isEmpty())
        drainFollowups()
        val call=held.calls.single();assertEquals(listOf(original),call.notes);assertTrue(call.sync);assertEquals(false,call.expectedStorage);assertTrue(call.owner.isCompleted)
        assertDeletionStillApplied();assertEquals(original.toEntity(),row().toEntity())
        assertEquals(raw,db.noteDao.getById(privateId).first()!!.content)
        assertTrue(db.noteDao.getById(privateId).first()!!.tags.isEmpty());assertTrue(asyncFailures.isEmpty())
    }
    private suspend fun syncFalseControl(nodus:Boolean) {
        if(!nodus)notes.patchEditorText(noteId,title="legacy title",content="legacy source")
        selected=nodus
        tags.delete(removed,shouldSync=false)
        val before=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        drainFollowups();assertDeletionStillApplied()
        assertTrue(held.calls.isEmpty());assertTrue(asyncFailures.isEmpty());assertEquals(before,row())
        assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
    }
    @Test fun explicitSyncFalseNodusKeepsDeleteWithoutNudge():Unit=runBlocking{syncFalseControl(true)}
    @Test fun explicitSyncFalseLegacyKeepsDeleteWithoutNudge():Unit=runBlocking{syncFalseControl(false)}
    @Test fun pausedSelectedNodusDeletesSharedAndPrivateMembershipWithoutNoteWrites():Unit=runBlocking {
        val privateId=notes.insertNote(Note(title=raw,content=raw,isLocalOnly=true))
        bridge.mutate{db.noteTagDao.insert(NoteTagJoin(removed.id,privateId))}
        bridge.deactivate()
        val beforeShared=row().toEntity();val beforePrivate=db.noteDao.getById(privateId).first()!!.toEntity()
        val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        tags.delete(removed);drainFollowups()
        assertDeletionStillApplied();assertEquals(beforeShared,row().toEntity())
        val private=db.noteDao.getById(privateId).first()!!;assertEquals(beforePrivate,private.toEntity());assertTrue(private.tags.isEmpty())
        assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
        assertTrue(held.calls.isEmpty());assertTrue(asyncFailures.isEmpty())
    }
    @Test fun eitherStorageMismatchRejectsBeforeTagDeleteOrNudge():Unit=runBlocking {
        for(initial in listOf(false,true)){
            selected=initial
            val original=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
            val sampled=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();val first=java.util.concurrent.atomic.AtomicBoolean(true)
            selectionRead={val value=selected;if(first.compareAndSet(true,false)){sampled.complete(Unit);release.await()};value}
            val deletion=async(Dispatchers.IO){runCatching{tags.delete(removed)}}
            try{
                withTimeout(5000){sampled.await()};selected=!initial;release.complete(Unit)
                val result=withTimeout(5000){deletion.await()};assertEquals("nodus_storage_selection_changed",result.exceptionOrNull()?.message)
                drainFollowups()
                assertEquals(removed,db.tagDao.getById(removed.id).first());assertEquals(setOf(removed,kept),row().tags.toSet())
                assertEquals(original,row());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
                assertTrue(held.calls.isEmpty());assertTrue(asyncFailures.isEmpty())
            }finally{release.complete(Unit);deletion.cancel();selectionRead={selected}}
        }
    }
    @Test fun deferredLegacyNudgeRejectsSwitchToNodusBeforeScalarOrCaptureWrites():Unit=runBlocking {
        notes.patchEditorText(noteId,title="legacy N0",content="legacy source")
        selected=false;tags.delete(removed)
        assertTrue(held.calls.isEmpty());assertDeletionStillApplied()
        selected=true
        notes.patchEditorText(noteId,title=title,content=source);notes.patchEditorColor(noteId,NoteColor.Purple)
        val before=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        drainFollowups()
        assertEquals(1,held.calls.size);assertEquals(false,held.calls.single().expectedStorage)
        assertEquals("nodus_storage_selection_changed",asyncFailures.single().message)
        assertEquals(before,row());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertDeletionStillApplied()
    }
    @Test fun legacyPerNoteFailureKeepsEarlierNudgeCommittedWithoutBatchRollback():Unit=runBlocking {
        notes.patchEditorText(noteId,title="legacy first",content="legacy first source")
        val second=notes.insertNote(Note(title="legacy second",content="legacy second source",color=NoteColor.Teal))
        bridge.mutate{db.noteTagDao.insert(NoteTagJoin(removed.id,second))}
        val affected=db.noteTagDao.getNotesByTagId(removed.id).first()
        selected=false;tags.delete(removed)
        for(note in affected){db.noteDao.patchEditorText(note.id,"new current".toByteArray(),"new current source".toByteArray(),500);db.noteDao.patchEditorColor(note.id,NoteColor.Purple,500)}
        held.afterWrite={selected=true} // Test barrier: switch only AFTER the first production writer commits.
        drainFollowups()
        assertEquals(2,held.calls.size);val first=held.calls.first().notes.single();val later=held.calls.last().notes.single()
        assertEquals(first.toEntity(),db.noteDao.getById(first.id).first()!!.toEntity()) // First row stays committed.
        val unchanged=db.noteDao.getById(later.id).first()!!;assertEquals("new current",unchanged.title);assertEquals(NoteColor.Purple,unchanged.color)
        assertEquals("nodus_storage_selection_changed",asyncFailures.single().message)
        assertDeletionStillApplied();assertTrue(db.noteDao.getById(second).first()!!.tags.isEmpty())
    }
    @Test fun tagAndMembershipCaptureFailureRollBackBeforeAnyFollowUp():Unit=runBlocking {
        val before=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_tag_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        try{
            val result=runCatching{tags.delete(removed)};assertTrue(result.isFailure)
            drainFollowups()
            assertEquals(removed,db.tagDao.getById(removed.id).first());assertEquals(before,row())
            assertEquals(setOf(removed,kept),db.noteTagDao.getByNoteId(noteId).first().toSet())
            assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
            assertTrue(held.calls.isEmpty());assertTrue(asyncFailures.isEmpty())
        }finally{db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_tag_capture")}
    }
    @Test fun defaultDeleteWithoutConcurrentNoteEditKeepsDeletionAndAddsNoExtraGraphDelta():Unit=runBlocking {
        deleteAndRecord()
        try{
            val before=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
            drainFollowups()
            assertDeletionStillApplied();assertEquals(before,row());assertEquals(raw,row().title);assertEquals(raw,row().content)
            assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
            assertTrue(held.calls.isEmpty());assertTrue(asyncFailures.isEmpty())
        }finally{drainFollowups()}
    }
}
