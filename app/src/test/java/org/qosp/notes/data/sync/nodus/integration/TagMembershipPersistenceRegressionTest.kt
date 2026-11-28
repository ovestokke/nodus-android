package org.qosp.notes.data.sync.nodus.integration

import androidx.room.Room
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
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
import org.qosp.notes.di.SyncScope
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentLinkedQueue

/** Originally reproduced the actual post-relation read/apply gap. Now drain delayed
 * follow-ups and observe/delegate real legacy reads/writes; Nodus must schedule none.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class TagMembershipPersistenceRegressionTest(private val action:Action) {
    enum class Action { ADD, REMOVE }
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name="{0}")
        fun cases():List<Array<Any>> = Action.entries.map{arrayOf<Any>(it)}
    }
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
    private lateinit var target:Tag
    private lateinit var kept:Tag
    private var noteId=0L
    private val raw="\uFEFF\uFEFFN0 e\u0301 🌲\r\n\t\u0000tail\u0000  "
    private val title="\uFEFF\uFEFFN1 title e\u0301 🌿\u0000  "
    private val source="\uFEFF\uFEFFN1 source e\u0301 🌿\r\n\t\u0000trailing\u0000  "
    private class Pending(val note:Note,val sync:Boolean,val expectedStorage:Boolean?,val owner:Job)
    private class HeldRepository(private val actual:NoteRepository):NoteRepository by actual {
        val fetched=ConcurrentLinkedQueue<Note>()
        val calls=ConcurrentLinkedQueue<Pending>()
        override fun getById(noteId:Long):Flow<Note?> = actual.getById(noteId).onEach{if(it!=null)fetched.add(it)}
        override suspend fun updateNotes(vararg notes:Note,sync:Boolean,expectedStorage:Boolean?) {
            val pending=Pending(notes.single(),sync,expectedStorage,currentCoroutineContext()[Job]!!)
            calls.add(pending)
            actual.updateNotes(pending.note,sync=sync,expectedStorage=expectedStorage)
        }
    }
    @Before fun setup():Unit=runBlocking {
        directory=Files.createTempDirectory("nodus-tag-membership-room").toFile()
        Files.setPosixFilePermissions(directory.toPath(),PosixFilePermissions.fromString("rwx------"))
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(directory,"notes.db").path).allowMainThreadQueries().build()
        scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        scheduler=TestCoroutineScheduler()
        followups=CoroutineScope(SupervisorJob()+StandardTestDispatcher(scheduler)+CoroutineExceptionHandler{_,error->asyncFailures.add(error)}) // Test observer, not new production error policy.
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        bridge=NodusAppBridge(db,{selectionRead()}){config}
        val backend=mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing} returns false}
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,backend,mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),bridge)
        db.nodusDao.createConnection(org.qosp.notes.data.sync.nodus.storage.NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="realm-fixture"))
        bridge.activate("c")
        noteId=notes.insertNote(Note(title=raw,content=raw,color=NoteColor.Teal,creationDate=100,modifiedDate=200,
            taskList=listOf(NoteTask(7,"inactive",true,"task-key")),attachments=listOf(Attachment(Attachment.Type.GENERIC,"content://unit/synthetic","retained","original.bin","ref-key"))))
        bridge.mutate {
            target=Tag("target tag",db.tagDao.insert(Tag("target tag")))
            kept=Tag("kept tag",db.tagDao.insert(Tag("kept tag")))
            db.noteTagDao.insert(NoteTagJoin(kept.id,noteId))
            if(action==Action.REMOVE)db.noteTagDao.insert(NoteTagJoin(target.id,noteId))
        }
        held=HeldRepository(notes);tags=TagRepository(db.tagDao,db.noteTagDao,held,SyncScope(followups),bridge)
    }
    @After fun close():Unit=runBlocking {
        if(this@TagMembershipPersistenceRegressionTest::followups.isInitialized){followups.cancel();drainFollowups()}
        if(this@TagMembershipPersistenceRegressionTest::scope.isInitialized){scope.cancel();withTimeout(5000){scope.coroutineContext[Job]!!.join()}}
        if(this@TagMembershipPersistenceRegressionTest::db.isInitialized)db.close()
        if(this@TagMembershipPersistenceRegressionTest::directory.isInitialized)println("TAG_MEMBERSHIP_PRIVATE_ROOM_FIXTURE action=$action path=${directory.path}") // Retained, no cleanup.
    }
    private suspend fun row()=requireNotNull(db.noteDao.getById(noteId).first())
    private fun graph(body:String)=Json.decodeFromString<LocalGraph>(body)
    private fun hex(note:Note)=listOf(note.title,note.content).map{v->v.toByteArray(Charsets.UTF_8).joinToString(""){"%02X".format(it.toInt() and 255)}}
    private suspend fun assertMembershipApplied() {
        assertEquals(target,db.tagDao.getById(target.id).first());assertEquals(kept,db.tagDao.getById(kept.id).first())
        val expected=if(action==Action.ADD)setOf(target,kept)else setOf(kept)
        assertEquals(expected,db.noteTagDao.getByNoteId(noteId).first().toSet());assertEquals(expected,row().tags.toSet())
        assertEquals(action==Action.ADD,db.noteTagDao.getAllNoteTagRelations().first().any{it.noteId==noteId && it.tagId==target.id})
    }
    private suspend fun invokeMembership(shouldSync:Boolean?=null) {
        when(action){
            Action.ADD->if(shouldSync==null)tags.addTagToNote(target.id,noteId)else tags.addTagToNote(target.id,noteId,shouldSync)
            Action.REMOVE->if(shouldSync==null)tags.deleteTagFromNote(target.id,noteId)else tags.deleteTagFromNote(target.id,noteId,shouldSync)
        } // Null deliberately omits the argument: actual DEFAULT TRUE.
    }
    private suspend fun changeAndRecord() {
        val before=row();invokeMembership();assertMembershipApplied()
        assertEquals(before.toEntity(),row().toEntity())
        val capture=requireNotNull(db.nodusDao.latestCapture("c"))
        assertEquals(before,graph(capture.beforeBody).notes.single{it.id==noteId})
        assertEquals(row(),graph(capture.afterBody).notes.single{it.id==noteId})
    }
    private suspend fun drainFollowups() {
        withTimeout(5000){while(true){scheduler.runCurrent();if(followups.coroutineContext[Job]!!.children.none())break;delay(5)}}
    }
    @Test fun defaultMembershipFollowUpMustRetainNewerRawFieldsAndCurrentNoteState():Unit=runBlocking {
        changeAndRecord()
        try{
            notes.patchEditorText(noteId,title=title);notes.patchEditorText(noteId,content=source);notes.patchEditorColor(noteId,NoteColor.Purple)
            val before=row();assertEquals(listOf(title,source),listOf(before.title,before.content));assertEquals(NoteColor.Purple,before.color)
            val captures=db.nodusDao.captures("c");val integration=requireNotNull(db.nodusDao.integration())
            drainFollowups()
            val after=row();assertMembershipApplied() // Whole NoteEntity writer never changes these joins.
            val afterCaptures=db.nodusDao.captures("c");val afterIntegration=requireNotNull(db.nodusDao.integration())
            val extra=afterCaptures.filter{new->captures.none{it.id==new.id}}
            for(delta in extra){assertEquals(before,graph(delta.beforeBody).notes.single{it.id==noteId});assertEquals(after,graph(delta.afterBody).notes.single{it.id==noteId})}
            println("TAG_MEMBERSHIP_FOLLOWUP action=$action scheduled_followups_drained=true actual_fetches=${held.fetched.size} actual_nudges=${held.calls.size} expected_title_source_utf8=${hex(before)} actual_title_source_utf8=${hex(after)} current_color=${before.color} actual_color=${after.color} current_date=${before.modifiedDate} actual_date=${after.modifiedDate} extra_actual_captures=${extra.size} actual_generation_delta=${afterIntegration.generation-integration.generation} intended_membership_still_applied=true")
            val failures=buildList {
                if(hex(before)!=hex(after))add("new raw title/source overwritten")
                if(before.toEntity()!=after.toEntity())add("current NoteEntity fields overwritten")
                if(captures!=afterCaptures || integration!=afterIntegration)add("extra shared graph delta from follow-up")
            }
            assertTrue("$action default membership follow-up must retain current fields and membership: $failures",failures.isEmpty())
            assertTrue(held.calls.isEmpty());assertTrue(held.fetched.isEmpty());assertTrue(asyncFailures.isEmpty())
        }finally{drainFollowups()}
    }
    @Test fun stableLegacyDefaultTrueKeepsActualPostTransactionFetchAndAsyncNudge():Unit=runBlocking {
        notes.patchEditorText(noteId,title="legacy title",content="legacy source")
        selected=false;invokeMembership();assertMembershipApplied()
        val afterRelation=row();assertTrue(held.fetched.isEmpty());assertTrue(held.calls.isEmpty())
        drainFollowups()
        assertEquals(listOf(afterRelation),held.fetched.toList())
        val call=held.calls.single();assertEquals(afterRelation,call.note);assertTrue(call.sync);assertEquals(false,call.expectedStorage);assertTrue(call.owner.isCompleted)
        assertEquals(afterRelation,row());assertMembershipApplied();assertTrue(asyncFailures.isEmpty())
    }
    @Test fun stableLegacyDefaultTrueRetainsItsActualPostReadPrivateFilter():Unit=runBlocking {
        notes.patchEditorText(noteId,title="legacy private title",content="legacy private source")
        db.noteDao.updateNodusPreservingText(row().copy(isLocalOnly=true).toEntity())
        selected=false;invokeMembership();val afterRelation=row();drainFollowups()
        assertEquals(listOf(afterRelation),held.fetched.toList());assertTrue(held.calls.isEmpty());assertTrue(asyncFailures.isEmpty())
        assertEquals(afterRelation,row());assertMembershipApplied()
    }
    private suspend fun syncFalseControl(nodus:Boolean) {
        if(!nodus)notes.patchEditorText(noteId,title="legacy title",content="legacy source")
        selected=nodus;invokeMembership(false);assertMembershipApplied()
        val before=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        drainFollowups();assertEquals(before,row());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
        assertTrue(held.fetched.isEmpty());assertTrue(held.calls.isEmpty());assertTrue(asyncFailures.isEmpty())
    }
    @Test fun explicitFalseNodusKeepsMembershipWithoutReadOrNudge():Unit=runBlocking{syncFalseControl(true)}
    @Test fun explicitFalseLegacyKeepsMembershipWithoutReadOrNudge():Unit=runBlocking{syncFalseControl(false)}
    @Test fun pausedSelectedNodusKeepsSharedAndPrivateMembershipWithNoNoteReadOrWrite():Unit=runBlocking {
        val privateId=notes.insertNote(Note(title=raw,content=raw,isLocalOnly=true))
        bridge.mutate{db.noteTagDao.insert(NoteTagJoin(kept.id,privateId));if(action==Action.REMOVE)db.noteTagDao.insert(NoteTagJoin(target.id,privateId))}
        bridge.deactivate()
        val sharedBefore=row().toEntity();val privateBefore=db.noteDao.getById(privateId).first()!!.toEntity()
        val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        invokeMembership()
        when(action){Action.ADD->tags.addTagToNote(target.id,privateId);Action.REMOVE->tags.deleteTagFromNote(target.id,privateId)}
        drainFollowups();assertMembershipApplied()
        val private=db.noteDao.getById(privateId).first()!!
        assertEquals(sharedBefore,row().toEntity());assertEquals(privateBefore,private.toEntity())
        assertEquals(if(action==Action.ADD)setOf(target,kept)else setOf(kept),private.tags.toSet())
        assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
        assertTrue(held.fetched.isEmpty());assertTrue(held.calls.isEmpty());assertTrue(asyncFailures.isEmpty())
    }
    @Test fun eitherModeMismatchRejectsBeforeRelationMutationOrFollowUp():Unit=runBlocking {
        for(initial in listOf(false,true)){
            selected=initial
            val before=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
            val sampled=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();val first=java.util.concurrent.atomic.AtomicBoolean(true)
            selectionRead={val value=selected;if(first.compareAndSet(true,false)){sampled.complete(Unit);release.await()};value}
            val pending=async(Dispatchers.IO){runCatching{invokeMembership()}}
            try{
                withTimeout(5000){sampled.await()};selected=!initial;release.complete(Unit)
                val result=withTimeout(5000){pending.await()};assertEquals("nodus_storage_selection_changed",result.exceptionOrNull()?.message)
                drainFollowups()
                assertEquals(before,row());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
                assertEquals(target,db.tagDao.getById(target.id).first());assertEquals(kept,db.tagDao.getById(kept.id).first())
                assertTrue(held.fetched.isEmpty());assertTrue(held.calls.isEmpty());assertTrue(asyncFailures.isEmpty())
            }finally{release.complete(Unit);pending.cancel();selectionRead={selected}}
        }
    }
    @Test fun deferredLegacyToNodusRejectsScalarAndCaptureWritesAfterItsRealPostTxFetch():Unit=runBlocking {
        notes.patchEditorText(noteId,title="legacy N0",content="legacy source")
        selected=false;invokeMembership();assertMembershipApplied()
        selected=true
        notes.patchEditorText(noteId,title=title,content=source);notes.patchEditorColor(noteId,NoteColor.Purple)
        val before=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        drainFollowups()
        assertEquals(listOf(before),held.fetched.toList());assertEquals(before,held.calls.single().note)
        assertEquals(false,held.calls.single().expectedStorage);assertEquals("nodus_storage_selection_changed",asyncFailures.single().message)
        assertEquals(before,row());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertMembershipApplied()
    }
    @Test fun actualRelationCaptureFailureRollsBackBeforeAnyFetchOrNudge():Unit=runBlocking {
        val before=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_membership_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        try{
            assertTrue(runCatching{invokeMembership()}.isFailure);drainFollowups()
            assertEquals(before,row());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
            assertEquals(action==Action.REMOVE,db.noteTagDao.getAllNoteTagRelations().first().any{it.noteId==noteId && it.tagId==target.id})
            assertTrue(held.fetched.isEmpty());assertTrue(held.calls.isEmpty());assertTrue(asyncFailures.isEmpty())
        }finally{db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_membership_capture")}
    }
    @Test fun defaultMembershipWithoutNewerEditKeepsItsEffectAndAddsNoExtraDelta():Unit=runBlocking {
        changeAndRecord()
        try{
            val before=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
            drainFollowups();assertMembershipApplied()
            assertEquals(before,row());assertEquals(raw,row().title);assertEquals(raw,row().content)
            assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
            assertTrue(held.calls.isEmpty());assertTrue(held.fetched.isEmpty());assertTrue(asyncFailures.isEmpty())
        }finally{drainFollowups()}
    }
}
