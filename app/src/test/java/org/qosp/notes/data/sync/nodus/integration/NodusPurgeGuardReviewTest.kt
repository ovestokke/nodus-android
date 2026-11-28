package org.qosp.notes.data.sync.nodus.integration

import android.util.AtomicFile
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import io.mockk.*
import kotlinx.coroutines.*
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
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.*
import org.qosp.notes.ui.ActivityViewModel
import org.qosp.notes.ui.reminders.ReminderManager
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.time.Instant
import javax.crypto.KeyGenerator

/** Review interleavings against actual encrypted store/controller/VM/Room/OS shadow. No HTTP. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusPurgeGuardReviewTest {
    private lateinit var dir:File
    private lateinit var db:AppDatabase
    private lateinit var background:CoroutineScope
    private lateinit var store:NodusConfigurationStore
    private lateinit var preferences:PreferenceRepository
    private lateinit var bridge:NodusAppBridge
    private lateinit var controller:NodusController
    private lateinit var notes:NoteRepositoryImpl
    private lateinit var manager:ReminderManager
    private lateinit var model:ActivityViewModel
    private lateinit var original:Note
    private lateinit var frozen:NodusOutbox
    private var gate:CompletableDeferred<Unit>?=null
    private var held:CompletableDeferred<Unit>?=null
    private val entered=CompletableDeferred<Unit>()
    private var skippedSelections=0
    private var configurationReads=0
    private var checkCredentialIo=false
    private var clockMocked=false
    @Volatile private var countedNoteId:Long?=null
    private val countedNoteReads=java.util.concurrent.atomic.AtomicInteger()
    @Before fun setup():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        dir=Files.createTempDirectory("nodus-purge-review-room").toFile()
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(dir,"notes.db").path).allowMainThreadQueries()
            .setQueryCallback({sql,args->if(countedNoteId!=null && sql.contains("FROM notes WHERE id") && (args.firstOrNull() as? Number)?.toLong()==countedNoteId)countedNoteReads.incrementAndGet()},java.util.concurrent.Executor{it.run()}).build()
        background=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val key=KeyGenerator.getInstance("AES").apply{init(256)}.generateKey()
        store=NodusConfigurationStore(AtomicFile(File(dir,"synthetic-configuration"))){key}
        val config=store.configure(NodusOrigin.parse("https://notes.example"),"synthetic-token")
        preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true));preferences.set(CloudService.NODUS)
        bridge=NodusAppBridge(db,{
            val pause=gate
            if(pause!=null){
                if(skippedSelections>0)skippedSelections--
                else {gate=null;entered.complete(Unit);pause.await()}
            }
            preferences.get<CloudService>().first()==CloudService.NODUS
        }){if(checkCredentialIo)assertFalse("Credential IO must stay outside Room",db.inTransaction());configurationReads++;store.configuration()}
        db.nodusDao.createConnection(NodusConnection("c",config.origin.toString(),"owner",config.deviceId,config.credentialEpoch,realmId="synthetic-realm"));bridge.activate("c")
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing}returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true),bridge)
        val id=notes.insertNote(Note(title="\uFEFFreview target",content="\uFEFFretained source\r\n\u0000  ",isDeleted=true,deletionDate=150,creationDate=100,modifiedDate=100))
        original=requireNotNull(notes.getById(id).first())
        val root=db.nodusDao.existingRootFixture(id,"review-map","review-wire","review-key")
        val body=NodusJson.encode(V2EditNote.serializer(),V2EditNote(config.deviceId,"prior-request","1",text=WireField.Present("\uFEFFfrozen original"))).toByteArray()
        db.nodusDao.recordLocalChange("c",root.mappingId,0,"prior-intent",NodusJson.encode(NodusDraft.serializer(),NodusDraft("PATCH","/api/v2/notes/${root.wireId}",body,config.deviceId,"prior-request",config.credentialEpoch,null)).toByteArray())
        db.nodusDao.prepare(NodusOutbox("c","prior-op","prior-intent",root.mappingId,1,"v2","PATCH","/api/v2/notes/${root.wireId}","application/json",body,null,null,null,config.deviceId,"prior-request",config.credentialEpoch,NodusOutboxState.PREPARED))
        db.nodusDao.markAttempt("c","prior-op");db.nodusDao.recordOutcome(NodusEvidence("c","prior-unknown","prior-op",config.credentialEpoch,NodusEvidenceKind.UNKNOWN,null,null,null,"manual:synthetic_unknown"));frozen=requireNotNull(db.nodusDao.outbox("c","prior-op"))
        val bytes=NodusByteStore(File(dir,"bytes"),publish={a,b->Files.createLink(b.toPath(),a.toPath());Unit},syncDirectory={})
        controller=NodusController(db,bridge,store,bytes,mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),preferences)
        manager=ReminderManager(RuntimeEnvironment.getApplication(),ReminderRepository(db.reminderDao,bridge),notes,db,bridge)
        model=ActivityViewModel(notes,NotebookRepository(db.notebookDao,notes,bridge),preferences,mockk(relaxed=true),manager,mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true))
        checkCredentialIo=true
    }
    @After fun close():Unit=runBlocking {
        held?.complete(Unit);if(::model.isInitialized)model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();background.cancel();background.coroutineContext[Job]!!.join();db.close()
        if(clockMocked)unmockkStatic(Instant::class);Dispatchers.resetMain();println("PURGE_REVIEW_PRIVATE_ROOM path=${dir.path}")
    }
    private suspend fun retainUnknown(){val actual=requireNotNull(db.nodusDao.outbox("c","prior-op"));assertEquals(frozen.copy(body=null),actual.copy(body=null));assertArrayEquals(frozen.body,actual.body)}
    private suspend fun alarm():Pair<Note,ReminderAlarmState> {
        ReminderRepository(db.reminderDao,bridge).insert(Reminder("retained intent",original.id,Instant.now().epochSecond+3600))
        val row=requireNotNull(notes.getById(original.id).first());val reminder=row.reminders.single()
        manager.schedule(reminder.id,reminder.date,reminder.noteId,reminder.name,reminder.alarmFingerprint)
        val applied=ReminderAlarmState(reminder.id,reminder.noteId,reminder.date,reminder.name,reminder.alarmFingerprint);db.reminderDao.appliedAlarm(applied)
        return row to applied
    }
    @Test fun pausedConfigurationReadThenCompletedCredentialClearMustNotAuthorizePurge():Unit=runBlocking {
        val (row,applied)=alarm();controller.disconnect();val request=model.preparePermanentDelete(listOf(row))
        val paused=db.nodusDao.integration();val captures=db.nodusDao.captures("c");configurationReads=0
        val release=CompletableDeferred<Unit>().also{held=it};gate=release
        val result=model.permanentlyDeleteConfirmed(request);withTimeout(5000){entered.await()}
        println("PAUSED_PURGE_CONFIG_READS_BEFORE_CLEAR=$configurationReads")
        controller.disconnect(clear=true);assertNull(store.configuration());assertEquals(paused,db.nodusDao.integration())
        release.complete(Unit);val outcome=withTimeout(5000){result.await()};retainUnknown()
        assertEquals("A completed credential clear before deletion SQL must revoke the paused confirmation",row,notes.getById(row.id).first())
        assertEquals(0,outcome.deleted);assertEquals(1,outcome.kept);assertEquals(captures,db.nodusDao.captures("c"));assertEquals(listOf(applied),db.reminderDao.alarmStates());assertTrue(manager.isReminderSet(applied.id,applied.noteId))
    }
    @Test fun restoreRetrashAbaRejectsOldConfirmationWithFrozenClockEvenPausedPrivate():Unit=runBlocking {
        val fixed=Instant.ofEpochSecond(150);mockkStatic(Instant::class);clockMocked=true;every{Instant.now()}returns fixed
        val results=mutableListOf<Pair<String,Boolean>>()
        for(mode in listOf("active","paused","paused-private")){
            if(mode=="paused")controller.disconnect()
            val id=notes.insertNote(Note(title="ABA $mode",content="\uFEFFidentical source",isDeleted=true,deletionDate=150,creationDate=100,modifiedDate=100,isLocalOnly=mode=="paused-private"))
            val before=requireNotNull(notes.getById(id).first());val request=model.preparePermanentDelete(listOf(before))
            notes.restoreNodusNote(notes.observeNodusNoteTarget(before))
            notes.trashNodusNote(notes.observeNodusNoteTarget(requireNotNull(notes.getById(id).first())))
            assertEquals("The ABA final Note values really are identical: $mode",before,notes.getById(id).first())
            val result=withTimeout(5000){model.permanentlyDeleteConfirmed(request).await()}
            results+=mode to (result.deleted==0 && result.kept==1 && notes.getById(id).first()==before)
        }
        retainUnknown();assertTrue("Intervening restore/retrash must invalidate all original confirmations despite equal values: $results",results.all{it.second})
    }
    @Test fun providerRoundTripWhilePausedCannotReviveOldConfirmation():Unit=runBlocking {
        controller.disconnect();val request=model.preparePermanentDelete(listOf(original));val paused=db.nodusDao.integration()
        controller.select(CloudService.NEXTCLOUD);controller.select(CloudService.NODUS)
        assertEquals(paused,db.nodusDao.integration());assertEquals(original,notes.getById(original.id).first())
        val result=withTimeout(5000){model.permanentlyDeleteConfirmed(request).await()};retainUnknown()
        assertEquals("Returning to the same provider cannot revive old destructive consent",0,result.deleted)
        assertEquals(1,result.kept);assertEquals(original,notes.getById(original.id).first())
    }
    @Test fun credentialClearWaitsForAlreadyGuardedPurgeTransaction():Unit=runBlocking {
        controller.disconnect();val request=model.preparePermanentDelete(listOf(original))
        val release=CompletableDeferred<Unit>().also{held=it};gate=release;skippedSelections=1
        val result=model.permanentlyDeleteConfirmed(request);withTimeout(5000){entered.await()}
        val clearing=background.async(start=CoroutineStart.UNDISPATCHED){controller.disconnect(clear=true)}
        assertFalse("Scope clear must not finish while the destructive transaction owns its lifecycle guard",clearing.isCompleted)
        release.complete(Unit);val committed=withTimeout(5000){result.await()};withTimeout(5000){clearing.await()}
        assertEquals(1,committed.deleted);assertEquals(0,committed.kept);assertNull(notes.getById(original.id).first());assertNull(store.configuration());retainUnknown()
    }
    @Test fun successfulLegacyPurgeCancelsAlarmEvenWhenNoAppliedLedgerExisted():Unit=runBlocking {
        controller.select(CloudService.NEXTCLOUD);val (row,applied)=alarm();db.reminderDao.removeAlarmState(applied.id)
        assertTrue(db.reminderDao.alarmStates().isEmpty());assertTrue(manager.isReminderSet(applied.id,applied.noteId))
        val request=model.preparePermanentDelete(listOf(row));val result=withTimeout(5000){model.permanentlyDeleteConfirmed(request).await()}
        assertEquals(1,result.deleted);assertEquals(0,result.kept);assertFalse(result.reminderCleanupPending);assertNull(notes.getById(row.id).first())
        assertTrue(db.reminderDao.alarmStates().isEmpty());assertFalse(manager.isReminderSet(applied.id,applied.noteId));retainUnknown()
    }
    @Test fun privatePausedBodyAbaRejectsConfirmationDespiteEqualFinalValues():Unit=runBlocking {
        val fixed=Instant.ofEpochSecond(150);mockkStatic(Instant::class);clockMocked=true;every{Instant.now()}returns fixed
        controller.disconnect();val id=notes.insertNote(Note(title="private body ABA",content="\uFEFFsame source",isLocalOnly=true,isDeleted=true,deletionDate=150,creationDate=100,modifiedDate=150))
        val before=requireNotNull(notes.getById(id).first());val request=model.preparePermanentDelete(listOf(before))
        notes.patchEditorText(id,content="\uFEFFintervening source");notes.patchEditorText(id,content=before.content)
        assertEquals(before,notes.getById(id).first());val result=withTimeout(5000){model.permanentlyDeleteConfirmed(request).await()}
        assertEquals(0,result.deleted);assertEquals(1,result.kept);assertEquals(before,notes.getById(id).first());retainUnknown()
    }
    @Test fun completedPurgedTargetsDoNotBecomePermanentPerEditReadWork():Unit=runBlocking {
        val request=model.preparePermanentDelete(listOf(original));assertEquals(1,model.permanentlyDeleteConfirmed(request).await().deleted)
        val other=notes.insertNote(Note(title="unrelated private note",isLocalOnly=true))
        countedNoteId=original.id;countedNoteReads.set(0)
        notes.patchActivityScreenAlwaysOn(other,true)
        assertEquals("A completed purge must not add old deleted-ID reads to unrelated future editor mutations",0,countedNoteReads.get())
        assertEquals(1,request.count);retainUnknown() // Keep the old request reachable: removal cannot depend on GC timing.
    }
    @Test fun legacyConfirmationThenNodusFlipMustKeepAlarmLedgerAndIntentUntouched():Unit=runBlocking {
        controller.select(CloudService.NEXTCLOUD);val (row,applied)=alarm();val request=model.preparePermanentDelete(listOf(row));assertNull(request.targets)
        controller.select(CloudService.NODUS);val captures=db.nodusDao.captures("c")
        val result=withTimeout(5000){model.permanentlyDeleteConfirmed(request).await()};retainUnknown()
        assertEquals(0,result.deleted);assertEquals(1,result.kept);assertEquals(row,notes.getById(row.id).first());assertEquals(captures,db.nodusDao.captures("c"))
        assertEquals("A kept note cannot lose its applied alarm ledger",listOf(applied),db.reminderDao.alarmStates())
        assertTrue("A kept note cannot lose its OS alarm",manager.isReminderSet(applied.id,applied.noteId))
    }
}
