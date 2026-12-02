package org.qosp.notes.data.sync.nodus.integration

import android.app.AlarmManager
import android.content.Context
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
import org.qosp.notes.data.repo.*
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.*
import org.qosp.notes.ui.ActivityViewModel
import org.qosp.notes.ui.reminders.ReminderManager
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** Isolated Room + Robolectric OS shadow only. No native alarms, transport or purge. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusLifecycleAlarmPolicyTest {
    private lateinit var db:AppDatabase
    private lateinit var dir:File
    private lateinit var background:CoroutineScope
    private lateinit var bridge:NodusAppBridge
    private var selected=true
    private lateinit var notes:NoteRepositoryImpl
    private lateinit var reminders:ReminderRepository
    private lateinit var manager:ReminderManager
    private lateinit var prefs:PreferenceRepository
    private var activity:ActivityViewModel?=null
    private val context get()=RuntimeEnvironment.getApplication() as Context
    private val alarms get()=Shadows.shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
    @Before fun setup():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());dir=Files.createTempDirectory("nodus-lifecycle-alarm-room").toFile();Files.setPosixFilePermissions(dir.toPath(),PosixFilePermissions.fromString("rwx------"))
        db=Room.databaseBuilder(context,AppDatabase::class.java,File(dir,"notes.db").path).allowMainThreadQueries().build();background=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        bridge=NodusAppBridge(db,{selected}){config};db.nodusDao.createConnection(NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="realm-fixture"));bridge.activate("c")
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing}returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true),bridge)
        reminders=ReminderRepository(db.reminderDao,bridge);manager=ReminderManager(context,reminders,notes,db,bridge)
        prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(CloudService.NODUS)}
    }
    @After fun close():Unit=runBlocking {activity?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin();background.cancel();background.coroutineContext[Job]!!.join();db.close();Dispatchers.resetMain();println("LIFECYCLE_ALARM_PRIVATE_ROOM path=${dir.path}")}
    @Test fun restoreSchedulesFutureOnlyAndKeepsOverdueRowsVisible():Unit=runBlocking {
        val id=notes.insertNote(Note(title="restore",isDeleted=true,deletionDate=1));val future=java.time.Instant.now().epochSecond+3600
        val upcoming=reminders.insert(Reminder("future",id,future));val overdue=reminders.insert(Reminder("overdue",id,1))
        val before=db.reminderDao.getAll().first();notes.restoreNotes(requireNotNull(notes.getById(id).first()));manager.reconcile(force=true)
        assertEquals(before,db.reminderDao.getAll().first());assertNotNull(db.reminderDao.getById(overdue).first())
        assertEquals(listOf(future*1000),alarms.scheduledAlarms.map{it.triggerAtTime});assertEquals(listOf(upcoming),db.reminderDao.alarmStates().map{it.id})
    }
    @Test fun restoreGapRejectsOldQueuedOverdueBroadcastAndRetainsItsRow():Unit=runBlocking {
        val id=notes.insertNote(Note(title="gap"));val rid=reminders.insert(Reminder("overdue",id,1,alarmFingerprint="original"));val row=requireNotNull(reminders.getById(rid).first())
        manager.schedule(rid,1,id,row.name,row.alarmFingerprint) // Owned OS-shadow queued-old-event fixture.
        db.reminderDao.appliedAlarm(org.qosp.notes.data.model.ReminderAlarmState(rid,id,1,row.name,row.alarmFingerprint))
        notes.trashNodusNote(notes.observeNodusNoteTarget(requireNotNull(notes.getById(id).first())))
        notes.restoreNodusNote(notes.observeNodusNoteTarget(requireNotNull(notes.getById(id).first())))
        assertTrue(db.reminderDao.alarmStates().isEmpty()) // Proven commit, BEFORE reconciliation.
        manager.sendNotification(rid,id,1,row.name,row.alarmFingerprint)
        assertEquals(row,reminders.getById(rid).first())
        assertTrue(Shadows.shadowOf(context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).allNotifications.isEmpty())
        manager.reconcile(force=true);assertTrue(alarms.scheduledAlarms.isEmpty());assertEquals(row,reminders.getById(rid).first())
    }
    @Test fun forceRecoveryAfterCommitRearmsOnlyFutureWithOriginalReminderIdentity():Unit=runBlocking {
        val id=notes.insertNote(Note(title="future"));val rid=reminders.insert(Reminder("future",id,java.time.Instant.now().epochSecond+3600,alarmFingerprint="same"));val before=requireNotNull(reminders.getById(rid).first())
        manager.reconcile(force=true);assertEquals(1,alarms.scheduledAlarms.size)
        notes.trashNodusNote(notes.observeNodusNoteTarget(requireNotNull(notes.getById(id).first())));manager.reconcile(force=true)
        assertTrue(alarms.scheduledAlarms.isEmpty());assertEquals(before,reminders.getById(rid).first())
        notes.restoreNodusNote(notes.observeNodusNoteTarget(requireNotNull(notes.getById(id).first())))
        assertTrue(db.reminderDao.alarmStates().isEmpty()) // Simulated cancellation after SQL, no invented success.
        val worker=org.qosp.notes.components.workers.ReminderReconcileWorker(context,mockk(relaxed=true),manager)
        assertEquals(androidx.work.ListenableWorker.Result.success(),worker.doWork());assertEquals(1,alarms.scheduledAlarms.size)
        assertEquals(before,reminders.getById(rid).first());assertEquals(rid,db.reminderDao.alarmStates().single().id)
    }
    @Test fun captureFailureLeavesPreviouslyAppliedAlarmAndLedgerIntact() {
        var escaped:android.database.sqlite.SQLiteException?=null
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            val id=notes.insertNote(Note(title="failure"));reminders.insert(Reminder("future",id,java.time.Instant.now().epochSecond+3600));manager.reconcile(force=true)
            val before=requireNotNull(notes.getById(id).first());val applied=db.reminderDao.alarmStates();val scheduled=alarms.scheduledAlarms.map{it.triggerAtTime};val captures=db.nodusDao.captures("c")
            val entered=CompletableDeferred<Job>();val release=CompletableDeferred<Unit>()
            val wrapper=object:NoteRepository by notes {override suspend fun trashNodusNote(target:NodusNoteTarget){entered.complete(currentCoroutineContext()[Job]!!);release.await();notes.trashNodusNote(target)}}
            val model=ActivityViewModel(wrapper,NotebookRepository(db.notebookDao,notes,bridge),prefs,reminders,manager,mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true)).also{activity=it}
            prefs.set(NoteDeletionTime.WEEK)
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_lifecycle_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
            try{
                model.deleteNotes(before);val job=withTimeout(5000){entered.await()};release.complete(Unit);withTimeout(5000){job.join()}
                assertEquals(before,notes.getById(id).first());assertEquals(applied,db.reminderDao.alarmStates());assertEquals(scheduled,alarms.scheduledAlarms.map{it.triggerAtTime});assertEquals(captures,db.nodusDao.captures("c"))
            }finally{release.complete(Unit);db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_lifecycle_capture")}
        }}}catch(error:android.database.sqlite.SQLiteException){escaped=error}
        assertNotNull(escaped) // Existing uncaught callback failure, never a claimed successful delete.
    }
    @Test fun automaticDeletionRechecksRestoredRowsAndNewlyMappedLifetimesInsideTransaction():Unit=runBlocking {
        db.nodusDao.putIntegration(db.nodusDao.integration()!!.copy(activeConnectionId=null)) // Isolated inactive/no-checkpoint fixture.
        val restoredId=db.noteDao.insertNodusPreservingText(Note(title="restored",isDeleted=true,deletionDate=1).toEntity());val stale=requireNotNull(notes.getById(restoredId).first())
        assertTrue(bridge.cleanupEligible(restoredId));db.noteDao.patchNodusLifecycle(restoredId,false,null)
        notes.deleteAutomaticNotes(stale);assertFalse(requireNotNull(notes.getById(restoredId).first()).isDeleted)
        db.noteDao.patchNodusLifecycle(restoredId,true,java.time.Instant.now().epochSecond)
        val newlyTrashed=notes.getById(restoredId).first();notes.deleteAutomaticNotes(stale);assertEquals(newlyTrashed,notes.getById(restoredId).first())
        val mappedId=db.noteDao.insertNodusPreservingText(Note(title="mapped",isDeleted=true,deletionDate=1).toEntity());val candidate=requireNotNull(notes.getById(mappedId).first())
        assertTrue(bridge.cleanupEligible(mappedId))
        db.nodusDao.addMappings("c",listOf(NodusMapping("c","cleaner-map",NodusResourceType.NOTE,"","cleaner-wire","cleaner-key",mappedId)))
        notes.deleteAutomaticNotes(candidate);assertEquals(candidate,notes.getById(mappedId).first())
    }
    @Test fun pausedPrivateCycleEnrollsCurrentGraphUnderNewRootWithoutReplayingOldUnknown():Unit=runBlocking {
        val id=notes.insertNote(Note(title="current",content="exact source",creationDate=100,modifiedDate=200))
        val bytes=NodusByteStore(File(dir,"bytes"),publish={from,to->Files.createLink(to.toPath(),from.toPath());Unit},syncDirectory={})
        val http=FakeNodusTransport();val binary=object:NodusBinaryTransport {
            override suspend fun upload(configuration:NodusConfiguration,operation:NodusOutbox,source:File):NodusHttpResult=error("no network")
            override suspend fun download(configuration:NodusConfiguration,blobId:String):NodusDownload=error("no network")
        }
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        val compiler=NodusCaptureCompiler(db,bridge,NodusAttachments(db,"c",{config},bytes,http,binary))
        compiler.compile(100)
        val oldRoot=requireNotNull(db.nodusDao.mappingByLocalRow("c",NodusResourceType.NOTE,id));val old=db.nodusDao.operations("c").single()
        db.nodusDao.markAttempt("c",old.operationId);db.nodusDao.recordOutcome(NodusEvidence("c","cycle-unknown",old.operationId,"epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"manual:fixture_unknown"))
        val frozen=requireNotNull(db.nodusDao.outbox("c",old.operationId));bridge.deactivate()
        notes.setNodusNoteLocality(notes.observeNodusNoteTarget(requireNotNull(notes.getById(id).first())),true)
        notes.setNodusNoteLocality(notes.observeNodusNoteTarget(requireNotNull(notes.getById(id).first())),false)
        bridge.activate("c");compiler.compile(100)
        val root=requireNotNull(db.nodusDao.mappingByLocalRow("c",NodusResourceType.NOTE,id));assertNotEquals(oldRoot.wireId,root.wireId);assertTrue(db.nodusDao.mapping("c",oldRoot.mappingId)!!.localRowDetached)
        val retained=requireNotNull(db.nodusDao.outbox("c",old.operationId));assertEquals(frozen.copy(body=null),retained.copy(body=null));assertArrayEquals(frozen.body,retained.body)
        assertEquals("exact source",notes.getById(id).first()!!.content);assertTrue(http.sent.isEmpty());assertTrue(http.gets.isEmpty())
        val purged=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(id=root.wireId,revision="2",state=NoteState.PURGED,items=emptyList(),attachments=emptyList(),reminders=emptyList(),primaryReminderId=null,tagIds=emptyList(),notebookId=null)
        db.nodusDao.storePage("c",NodusStream.CHANGES,"0",null,"2","2",false,listOf(NodusSnapshot("c",NodusResourceType.NOTE,root.wireId,"2",NodusJson.encode(V2Note.serializer(),purged).toByteArray(),true)),emptyList())
        db.noteDao.patchNodusLifecycle(id,true,1)
        val target=notes.observeNodusNoteTarget(requireNotNull(notes.getById(id).first()))
        assertEquals("nodus_note_purged",runCatching{notes.restoreNodusNote(target)}.exceptionOrNull()?.message)
        assertTrue(notes.getById(id).first()!!.isDeleted);assertEquals("exact source",notes.getById(id).first()!!.content)
    }
    @Test fun olderPendingGraphMustNotAcquireNewLifetimeAcrossPrivateCycleAtCompileBudget():Unit=runBlocking {
        val id=notes.insertNote(Note(title="original root",content="original source",creationDate=100,modifiedDate=200))
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        val bytes=NodusByteStore(File(dir,"old-capture-bytes"),publish={from,to->Files.createLink(to.toPath(),from.toPath());Unit},syncDirectory={})
        val http=FakeNodusTransport();val binary=object:NodusBinaryTransport {
            override suspend fun upload(configuration:NodusConfiguration,operation:NodusOutbox,source:File):NodusHttpResult=error("no network")
            override suspend fun download(configuration:NodusConfiguration,blobId:String):NodusDownload=error("no network")
        }
        val compiler=NodusCaptureCompiler(db,bridge,NodusAttachments(db,"c",{config},bytes,http,binary))
        compiler.compile(100)
        val originalRoot=requireNotNull(db.nodusDao.mappingByLocalRow("c",NodusResourceType.NOTE,id))
        val originalOp=db.nodusDao.operations("c").single()
        db.nodusDao.markAttempt("c",originalOp.operationId)
        db.nodusDao.recordOutcome(NodusEvidence("c","history-unknown",originalOp.operationId,"epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"manual:fixture_unknown"))
        val frozen=requireNotNull(db.nodusDao.outbox("c",originalOp.operationId));assertEquals(NodusOutboxState.UNKNOWN,frozen.state)
        val older="OLDER pending shared edit \uFEFF\u0000"
        val current="CURRENT complete own note \uFEFFe\u0301\r\n\u0000tail  "
        notes.patchEditorText(id,content=older)
        val oldCapture=db.nodusDao.pendingCaptures("c",100).single()
        notes.setNodusNoteLocality(notes.observeNodusNoteTarget(requireNotNull(notes.getById(id).first())),true)
        notes.patchEditorText(id,content=current)
        notes.setNodusNoteLocality(notes.observeNodusNoteTarget(requireNotNull(notes.getById(id).first())),false)
        val currentRow=requireNotNull(notes.getById(id).first())
        assertEquals(current,currentRow.content);assertFalse(currentRow.isLocalOnly)
        assertTrue(db.nodusDao.mapping("c",originalRoot.mappingId)!!.localRowDetached)
        val plannedCurrent=requireNotNull(db.nodusDao.mappingByLocalRow("c",NodusResourceType.NOTE,id))
        assertNotEquals(originalRoot.wireId,plannedCurrent.wireId)
        val rootsBeforeOldCompile=db.nodusDao.mappings("c").filter{it.resourceType==NodusResourceType.NOTE}
        val operationsBeforeOldCompile=db.nodusDao.operations("c")
        assertTrue(db.nodusDao.pendingCaptures("c",100).size>1)
        compiler.compile(limit=1) // Deliberately do NOT reach later private/current-graph captures.
        val captureState=db.nodusDao.captures("c").single{it.id==oldCapture.id}.state
        val newRoots=db.nodusDao.mappings("c").filter{it.resourceType==NodusResourceType.NOTE && it.mappingId!=originalRoot.mappingId}
        val allocated=db.nodusDao.mappingByLocalRow("c",NodusResourceType.NOTE,id)
        val newOps=db.nodusDao.operations("c").filter{it.operationId!=frozen.operationId}
        val bodies=newOps.filter{it.method=="PUT"}.map{NodusJson.decode(V2CreateNote.serializer(),requireNotNull(it.body).toString(Charsets.UTF_8))}
        val operationsAfterOldCompile=db.nodusDao.operations("c")
        assertEquals(operationsBeforeOldCompile.map{it.copy(body=null)},operationsAfterOldCompile.map{it.copy(body=null)})
        operationsBeforeOldCompile.zip(operationsAfterOldCompile).forEach{(before,after)->assertArrayEquals(before.body,after.body)}
        assertEquals(rootsBeforeOldCompile,db.nodusDao.mappings("c").filter{it.resourceType==NodusResourceType.NOTE})
        assertEquals(currentRow,notes.getById(id).first()) // Compiler did not overwrite the CURRENT local note.
        val progress=NodusCoordinator(db,"c",{config},http,bytes).drain(maxOperations=4,maxExaminedRows=20)
        val retained=requireNotNull(db.nodusDao.outbox("c",frozen.operationId))
        assertEquals(frozen.copy(body=null),retained.copy(body=null));assertArrayEquals(frozen.body,retained.body)
        assertTrue(http.sent.none{it.operationId==frozen.operationId});assertEquals(currentRow,notes.getById(id).first())
        fun hex(value:String)=value.toByteArray(Charsets.UTF_8).joinToString(""){"%02X".format(it.toInt() and 255)}
        println("OLD_CAPTURE_BUDGET capture=${oldCapture.id} state=$captureState original_root=${originalRoot.mappingId}/${originalRoot.wireId} original_unknown=${frozen.operationId} allocated_root=${allocated?.mappingId}/${allocated?.wireId} allocated_row=${allocated?.localRowId} new_operations=${newOps.map{it.operationId to it.path}} proposed_text_utf8=${bodies.map{hex((it.text as WireField.Present).value)}} current_text_utf8=${hex(current)} pending_captures=${db.nodusDao.pendingCaptures("c",100).map{it.id}} fake_sent=${http.sent.map{it.operationId to it.path}} completed=${progress.completedRequests} original_unknown_retained=true current_local_note_unchanged=true")
        assertTrue("An OLD pending graph must not allocate/send a NEW NOTE lifetime before the explicit CURRENT-graph enrollment",newRoots==listOf(plannedCurrent) && allocated==plannedCurrent && newOps.none{it.mappingId==plannedCurrent.mappingId} && http.sent.isEmpty())
        compiler.compile(limit=1) // The older PRIVATE capture must not detach the newer planned root.
        assertEquals(plannedCurrent,db.nodusDao.mappingByLocalRow("c",NodusResourceType.NOTE,id))
        assertTrue(db.nodusDao.operations("c").none{it.mappingId==plannedCurrent.mappingId})
        compiler.compile(100)
        val currentCreates=db.nodusDao.operations("c").filter{it.mappingId==plannedCurrent.mappingId && it.method=="PUT"}
        val currentCreate=currentCreates.single()
        val enrolled=NodusJson.decode(V2CreateNote.serializer(),requireNotNull(currentCreate.body).toString(Charsets.UTF_8))
        assertEquals(WireField.Present(current),enrolled.text)
        assertEquals(WireField.Present(currentRow.title),enrolled.title)
        assertEquals(currentRow,notes.getById(id).first())
        val currentProgress=NodusCoordinator(db,"c",{config},http,bytes).drain(maxOperations=4,maxExaminedRows=20)
        assertEquals(1,currentProgress.completedRequests)
        assertEquals(listOf(currentCreate.operationId),http.sent.map{it.operationId})
        val originalAfter=requireNotNull(db.nodusDao.outbox("c",frozen.operationId))
        assertEquals(frozen.copy(body=null),originalAfter.copy(body=null));assertArrayEquals(frozen.body,originalAfter.body)
        assertEquals(plannedCurrent,db.nodusDao.mappingByLocalRow("c",NodusResourceType.NOTE,id))
        assertEquals(currentRow,notes.getById(id).first())
        println("CURRENT_ENROLLMENT root=${plannedCurrent.mappingId}/${plannedCurrent.wireId} create=${currentCreate.operationId} current_text_utf8=${hex(current)} fake_sent=${http.sent.map{it.operationId to it.path}} original_unknown_retained=true current_local_note_unchanged=true")
    }
    @Test fun withdrawnNeverCompiledEnrollmentCannotPrecedeCurrentEnrollmentAfterReopen():Unit=runBlocking {
        val id=notes.insertNote(Note(title="never compiled",content="OLD unmaterialized source",creationDate=100,modifiedDate=200))
        val oldRoot=requireNotNull(db.nodusDao.mappingByLocalRow("c",NodusResourceType.NOTE,id))
        val oldCapture=db.nodusDao.pendingCaptures("c",100).single()
        notes.setNodusNoteLocality(notes.observeNodusNoteTarget(requireNotNull(notes.getById(id).first())),true)
        val current="CURRENT unmaterialized replacement \uFEFFe\u0301\r\n\u0000tail  "
        notes.patchEditorText(id,content=current)
        notes.replaceEditorTasks(id,listOf(org.qosp.notes.data.model.NoteTask(7,"CURRENT inactive task",true)))
        reminders.insert(Reminder("CURRENT reminder",id,946684900,alarmFingerprint="retained-current-intent"))
        notes.setNodusNoteLocality(notes.observeNodusNoteTarget(requireNotNull(notes.getById(id).first())),false)
        val currentRow=requireNotNull(notes.getById(id).first())
        val plannedCurrent=requireNotNull(db.nodusDao.mappingByLocalRow("c",NodusResourceType.NOTE,id))
        assertNotEquals(oldRoot.wireId,plannedCurrent.wireId)
        assertTrue(db.nodusDao.mapping("c",oldRoot.mappingId)!!.localRowDetached)
        assertTrue(db.nodusDao.operations("c").isEmpty())
        db.close()
        db=Room.databaseBuilder(context,AppDatabase::class.java,File(dir,"notes.db").path).allowMainThreadQueries().build()
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        bridge=NodusAppBridge(db,{selected}){config}
        assertEquals(plannedCurrent,db.nodusDao.mappingByLocalRow("c",NodusResourceType.NOTE,id))
        val bytes=NodusByteStore(File(dir,"never-compiled-bytes"),publish={from,to->Files.createLink(to.toPath(),from.toPath());Unit},syncDirectory={})
        val http=FakeNodusTransport();val binary=object:NodusBinaryTransport {
            override suspend fun upload(configuration:NodusConfiguration,operation:NodusOutbox,source:File):NodusHttpResult=error("no network")
            override suspend fun download(configuration:NodusConfiguration,blobId:String):NodusDownload=error("no network")
        }
        val compiler=NodusCaptureCompiler(db,bridge,NodusAttachments(db,"c",{config},bytes,http,binary))
        compiler.compile(1)
        val withdrawn=db.nodusDao.captures("c").single{it.id==oldCapture.id}
        assertEquals("WITHDRAWN",withdrawn.state)
        assertEquals("",withdrawn.beforeBody);assertEquals("",withdrawn.afterBody);assertEquals("[]",withdrawn.removedReminders)
        assertTrue(db.nodusDao.operations("c").isEmpty());assertEquals(plannedCurrent,db.nodusDao.mappingByLocalRow("c",NodusResourceType.NOTE,id))
        compiler.compile(1) // Older private work cannot detach the reserved newer lifetime.
        assertTrue(db.nodusDao.operations("c").isEmpty());assertEquals(plannedCurrent,db.nodusDao.mappingByLocalRow("c",NodusResourceType.NOTE,id))
        compiler.compile(100)
        val create=db.nodusDao.operations("c").single()
        assertEquals(plannedCurrent.mappingId,create.mappingId);assertEquals("PUT",create.method)
        val body=requireNotNull(create.body).toString(Charsets.UTF_8)
        val enrolled=NodusJson.decode(V2CreateNote.serializer(),body)
        assertEquals(WireField.Present(current),enrolled.text)
        assertTrue(body.contains("CURRENT inactive task"));assertTrue(body.contains("CURRENT reminder"))
        assertEquals(currentRow,db.noteDao.getById(id).first())
        assertEquals(2,db.nodusDao.mappings("c").count{it.resourceType==NodusResourceType.NOTE})
        compiler.compile(100);assertEquals(listOf(create.operationId),db.nodusDao.operations("c").map{it.operationId})
        val progress=NodusCoordinator(db,"c",{config},http,bytes).drain(maxOperations=4,maxExaminedRows=20)
        assertEquals(1,progress.completedRequests);assertEquals(listOf(create.operationId),http.sent.map{it.operationId})
        assertEquals(currentRow,db.noteDao.getById(id).first())
        println("WITHDRAWN_UNCOMPILED old_root=${oldRoot.mappingId}/${oldRoot.wireId} current_root=${plannedCurrent.mappingId}/${plannedCurrent.wireId} create=${create.operationId} original_capture_retained=true current_graph_unchanged=true reopened=true fake_sent=${http.sent.map{it.path}}")
    }
    @Test fun legacyEntryProviderFlipMustRecoverKeptFutureAlarmThroughNormalSyncCallback() {
        var escaped:IllegalStateException?=null
        var cancelledLedger:List<org.qosp.notes.data.model.ReminderAlarmState>?=null
        var normalDates:List<Long>?=null
        var expectedDate=0L
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            val id=notes.insertNote(Note(title="legacy entry N0",content="original source",creationDate=100,modifiedDate=200))
            val future=java.time.Instant.now().epochSecond+3600;expectedDate=future*1000
            val rid=reminders.insert(Reminder("kept future intent",id,future))
            val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
            val bytes=NodusByteStore(File(dir,"legacy-cancel-bytes"),publish={from,to->Files.createLink(to.toPath(),from.toPath());Unit},syncDirectory={})
            val http=FakeNodusTransport();val binary=object:NodusBinaryTransport {
                override suspend fun upload(configuration:NodusConfiguration,operation:NodusOutbox,source:File):NodusHttpResult=error("no network")
                override suspend fun download(configuration:NodusConfiguration,blobId:String):NodusDownload=error("no network")
            }
            NodusCaptureCompiler(db,bridge,NodusAttachments(db,"c",{config},bytes,http,binary)).compile(100)
            val original=db.nodusDao.operations("c").first{it.method=="PUT"}
            db.nodusDao.markAttempt("c",original.operationId)
            db.nodusDao.recordOutcome(NodusEvidence("c","legacy-cancel-unknown",original.operationId,"epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"manual:fixture_unknown"))
            val frozen=db.nodusDao.operations("c");assertTrue(frozen.any{it.state==NodusOutboxState.UNKNOWN})
            suspend fun retained(){
                val actual=db.nodusDao.operations("c")
                assertEquals(frozen.map{it.copy(body=null)},actual.map{it.copy(body=null)})
                frozen.zip(actual).forEach{(before,after)->assertArrayEquals(before.body,after.body)}
            }
            manager.reconcile(force=true)
            val reminderBefore=requireNotNull(reminders.getById(rid).first());val appliedBefore=db.reminderDao.alarmStates()
            assertEquals(listOf(expectedDate),alarms.scheduledAlarms.map{it.triggerAtTime})
            // Existing retry guard permits the REAL service's normal callback, then prevents all network/compiler work.
            db.nodusDao.putIntegration(db.nodusDao.integration()!!.copy(retryAtMillis=expectedDate))
            prefs.set(CloudService.NEXTCLOUD);selected=false;prefs.set(NoteDeletionTime.WEEK)
            val observed=requireNotNull(notes.getById(id).first())
            val entered=CompletableDeferred<Job>();val release=CompletableDeferred<Unit>()
            val wrapper=object:NoteRepository by notes {
                override suspend fun moveNotesToBin(vararg notes:Note,sync:Boolean,expectedStorage:Boolean?){
                    assertEquals(false,expectedStorage);assertEquals(listOf(observed),notes.toList())
                    entered.complete(currentCoroutineContext()[Job]!!);release.await()
                    this@NodusLifecycleAlarmPolicyTest.notes.moveNotesToBin(*notes,sync=sync,expectedStorage=expectedStorage)
                }
            }
            val model=ActivityViewModel(wrapper,NotebookRepository(db.notebookDao,notes,bridge),prefs,reminders,manager,mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true)).also{activity=it}
            try{
                model.deleteNotes(observed);val job=withTimeout(5000){entered.await()}
                assertTrue(alarms.scheduledAlarms.isEmpty());assertFalse(manager.isReminderSet(rid,id))
                cancelledLedger=db.reminderDao.alarmStates()
                prefs.set(CloudService.NODUS);selected=true
                notes.patchEditorText(id,title="CURRENT N1",content="\uFEFFCURRENT kept source\r\n\u0000tail  ")
                notes.patchEditorColor(id,org.qosp.notes.data.model.NoteColor.Purple)
                val current=requireNotNull(notes.getById(id).first());val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
                assertEquals(reminderBefore,reminders.getById(rid).first()) // No fingerprint/date change to mask stale APPLIED accounting.
                release.complete(Unit);withTimeout(5000){job.join()}
                assertEquals(current,notes.getById(id).first());assertFalse(current.isDeleted)
                assertEquals(reminderBefore,reminders.getById(rid).first());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());retained()
                val service=NodusSyncService(db,bridge,{config},bytes,http,binary,{error("no source IO")},reconcileReminders={manager.reconcile()})
                val execution=service.run()
                assertEquals(expectedDate,execution.retryAtMillis)
                normalDates=alarms.scheduledAlarms.map{it.triggerAtTime}
                assertEquals(appliedBefore,db.reminderDao.alarmStates())
                assertEquals(current,notes.getById(id).first());assertEquals(reminderBefore,reminders.getById(rid).first());assertEquals(captures,db.nodusDao.captures("c"));retained()
                assertTrue(http.sent.isEmpty());assertTrue(http.gets.isEmpty())
                // The existing restart worker is already forced; it recovers even before this accounting correction.
                val worker=org.qosp.notes.components.workers.ReminderReconcileWorker(context,mockk(relaxed=true),manager)
                assertEquals(androidx.work.ListenableWorker.Result.success(),worker.doWork())
                assertEquals(listOf(expectedDate),alarms.scheduledAlarms.map{it.triggerAtTime});assertEquals(appliedBefore,db.reminderDao.alarmStates())
                assertEquals(current,notes.getById(id).first());assertEquals(reminderBefore,reminders.getById(rid).first());retained()
                println("LEGACY_CANCEL_PROVIDER_FLIP cancelled_applied=$cancelledLedger normal_callback_alarm_dates=$normalDates expected=$expectedDate forced_worker_recovers=true current_note_reminder_and_unknown_unchanged=true")
            }finally{release.complete(Unit)}
        }}}catch(error:IllegalStateException){escaped=error}
        assertEquals("nodus_storage_selection_changed",escaped?.message) // Original uncaught callback policy, not invented SQL success.
        assertTrue("Cancelled alarms need cleared APPLIED accounting so the ordinary default-false sync callback restores kept intent",cancelledLedger?.isEmpty()==true && normalDates==listOf(expectedDate))
    }
    @Test fun ledgerInvalidationFailureMustLeaveScheduledAlarmAndIntentUntouched():Unit=runBlocking {
        val id=notes.insertNote(Note(title="cancel ledger failure",content="\uFEFFkept source",creationDate=100,modifiedDate=200))
        val future=java.time.Instant.now().epochSecond+3600;val rid=reminders.insert(Reminder("kept",id,future))
        manager.reconcile(force=true)
        val current=requireNotNull(notes.getById(id).first());val reminder=requireNotNull(reminders.getById(rid).first())
        val applied=db.reminderDao.alarmStates();val dates=alarms.scheduledAlarms.map{it.triggerAtTime};val captures=db.nodusDao.captures("c")
        var failure:Throwable?=null
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_cancel_ledger BEFORE DELETE ON reminder_alarm_state BEGIN SELECT RAISE(ABORT,'synthetic cancel ledger failure'); END")
        try{failure=runCatching{manager.cancelAllRemindersForNote(id)}.exceptionOrNull()}
        finally{db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_cancel_ledger")}
        assertEquals(current,notes.getById(id).first());assertEquals(reminder,reminders.getById(rid).first())
        assertEquals(applied,db.reminderDao.alarmStates());assertEquals(captures,db.nodusDao.captures("c"))
        println("CANCEL_LEDGER_FAILURE failure=${failure?.javaClass?.simpleName} before_dates=$dates after_dates=${alarms.scheduledAlarms.map{it.triggerAtTime}} intent_and_ledger_unchanged=true")
        assertTrue("A ledger invalidation failure must escape BEFORE any OS alarm cancellation",failure is android.database.sqlite.SQLiteException && dates==alarms.scheduledAlarms.map{it.triggerAtTime} && manager.isReminderSet(rid,id))
    }
    @Test fun matchingDueDeliveryClaimsLedgerOnceButRetainsReminderIntentAndIdentity():Unit=runBlocking {
        val notifications=context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        notifications.createNotificationChannel(android.app.NotificationChannel(org.qosp.notes.App.REMINDERS_CHANNEL_ID,"Host reminder fixture",android.app.NotificationManager.IMPORTANCE_DEFAULT))
        Shadows.shadowOf(context.packageManager).addOrUpdateActivity(android.content.pm.ActivityInfo().apply {
            packageName=context.packageName;name=org.qosp.notes.ui.MainActivity::class.java.name;applicationInfo=context.applicationInfo
        }) // Manifest.NONE fixture only; actual notification/deep-link path remains production code.
        val noteId=notes.insertNote(Note(title="retained due intent"));val due=java.time.Instant.now().epochSecond-1
        val id=reminders.insert(Reminder("deliver once",noteId,due,alarmFingerprint="original-delivery-fingerprint"))
        val original=requireNotNull(reminders.getById(id).first())
        db.reminderDao.appliedAlarm(org.qosp.notes.data.model.ReminderAlarmState(id,noteId,due,original.name,original.alarmFingerprint)) // Previously scheduled, now due.
        manager.sendNotification(id,noteId,due,original.name,original.alarmFingerprint)
        val shadow=Shadows.shadowOf(notifications);val first=shadow.getNotification(id.toInt())
        assertNotNull("Matching live+APPLIED delivery must execute the real positive notification path",first)
        assertEquals(1,shadow.allNotifications.size);assertTrue(db.reminderDao.alarmStates().isEmpty())
        manager.sendNotification(id,noteId,due,original.name,original.alarmFingerprint)
        assertSame("Duplicate broadcast must not replace/post another notification",first,shadow.getNotification(id.toInt()))
        manager.reconcile(force=true)
        assertTrue(db.reminderDao.alarmStates().isEmpty());assertTrue(alarms.scheduledAlarms.isEmpty())
        assertEquals("Delivery/startup/expiry must retain original reminder row, ID, fields and fingerprint",original,reminders.getById(id).first())
        assertEquals(listOf(original),notes.getById(noteId).first()!!.reminders)
    }
    @Test fun legacyStillConsumesExpiredAndHonorsInstantDeleteWithItsOldCleanup():Unit=runBlocking {
        val id=notes.insertNote(Note(title="legacy",content="source"));val old=reminders.insert(Reminder("expired",id,1));reminders.insert(Reminder("future",id,java.time.Instant.now().epochSecond+3600))
        selected=false;prefs.set(CloudService.NEXTCLOUD);prefs.set(NoteDeletionTime.INSTANTLY)
        manager.rescheduleAll();assertNull(reminders.getById(old).first());assertEquals(1,alarms.scheduledAlarms.size)
        val media=mockk<org.qosp.notes.components.MediaStorageManager>(relaxed=true)
        val model=ActivityViewModel(notes,NotebookRepository(db.notebookDao,notes,bridge),prefs,reminders,manager,mockk(relaxed=true),media,SyncScope(background),mockk(relaxed=true)).also{activity=it}
        val existing=model.viewModelScope.coroutineContext[Job]!!.children.toSet();model.deleteNotes(requireNotNull(notes.getById(id).first()))
        withTimeout(5000){while(model.viewModelScope.coroutineContext[Job]!!.children.any{it !in existing})delay(5)}
        assertNull(notes.getById(id).first());assertTrue(alarms.scheduledAlarms.isEmpty());coVerify(exactly=1){media.cleanUpStorage()}
    }
    @Test fun instantlyPreferenceCannotPermanentlyDeleteNodusNote():Unit=runBlocking {
        val id=notes.insertNote(Note(title="keep",content="raw",modifiedDate=200));val reminder=reminders.insert(Reminder("future",id,java.time.Instant.now().epochSecond+3600));val before=requireNotNull(notes.getById(id).first())
        prefs.set(NoteDeletionTime.INSTANTLY)
        val model=ActivityViewModel(notes,NotebookRepository(db.notebookDao,notes,bridge),prefs,reminders,manager,mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true)).also{activity=it}
        val existing=model.viewModelScope.coroutineContext[Job]!!.children.toSet();model.deleteNotes(before)
        withTimeout(5000){while(model.viewModelScope.coroutineContext[Job]!!.children.any{it !in existing})delay(5)}
        val after=notes.getById(id).first();assertNotNull("Nodus normal delete must keep row in Trash regardless of legacy INSTANTLY preference",after)
        assertTrue(after!!.isDeleted);assertEquals(before.copy(isDeleted=true,deletionDate=after.deletionDate),after)
        assertNotNull(db.reminderDao.getById(reminder).first());assertTrue(alarms.scheduledAlarms.isEmpty())
    }
}
