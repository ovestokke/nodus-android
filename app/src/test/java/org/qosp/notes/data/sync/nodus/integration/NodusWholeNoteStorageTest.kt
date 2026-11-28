package org.qosp.notes.data.sync.nodus.integration

import androidx.room.Room
import androidx.room.withTransaction
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import androidx.lifecycle.viewModelScope
import org.qosp.notes.ui.ActivityViewModel
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.PreferenceRepository
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.*
import org.qosp.notes.data.model.Reminder
import org.qosp.notes.data.model.NoteColor
import org.qosp.notes.data.repo.*
import org.qosp.notes.data.sync.core.*
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.NodusDraft
import org.qosp.notes.data.sync.nodus.engine.decodeDraft
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.di.SyncScope
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusWholeNoteStorageTest {
    private lateinit var db:AppDatabase
    private lateinit var directory:File
    private lateinit var bridge:NodusAppBridge
    private lateinit var notes:NoteRepositoryImpl
    private lateinit var scope:CoroutineScope
    @Volatile private var selected=true
    private var selectionRead:suspend()->Boolean={selected}
    private val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
    private val raw="\uFEFF\uFEFFe\u0301 🌲\r\n\t\u0000tail\u0000"
    @Before fun setup():Unit=runBlocking {
        directory=Files.createTempDirectory("nodus-whole-note-unit").toFile()
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(directory,"db").path).allowMainThreadQueries().build()
        scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        bridge=NodusAppBridge(db,{selectionRead()}){config}
        val backend=mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing} returns false}
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,backend,mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),bridge)
        db.nodusDao.createConnection(NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="realm-fixture"))
        bridge.activate("c")
    }
    @After fun cleanup(){scope.cancel();db.close();directory.deleteRecursively()}
    private suspend fun row(id:Long)=db.noteDao.getById(id).first()!!
    private suspend fun failure(block:suspend()->Unit):Exception {
        try {block()}catch(e:Exception){return e};throw AssertionError("expected failure")
    }
    private suspend fun retainPrepared(id:Long):NodusOutbox {
        // Synthetic, validated PREPARED fixture; never sent or treated as accepted.
        val root=db.nodusDao.existingRootFixture(id,"retained-map-$id","retained-$id","retained-key-$id")
        val mapping=root.mappingId;val wire=root.wireId;val intent="retained-intent-$id";val request="retained-request-$id"
        val body=NodusJson.encode(V2EditNote.serializer(),V2EditNote("device",request,"1",title=WireField.Present("retained title"),text=WireField.Present("retained source"))).toByteArray()
        val draft=NodusDraft("PATCH","/api/v2/notes/$wire",body,"device",request,"epoch",null)
        db.nodusDao.recordLocalChange("c",mapping,0,intent,NodusJson.encode(NodusDraft.serializer(),draft).toByteArray())
        assertArrayEquals(body,decodeDraft(requireNotNull(db.nodusDao.intent("c",intent))).body)
        val frozen=NodusOutbox("c","retained-operation-$id",intent,mapping,1,"v2","PATCH","/api/v2/notes/$wire","application/json",body,null,null,null,"device",request,"epoch",NodusOutboxState.PREPARED)
        db.nodusDao.prepare(frozen)
        return frozen
    }
    private suspend fun assertRetained(frozen:NodusOutbox) {
        val actual=requireNotNull(db.nodusDao.outbox("c",frozen.operationId))
        assertEquals(frozen.copy(body=null),actual.copy(body=null));assertArrayEquals(frozen.body,actual.body)
    }
    private suspend fun operationSignatures()=db.nodusDao.operations("c").map{it.copy(body=null) to it.body?.toList()}
    private fun countAudit()=db.openHelper.readableDatabase.query("SELECT count(*) FROM custom_audit").use{it.moveToFirst();it.getInt(0)}
    private suspend fun assertBlockedUnchanged(id:Long,block:suspend()->Unit) {
        val before=row(id);val captures=db.nodusDao.captures("c");val generation=db.nodusDao.integration()!!.generation
        assertEquals("nodus_note_trigger_unsupported",failure(block).message)
        assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(generation,db.nodusDao.integration()!!.generation)
        assertEquals(0,countAudit())
    }
    private suspend fun selectionChangesBetweenWriterAndBridge(from:Boolean,to:Boolean):Unit=coroutineScope {
        // Setup uses normal selected Nodus. Arm the callback only after fixture writes.
        val id=notes.insertNote(Note(title=raw,content=raw,creationDate=100,modifiedDate=101))
        val frozen=retainPrepared(id)
        val before=row(id);val captures=db.nodusDao.captures("c");val generation=db.nodusDao.integration()!!.generation
        val operations=operationSignatures()
        val proposed=before.copy(isPinned=true,taskList=listOf(NoteTask(1,"new task key",false)),attachments=listOf(Attachment(type=Attachment.Type.GENERIC,path="content://selection-fixture/new",fileName="synthetic.bin")))
        val sampled=CompletableDeferred<Unit>();val resume=CompletableDeferred<Unit>()
        val reads=mutableListOf<Boolean>();var calls=0
        selected=from
        selectionRead={
            val observed=selected;reads.add(observed)
            if(++calls==1){sampled.complete(Unit);resume.await()}
            observed // Return the original sample even if selection changed while suspended.
        }
        val mutation=async(Dispatchers.IO){runCatching{notes.updateNotes(proposed)}}
        val outcome=try {
            withTimeout(5000){sampled.await()};selected=to;resume.complete(Unit)
            withTimeout(5000){mutation.await()}
        } finally {resume.complete(Unit);mutation.cancel();selectionRead={selected}}
        val after=row(id);val capturesAfter=db.nodusDao.captures("c");val generationAfter=db.nodusDao.integration()!!.generation
        fun hex(value:String)=value.toByteArray().joinToString(""){"%02X".format(it.toInt() and 255)}
        println("selection_case=$from->$to reads=$reads title_utf8=${hex(after.title)} content_utf8=${hex(after.content)} generation_delta=${generationAfter-generation} capture_delta=${capturesAfter.size-captures.size}")
        for(original in captures)assertEquals(original,capturesAfter.single{it.id==original.id})
        for(capture in capturesAfter.filter{new->captures.none{it.id==new.id}}){
            assertEquals("c",capture.connectionId);assertEquals(config.deviceId,capture.deviceId);assertEquals(config.credentialEpoch,capture.credentialEpoch)
            val captured=Json.decodeFromString<LocalGraph>(capture.afterBody).notes.single{it.id==id}
            println("new_capture title_utf8=${hex(captured.title)} content_utf8=${hex(captured.content)} task_key=${captured.taskList.single().localKey!=null} ref_key=${captured.attachments.single().localKey!=null}")
        }
        assertEquals(operations,operationSignatures());assertRetained(frozen)
        if(outcome.isFailure){
            assertEquals(before,after);assertEquals(captures,capturesAfter);assertEquals(generation,generationAfter)
        }else{
            assertEquals(1,after.taskList.size);assertEquals(1,after.attachments.size)
            assertTrue(after.taskList.all{it.localKey!=null});assertTrue(after.attachments.all{it.localKey!=null})
            // Either a single Nodus decision (both preserving writers) or a single legacy
            // decision (both historical String writers) is coherent. One lost BOM proves
            // a mixed writer/normalizer. This intentionally does NOT require a legacy fix.
            val coherentNodus=after.title==raw && after.content==raw
            val coherentLegacy=after.title==raw.substring(2) && after.content==raw.substring(2)
            val noCapture=capturesAfter==captures && generationAfter==generation
            val captureAllowed=to && coherentNodus
            assertTrue("Mixed writer/normalizer or wrong-scope capture: reads=$reads, coherentNodus=$coherentNodus, coherentLegacy=$coherentLegacy, noCapture=$noCapture",(coherentNodus || coherentLegacy) && (noCapture || captureAllowed))
        }
    }
    @Test fun selectedNodusToLegacyCannotMixPreservingWriterWithLegacyNormalizer():Unit=runBlocking{selectionChangesBetweenWriterAndBridge(true,false)}
    @Test fun legacyToNodusCannotCaptureADegradedLegacyWriterUnderNewSelection():Unit=runBlocking{selectionChangesBetweenWriterAndBridge(false,true)}
    @Test fun queuedNodusPatchDoesNotFallThroughLegacyNormalizationAfterProviderSwitch():Unit=runBlocking {
        // Actual repository/bridge entry after a controlled dequeue, not an additional
        // native/VM scheduling claim. A Nodus-specific queued API must remain safe or reject.
        val id=db.noteDao.insert(Note(title="anchor",content="anchor",taskList=listOf(NoteTask(1,"missing key",false)),attachments=listOf(Attachment(type=Attachment.Type.GENERIC,path="content://selection-fixture/old",fileName="old.bin"))).toEntity())
        db.noteDao.patchEditorText(id,raw.toByteArray(),raw.toByteArray(),100)
        val frozen=retainPrepared(id)
        val before=row(id);val captures=db.nodusDao.captures("c");val generation=db.nodusDao.integration()!!.generation
        assertTrue(bridge.selectedForStorage())
        val queued=CompletableDeferred<Unit>();val dequeue=CompletableDeferred<Unit>()
        val pending=async(Dispatchers.IO){queued.complete(Unit);dequeue.await();runCatching{notes.patchEditorText(id,raw+"new",raw+"new")}}
        withTimeout(5000){queued.await()};selected=false;dequeue.complete(Unit)
        val result=withTimeout(5000){pending.await()};val after=row(id)
        assertEquals(captures,db.nodusDao.captures("c"));assertEquals(generation,db.nodusDao.integration()!!.generation);assertRetained(frozen)
        if(result.isFailure)assertEquals(before,after)
        else {
            fun hex(value:String)=value.toByteArray().joinToString(""){"%02X".format(it.toInt() and 255)}
            println("dequeued_patch selected=$selected title_utf8=${hex(after.title)} content_utf8=${hex(after.content)}")
            assertTrue("Nodus queued patch lost title/source across provider switch",after.title==raw+"new" && after.content==raw+"new")
        }
    }
    private suspend fun rejectRepositoryModes(from:Boolean,to:Boolean):Unit=coroutineScope {
        for(operation in listOf("insert","update","trash","restore")){
            selected=true;selectionRead={selected}
            val id=notes.insertNote(Note(title=raw,content=raw,isDeleted=operation=="restore",deletionDate=if(operation=="restore")99 else null))
            db.reminderDao.insert(Reminder("retained reminder",id,100))
            val note=row(id);val frozen=retainPrepared(id)
            val rows=notes.getAll().first().sortedBy{it.id};val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration();val operations=operationSignatures()
            val sampled=CompletableDeferred<Unit>();val resume=CompletableDeferred<Unit>();var calls=0
            selected=from
            selectionRead={val observed=selected;if(++calls==1){sampled.complete(Unit);resume.await()};observed}
            val mutation=async(Dispatchers.IO){runCatching{
                when(operation){
                    "insert"->notes.insertNote(note.copy(id=0))
                    "update"->notes.updateNotes(note.copy(isPinned=true))
                    "trash"->notes.moveNotesToBin(note)
                    "restore"->notes.restoreNotes(note)
                }
            }}
            val outcome=try {withTimeout(5000){sampled.await()};selected=to;resume.complete(Unit);withTimeout(5000){mutation.await()}}
            finally {resume.complete(Unit);mutation.cancel();selectionRead={selected}}
            assertEquals("$operation $from->$to","nodus_storage_selection_changed",outcome.exceptionOrNull()?.message)
            assertEquals(rows,notes.getAll().first().sortedBy{it.id});assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
            assertEquals(operations,operationSignatures());assertRetained(frozen)
        }
    }
    @Test fun everyRepositoryStorageChoiceRejectsNodusToLegacyBeforeWrites():Unit=runBlocking{rejectRepositoryModes(true,false)}
    @Test fun everyRepositoryStorageChoiceRejectsLegacyToNodusBeforeWrites():Unit=runBlocking{rejectRepositoryModes(false,true)}
    @Test fun expectationCannotOverrideFreshSelectionInEitherDirection():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw));val frozen=retainPrepared(id)
        val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        for(mode in listOf(false,true)){
            selected=mode;var entered=false
            val error=failure{bridge.mutate(expectedStorage=!mode){entered=true;db.noteDao.updateNodusPreservingText(before.copy(isPinned=true).toEntity())}}
            assertEquals("nodus_storage_selection_changed",error.message);assertFalse(entered)
            assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)
        }
    }
    @Test fun providerSwitchAfterVerificationKeepsSnapshotButFreshAuthorizationPreventsCapture():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw));val frozen=retainPrepared(id)
        val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        val authorizationRead=CompletableDeferred<Unit>();val resume=CompletableDeferred<Unit>();var calls=0
        selectionRead={
            // Reads one/two are repository expectation and bridge verification. Read three
            // is active()'s independent authorization read, deliberately not removed.
            if(++calls==3){authorizationRead.complete(Unit);resume.await()}
            selected
        }
        val mutation=async(Dispatchers.IO){notes.updateNotes(before.copy(isPinned=true,taskList=listOf(NoteTask(9,"new key",false)),attachments=listOf(Attachment(path="content://selection-fixture/verified"))))}
        try {withTimeout(5000){authorizationRead.await()};selected=false;resume.complete(Unit);withTimeout(5000){mutation.await()}}
        finally {resume.complete(Unit);mutation.cancel();selectionRead={selected}}
        val after=row(id)
        assertTrue(after.isPinned);assertEquals(raw,after.title);assertEquals(raw,after.content)
        assertNotNull(after.taskList.single().localKey);assertNotNull(after.attachments.single().localKey)
        assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)
    }
    @Test fun verifiedStorageExpectationDoesNotAuthorizeMismatchedCredentialConfiguration():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw));val frozen=retainPrepared(id)
        val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        val unauthorized=NodusAppBridge(db,{true}){NodusConfiguration(config.origin,"synthetic","different-epoch",config.deviceId)}
        unauthorized.mutate(expectedStorage=true){db.noteDao.updateNodusPreservingText(before.copy(isPinned=true).toEntity())}
        assertEquals(before.copy(isPinned=true),row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)
    }
    @Test fun delayedColorPatchKeepsFreshTextAndUnrelatedFieldsInRowAndCapture():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw,color=NoteColor.Purple,taskList=listOf(NoteTask(8,"inactive",true))))
        val frozen=retainPrepared(id)
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        selectionRead={if(currentCoroutineContext()[CoroutineName]?.name=="delayed-color"){entered.complete(Unit);release.await()};selected}
        val color=async(Dispatchers.IO+CoroutineName("delayed-color")){notes.patchEditorColor(id,NoteColor.Teal)}
        val title=raw+"fresh title";val content=raw+"fresh source"
        try{
            withTimeout(5000){entered.await()}
            notes.patchEditorText(id,title,content)
            db.noteDao.updateNodusPreservingText(row(id).copy(isPinned=true,screenAlwaysOn=true).toEntity())
            val tag=db.tagDao.insert(Tag("fresh tag"));db.noteTagDao.insert(NoteTagJoin(tag,id));db.reminderDao.insert(Reminder("fresh reminder",id,100))
            val before=row(id)
            release.complete(Unit);withTimeout(5000){color.await()}
            val after=row(id)
            assertEquals(before.copy(color=NoteColor.Teal,modifiedDate=after.modifiedDate),after)
            assertArrayEquals(title.toByteArray(),after.title.toByteArray());assertArrayEquals(content.toByteArray(),after.content.toByteArray())
            val storedColor=db.openHelper.readableDatabase.query("SELECT color FROM notes WHERE id=$id").use{it.moveToFirst();it.getString(0)}
            assertEquals(org.qosp.notes.data.DatabaseConverters.jsonFromColorEnum(NoteColor.Teal),storedColor)
            val capture=requireNotNull(db.nodusDao.latestCapture("c"))
            val capturedBefore=Json.decodeFromString<LocalGraph>(capture.beforeBody).notes.single{it.id==id}
            val capturedAfter=Json.decodeFromString<LocalGraph>(capture.afterBody).notes.single{it.id==id}
            assertEquals(before,capturedBefore);assertEquals(after,capturedAfter)
            assertRetained(frozen);assertNull(db.nodusDao.latestEvidence("c",frozen.operationId))
        }finally{release.complete(Unit);color.cancel();selectionRead={selected}}
    }
    @Test fun colorPatchKeepsPausedAndPrivateNodusSourceExact():Unit=runBlocking {
        val shared=notes.insertNote(Note(title=raw,content=raw))
        val private=notes.insertNote(Note(title=raw,content=raw,isLocalOnly=true))
        val beforePrivate=row(private);notes.patchEditorColor(private,NoteColor.Teal)
        assertEquals(beforePrivate.copy(color=NoteColor.Teal,modifiedDate=row(private).modifiedDate),row(private))
        bridge.deactivate()
        val captures=db.nodusDao.captures("c");val beforeShared=row(shared)
        notes.patchEditorColor(shared,NoteColor.Purple)
        assertEquals(beforeShared.copy(color=NoteColor.Purple,modifiedDate=row(shared).modifiedDate),row(shared))
        assertEquals(captures,db.nodusDao.captures("c"))
    }
    @Test fun colorPatchRejectsScopeAndMissingRowWithoutRevivalOrCapture():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw));val frozen=retainPrepared(id)
        val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        selected=false
        assertEquals("nodus_storage_selection_changed",failure{notes.patchEditorColor(id,NoteColor.Teal)}.message)
        selected=true
        assertEquals("editor_target_missing",failure{notes.patchEditorColor(999,NoteColor.Teal)}.message)
        assertTrue(failure{notes.patchEditorColor(0,NoteColor.Teal)} is IllegalArgumentException)
        assertNull(db.noteDao.getById(999).first());assertEquals(before,row(id))
        assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)
    }
    @Test fun colorPatchRejectsContentTriggerBeforeAnyWrite():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw));val frozen=retainPrepared(id)
        db.openHelper.writableDatabase.execSQL("CREATE TABLE custom_audit (value TEXT)")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER custom_color AFTER UPDATE ON notes BEGIN INSERT INTO custom_audit VALUES(NEW.content); END")
        assertBlockedUnchanged(id){notes.patchEditorColor(id,NoteColor.Teal)};assertRetained(frozen)
    }
    @Test fun colorPatchRollsBackOnOuterCaptureFailure():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw));val frozen=retainPrepared(id)
        val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_color_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        try{failure{notes.patchEditorColor(id,NoteColor.Teal)}}finally{db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_color_capture")}
        assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)
    }
    @Test fun colorPatchRejectsUnsupportedEncodingBeforeAnyWrite():Unit=runBlocking {
        val path=File(directory,"color-utf16.db")
        android.database.sqlite.SQLiteDatabase.openDatabase(path.path,null,android.database.sqlite.SQLiteDatabase.CREATE_IF_NECESSARY or android.database.sqlite.SQLiteDatabase.NO_LOCALIZED_COLLATORS).use{it.execSQL("PRAGMA encoding='UTF-16le'");it.execSQL("CREATE TABLE encoding_probe (id INTEGER)")}
        val other=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,path.path).allowMainThreadQueries().build()
        try{
            val id=other.noteDao.insert(Note(title="anchor",content="anchor").toEntity());val before=other.noteDao.getById(id).first()!!
            val backend=mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing} returns false}
            val repo=NoteRepositoryImpl(other.noteDao,other.idMappingDao,other.reminderDao,backend,mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),NodusAppBridge(other,{true}){null})
            assertEquals("editor_database_encoding_unsupported",failure{repo.patchEditorColor(id,NoteColor.Teal)}.message)
            assertEquals(before,other.noteDao.getById(id).first());assertNull(other.nodusDao.integration());assertTrue(other.nodusDao.captures("c").isEmpty())
        }finally{other.close()}
    }
    private suspend fun delayedEditorAction(action:suspend()->Unit,beforeApply:suspend()->Unit):Unit=coroutineScope {
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        selectionRead={if(currentCoroutineContext()[CoroutineName]?.name=="held-editor-action"){entered.complete(Unit);release.await()};selected}
        val pending=async(Dispatchers.IO+CoroutineName("held-editor-action")){action()}
        try{withTimeout(5000){entered.await()};beforeApply();release.complete(Unit);withTimeout(5000){pending.await()}}
        finally{release.complete(Unit);pending.cancel();selectionRead={selected}}
    }
    private fun actionCalls(repo:NoteRepository,id:Long,observed:Attachment):List<suspend()->Unit> = listOf(
        {repo.removeEditorAttachment(id,observed)},
        {repo.appendEditorAttachments(id,listOf(observed.copy(fileName="new append",localKey=null)))},
        {repo.replaceEditorTasks(id,listOf(NoteTask(7,"replacement task",true)))},
        {repo.setEditorKind(id,true)}
    )
    @Test fun removeAttachmentUsesFreshAliasMetadataAndPreservesAllOtherFields():Unit=runBlocking {
        val a=Attachment(Attachment.Type.GENERIC,"content://unit/shared","a","same.bin")
        val id=notes.insertNote(Note(title=raw,content=raw,attachments=listOf(a,a.copy(description="b"))))
        val original=row(id);val observed=original.attachments[0];val b=original.attachments[1].copy(description="fresh b metadata",fileName="fresh.bin")
        val c=a.copy(description="appeared meanwhile",localKey="fresh-c");val frozen=retainPrepared(id);var before:Note?=null
        delayedEditorAction({notes.removeEditorAttachment(id,observed)}){
            notes.patchEditorText(id,raw+"N1 title",raw+"N1 source")
            db.noteDao.patchEditorAttachments(id,org.qosp.notes.data.DatabaseConverters.jsonFromAttachments(listOf(observed.copy(description="fresh selected-ref metadata"),b,c)),777)
            db.noteDao.patchEditorColor(id,NoteColor.Purple,778);before=row(id)
        }
        val after=row(id);assertEquals(requireNotNull(before).copy(attachments=listOf(b,c),modifiedDate=after.modifiedDate),after)
        val capture=requireNotNull(db.nodusDao.latestCapture("c"))
        assertEquals(before,Json.decodeFromString<LocalGraph>(capture.beforeBody).notes.single{it.id==id})
        assertEquals(after,Json.decodeFromString<LocalGraph>(capture.afterBody).notes.single{it.id==id});assertRetained(frozen)
    }
    @Test fun appendAttachmentsRetainsFreshRefsOrderMetadataAndDoesNotDeduplicateAliases():Unit=runBlocking {
        val a=Attachment(Attachment.Type.GENERIC,"content://unit/shared","a","same.bin")
        val id=notes.insertNote(Note(title=raw,content=raw,attachments=listOf(a,a.copy(description="b"))))
        val original=row(id);val fresh=original.attachments.map{it.copy(description=it.description+" fresh")}
        val c=a.copy(description="c",localKey="fresh-c");val submitted=a.copy(description="submitted",localKey="submitted-key")
        val input=mutableListOf(submitted);val frozen=retainPrepared(id);var before:Note?=null
        delayedEditorAction({notes.appendEditorAttachments(id,input)}){
            input[0]=a.copy(description="late caller mutation")
            notes.patchEditorText(id,raw+"N1 title",raw+"N1 source")
            db.noteDao.patchEditorAttachments(id,org.qosp.notes.data.DatabaseConverters.jsonFromAttachments(fresh+c),777);before=row(id)
        }
        val after=row(id);assertEquals(fresh+c,after.attachments.take(3))
        val added=after.attachments.last();assertEquals(submitted.copy(localKey=added.localKey),added)
        assertNotNull(added.localKey);assertFalse(after.attachments.dropLast(1).any{it.localKey==added.localKey})
        assertEquals(4,after.attachments.size);assertEquals(requireNotNull(before).copy(attachments=after.attachments,modifiedDate=after.modifiedDate),after);assertRetained(frozen)
    }
    @Test fun attachmentRemovalRetainsExistingMissingAndExactObjectFallbackSemantics():Unit=runBlocking {
        val a=Attachment(Attachment.Type.GENERIC,"content://unit/shared","a","same.bin")
        val id=notes.insertNote(Note(title=raw,content=raw,attachments=listOf(a,a.copy(description="b"))))
        val before=row(id)
        notes.removeEditorAttachment(id,before.attachments[0].copy(localKey="absent-key"))
        assertEquals(before.copy(modifiedDate=row(id).modifiedDate),row(id)) // Shared path never retargets a missing identity.
        val unkeyed=before.attachments[0].copy(localKey=null)
        db.noteDao.patchEditorAttachments(id,org.qosp.notes.data.DatabaseConverters.jsonFromAttachments(listOf(unkeyed,before.attachments[1])),777)
        notes.removeEditorAttachment(id,unkeyed)
        assertEquals(listOf(before.attachments[1]),row(id).attachments)
        db.noteDao.patchEditorAttachments(id,org.qosp.notes.data.DatabaseConverters.jsonFromAttachments(listOf(unkeyed,before.attachments[1])),777)
        notes.removeEditorAttachment(id,unkeyed.copy(description="not the exact object"))
        val after=row(id);assertEquals(2,after.attachments.size)
        assertEquals(unkeyed,after.attachments[0].copy(localKey=null));assertNotNull(after.attachments[0].localKey) // Existing normalizer assigns its missing key.
        assertEquals(before.attachments[1],after.attachments[1]);assertEquals(raw,after.title);assertEquals(raw,after.content)
    }
    @Test fun taskReplacementIsFieldOnlyAndKeepsItsExistingFullReplacementContract():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw,isList=true,taskList=listOf(NoteTask(7,"old task",false))))
        val old=row(id);val submitted=listOf(old.taskList[0].copy(content="submitted task",isDone=true),NoteTask(8,"new submitted task",false))
        val input=submitted.toMutableList();val frozen=retainPrepared(id);var before:Note?=null
        delayedEditorAction({notes.replaceEditorTasks(id,input)}){
            input[0]=NoteTask(999,"late mutation",false)
            notes.patchEditorText(id,raw+"N1 title",raw+"N1 source")
            db.noteDao.patchEditorTasks(id,org.qosp.notes.data.DatabaseConverters.jsonFromTasks(old.taskList+NoteTask(99,"fresh concurrent task",true,"fresh-task")),777)
            before=row(id)
        }
        val after=row(id)
        assertEquals(listOf(7L,8L),after.taskList.map{it.id}) // Full replacement, NOT an invented concurrent task merge.
        assertEquals(submitted.map{it.copy(localKey=null)},after.taskList.map{it.copy(localKey=null)})
        assertEquals(old.taskList[0].localKey,after.taskList[0].localKey);assertNotNull(after.taskList[1].localKey)
        assertEquals(requireNotNull(before).copy(taskList=after.taskList,modifiedDate=after.modifiedDate),after);assertRetained(frozen)
    }
    @Test fun kindUpdatesKeepFreshRawSourceAndInactiveChecklistInBothDirections():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw,taskList=listOf(NoteTask(7,"inactive",true))))
        val frozen=retainPrepared(id)
        for(kind in listOf(true,false)){
            var before:Note?=null
            delayedEditorAction({notes.setEditorKind(id,kind)}){
                notes.patchEditorText(id,raw+"N1 title $kind",raw+"N1 source $kind")
                val tasks=row(id).taskList+NoteTask(if(kind)8 else 9,"fresh inactive $kind",false,"fresh-$kind")
                db.noteDao.patchEditorTasks(id,org.qosp.notes.data.DatabaseConverters.jsonFromTasks(tasks),777);before=row(id)
            }
            val after=row(id);assertEquals(requireNotNull(before).copy(isList=kind,modifiedDate=after.modifiedDate),after);assertRetained(frozen)
        }
    }
    @Test fun actionFieldsRejectProviderMissingTargetAndUnsafeTriggerWithoutAnyWrite():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw,attachments=listOf(Attachment(path="content://unit/a")),taskList=listOf(NoteTask(7,"old",false))))
        val observed=row(id).attachments.single();val frozen=retainPrepared(id)
        val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        selected=false
        for(call in actionCalls(notes,id,observed))assertEquals("nodus_storage_selection_changed",failure(call).message)
        selected=true
        for(call in actionCalls(notes,999,observed))assertEquals("editor_target_missing",failure(call).message)
        assertNull(db.noteDao.getById(999).first())
        db.openHelper.writableDatabase.execSQL("CREATE TABLE custom_audit (value TEXT)")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER unsafe_action AFTER UPDATE ON notes BEGIN INSERT INTO custom_audit VALUES(NEW.content); END")
        for(call in actionCalls(notes,id,observed))assertBlockedUnchanged(id,call)
        assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)
    }
    @Test fun everyActionFieldRollsBackWithItsCaptureAndOriginalOutbox():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw,attachments=listOf(Attachment(path="content://unit/a")),taskList=listOf(NoteTask(7,"old",false))))
        val observed=row(id).attachments.single();val frozen=retainPrepared(id)
        val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_action_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        try{for(call in actionCalls(notes,id,observed)){failure(call);assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)}}
        finally{db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_action_capture")}
    }
    @Test fun everyActionFieldRejectsUnsupportedEncodingBeforeWriting():Unit=runBlocking {
        val path=File(directory,"actions-utf16.db")
        android.database.sqlite.SQLiteDatabase.openDatabase(path.path,null,android.database.sqlite.SQLiteDatabase.CREATE_IF_NECESSARY or android.database.sqlite.SQLiteDatabase.NO_LOCALIZED_COLLATORS).use{it.execSQL("PRAGMA encoding='UTF-16le'");it.execSQL("CREATE TABLE encoding_probe (id INTEGER)")}
        val other=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,path.path).allowMainThreadQueries().build()
        try{
            val ref=Attachment(path="content://unit/a",localKey="a")
            val id=other.noteDao.insert(Note(title="anchor",content="anchor",attachments=listOf(ref),taskList=listOf(NoteTask(7,"old",false))).toEntity());val before=other.noteDao.getById(id).first()!!
            val backend=mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing} returns false}
            val repo=NoteRepositoryImpl(other.noteDao,other.idMappingDao,other.reminderDao,backend,mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),NodusAppBridge(other,{true}){null})
            for(call in actionCalls(repo,id,ref)){assertEquals("editor_database_encoding_unsupported",failure(call).message);assertEquals(before,other.noteDao.getById(id).first())}
            assertNull(other.nodusDao.integration());assertTrue(other.nodusDao.captures("c").isEmpty())
        }finally{other.close()}
    }
    @Test fun actionFieldsRequireTheirBridgeTransactionRatherThanFallingBackToUnguardedWrites():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw,attachments=listOf(Attachment(path="content://unit/a")),taskList=listOf(NoteTask(7,"old",false))))
        val before=row(id);val frozen=retainPrepared(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        val backend=mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing} returns false}
        val unscoped=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,backend,mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true))
        for(call in actionCalls(unscoped,id,before.attachments.single())+activityCalls(unscoped,id)){
            assertEquals("nodus_storage_unavailable",failure(call).message)
            assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)
        }
    }
    @Test fun actionFieldsKeepSelectedPausedAndPrivateNodusSourceExact():Unit=runBlocking {
        val shared=notes.insertNote(Note(title=raw,content=raw,attachments=listOf(Attachment(path="content://unit/a"))))
        val private=notes.insertNote(Note(title=raw,content=raw,isLocalOnly=true))
        notes.setEditorKind(private,true);notes.replaceEditorTasks(private,listOf(NoteTask(7,"private task",true)))
        assertEquals(raw,row(private).title);assertEquals(raw,row(private).content)
        bridge.deactivate();val captures=db.nodusDao.captures("c")
        for(call in actionCalls(notes,shared,row(shared).attachments.single()))call()
        assertEquals(raw,row(shared).title);assertEquals(raw,row(shared).content);assertEquals(captures,db.nodusDao.captures("c"))
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun activityDispatchMismatch(initialNodus:Boolean):Unit {
        var escaped:IllegalStateException?=null
        try{runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            withContext(Dispatchers.Default){
                val id=notes.insertNote(Note(title=raw,content=raw));val original=row(id);val frozen=retainPrepared(id)
                val prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(if(initialNodus)CloudService.NODUS else CloudService.NEXTCLOUD)}
                val model=ActivityViewModel(notes,NotebookRepository(db.notebookDao,notes,bridge),prefs,mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true))
                val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();val completed=CompletableDeferred<Throwable?>()
                val first=java.util.concurrent.atomic.AtomicBoolean(true)
                selected=initialNodus
                selectionRead={if(first.compareAndSet(true,false)){entered.complete(Unit);release.await()};selected}
                val job=model.pinNotes(original);job.invokeOnCompletion{completed.complete(it)}
                try{
                    withTimeout(5000){entered.await()} // Activity has chosen its branch; next storage sample is held.
                    selected=true
                    notes.patchEditorText(id,raw+"N1 title",raw+"N1 source")
                    db.noteDao.updateNodusPreservingText(row(id).copy(color=NoteColor.Purple,isDeleted=true,deletionDate=9000).toEntity())
                    val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
                    selected=!initialNodus;prefs.set(if(selected)CloudService.NODUS else CloudService.NEXTCLOUD)
                    release.complete(Unit);withTimeout(5000){job.join()}
                    assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)
                    assertEquals("nodus_storage_selection_changed",withTimeout(5000){completed.await()}?.message)
                }finally{release.complete(Unit);job.cancel();selectionRead={selected};model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();Dispatchers.resetMain()}
            }
        }}catch(error:IllegalStateException){escaped=error}
        assertEquals("nodus_storage_selection_changed",escaped?.message) // Existing uncaught VM policy, not a new Keep result.
    }
    @Test fun legacyActivityDispatchCannotSwitchIntoNodusWholeNoteCapture()=activityDispatchMismatch(false)
    @Test fun nodusActivityDispatchRejectsSwitchToLegacyBeforeItsFieldWrite()=activityDispatchMismatch(true)
    private fun activityCalls(repo:NoteRepository,id:Long,notebook:Long?=null):List<suspend()->Unit> = listOf(
        {repo.patchActivityPin(id,true)},{repo.patchActivityNotebook(id,notebook)},{repo.patchActivityCompactPreview(id,true)}
    )
    @Test fun activityOwnedColumnsKeepFreshSourceColorTrashAndCompactTimestampWithoutSharedCapture():Unit=runBlocking {
        val book=db.notebookDao.insert(Notebook("book"))
        val id=notes.insertNote(Note(title=raw,content=raw,modifiedDate=200));val observed=row(id);val frozen=retainPrepared(id);var before:Note?=null
        delayedEditorAction({notes.patchActivityPin(id,!observed.isPinned)}){
            notes.patchEditorText(id,raw+"N1 title",raw+"N1 source")
            db.noteDao.updateNodusPreservingText(row(id).copy(color=NoteColor.Purple,isDeleted=true,deletionDate=9000,isPinned=true).toEntity())
            before=row(id)
        }
        val pinned=row(id);assertTrue(pinned.isPinned) // Set !OBSERVED(false), never toggle the current true flag.
        assertEquals(requireNotNull(before).copy(isPinned=true,modifiedDate=pinned.modifiedDate),pinned)
        notes.patchActivityNotebook(id,book);assertEquals(pinned.copy(notebookId=book,modifiedDate=row(id).modifiedDate),row(id))
        val assigned=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        failure{notes.patchActivityNotebook(id,Long.MAX_VALUE)}
        assertEquals(assigned,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
        notes.patchActivityNotebook(id,null);assertNull(row(id).notebookId) // Explicit null UNASSIGNS, not COALESCE unchanged.
        assertEquals(assigned.copy(notebookId=null,modifiedDate=row(id).modifiedDate),row(id))
        db.noteDao.updateLastModified(id,8888)
        val current=row(id);val compactCaptures=db.nodusDao.captures("c");val compactIntegration=db.nodusDao.integration()
        notes.patchActivityCompactPreview(id,true)
        assertEquals(current.copy(isCompactPreview=true),row(id));assertEquals(8888L,row(id).modifiedDate)
        assertEquals(compactCaptures,db.nodusDao.captures("c"));assertEquals(compactIntegration,db.nodusDao.integration());assertRetained(frozen)
    }
    @Test fun activityFieldsKeepPausedAndPrivateNodusRowsExact():Unit=runBlocking {
        val private=notes.insertNote(Note(title=raw,content=raw,isLocalOnly=true));notes.patchActivityPin(private,true)
        notes.patchActivityNotebook(private,null);notes.patchActivityCompactPreview(private,true)
        assertEquals(raw,row(private).title);assertEquals(raw,row(private).content);assertTrue(row(private).isLocalOnly)
        val id=notes.insertNote(Note(title=raw,content=raw));bridge.deactivate();val captures=db.nodusDao.captures("c")
        for(call in activityCalls(notes,id))call()
        assertEquals(raw,row(id).title);assertEquals(raw,row(id).content);assertEquals(captures,db.nodusDao.captures("c"))
    }
    @Test fun activityFieldsRejectInvalidMissingProviderAndUnsafeStorageWithoutWriting():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw));val frozen=retainPrepared(id)
        val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        selected=false
        for(call in activityCalls(notes,id))assertEquals("nodus_storage_selection_changed",failure(call).message)
        selected=true
        for(call in activityCalls(notes,999))assertEquals("editor_target_missing",failure(call).message)
        for(call in activityCalls(notes,0))assertTrue(failure(call) is IllegalArgumentException)
        assertNull(db.noteDao.getById(999).first())
        db.openHelper.writableDatabase.execSQL("CREATE TABLE custom_audit (value TEXT)")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER unsafe_activity AFTER UPDATE ON notes BEGIN INSERT INTO custom_audit VALUES(NEW.content); END")
        for(call in activityCalls(notes,id))assertBlockedUnchanged(id,call)
        assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)
    }
    @Test fun activityFieldsRejectUtf16BeforeAnyOwnedColumnWrite():Unit=runBlocking {
        val path=File(directory,"activity-utf16.db")
        android.database.sqlite.SQLiteDatabase.openDatabase(path.path,null,android.database.sqlite.SQLiteDatabase.CREATE_IF_NECESSARY or android.database.sqlite.SQLiteDatabase.NO_LOCALIZED_COLLATORS).use{it.execSQL("PRAGMA encoding='UTF-16le'");it.execSQL("CREATE TABLE encoding_probe (id INTEGER)")}
        val other=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,path.path).allowMainThreadQueries().build()
        try{
            val id=other.noteDao.insert(Note(title="anchor",content="anchor").toEntity());val before=other.noteDao.getById(id).first()!!
            val backend=mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing} returns false}
            val repo=NoteRepositoryImpl(other.noteDao,other.idMappingDao,other.reminderDao,backend,mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),NodusAppBridge(other,{true}){null})
            for(call in activityCalls(repo,id)){assertEquals("editor_database_encoding_unsupported",failure(call).message);assertEquals(before,other.noteDao.getById(id).first())}
            assertNull(other.nodusDao.integration());assertTrue(other.nodusDao.captures("c").isEmpty())
        }finally{other.close()}
    }
    @Test fun activitySharedFieldsRollbackTheirCaptureWhileDeviceOnlyNeedsNoCapture():Unit=runBlocking {
        val book=db.notebookDao.insert(Notebook("book"));val id=notes.insertNote(Note(title=raw,content=raw));val frozen=retainPrepared(id)
        val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_activity_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        try{
            for(call in activityCalls(notes,id,book).take(2)){failure(call);assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)}
            notes.patchActivityCompactPreview(id,true)
            assertEquals(before.copy(isCompactPreview=true),row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)
        }finally{db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_activity_capture")}
    }
    @Test fun callerExpectationCannotOverrideRepositorySelectionAndKeepsPerRowBulkSemantics():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw));val frozen=retainPrepared(id)
        val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        for(mode in listOf(false,true)){
            selected=mode
            assertEquals("nodus_storage_selection_changed",failure{notes.updateNotes(before.copy(isPinned=true),expectedStorage=!mode)}.message)
            assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)
        }
        assertEquals("editor_target_missing",failure{notes.updateNotes(before.copy(isPinned=true),before.copy(id=999),expectedStorage=true)}.message)
        assertEquals(before.copy(isPinned=true),row(id));assertNull(db.noteDao.getById(999).first()) // First row stays committed, as before.
        assertRetained(frozen)
    }
    @Test fun repositoryToBridgeSelectionGapStillRejectsAfterActivityLegacyAssertion():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw));val original=row(id);val frozen=retainPrepared(id)
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();var reads=0
        selected=false
        selectionRead={if(++reads==2){entered.complete(Unit);release.await()};selected}
        val pending=async(Dispatchers.IO){runCatching{notes.updateNotes(original.copy(isPinned=true),expectedStorage=false)}}
        try{
            withTimeout(5000){entered.await()};selected=true
            notes.patchEditorText(id,raw+"N1 title",raw+"N1 source")
            val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
            release.complete(Unit);val result=withTimeout(5000){pending.await()}
            assertEquals("nodus_storage_selection_changed",result.exceptionOrNull()?.message)
            assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());assertRetained(frozen)
        }finally{release.complete(Unit);pending.cancel();selectionRead={selected}}
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun stableLegacyActivityBranchesRetainTheirOriginalWholeNoteBehavior():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val book=db.notebookDao.insert(Notebook("book"));val id=notes.insertNote(Note(title="ASCII legacy",content="legacy source",notebookId=book))
        val prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(CloudService.NEXTCLOUD)}
        val model=ActivityViewModel(notes,NotebookRepository(db.notebookDao,notes,bridge),prefs,mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true))
        selected=false
        try{
            val before=row(id);withTimeout(5000){model.pinNotes(before).join()};assertEquals(before.copy(isPinned=true,modifiedDate=row(id).modifiedDate),row(id))
            val pinned=row(id);withTimeout(5000){model.moveNotes(null,pinned).join()};assertEquals(pinned.copy(notebookId=null,modifiedDate=row(id).modifiedDate),row(id))
            val moved=row(id);withTimeout(5000){model.compactPreviewNotes(moved).join()};assertEquals(moved.copy(isCompactPreview=true),row(id))
        }finally{model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();Dispatchers.resetMain()}
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun actualActivityBulkKeepsEarlierRowWhenLaterTargetIsMissing():Unit {
        var escaped:IllegalStateException?=null
        try{runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            withContext(Dispatchers.Default){
                val id=notes.insertNote(Note(title=raw,content=raw));val before=row(id);val frozen=retainPrepared(id)
                val prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(CloudService.NODUS)}
                val model=ActivityViewModel(notes,NotebookRepository(db.notebookDao,notes,bridge),prefs,mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true))
                try{
                    val job=model.pinNotes(before,before.copy(id=999));withTimeout(5000){job.join()}
                    assertEquals(before.copy(isPinned=true,modifiedDate=row(id).modifiedDate),row(id));assertNull(db.noteDao.getById(999).first());assertRetained(frozen)
                }finally{model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();Dispatchers.resetMain()}
            }
        }}catch(error:IllegalStateException){escaped=error}
        assertEquals("editor_target_missing",escaped?.message)
    }
    @Test fun wholeRowInsertAndMetadataUpdateKeepScalarByteMatrixAndTimestamps():Unit=runBlocking {
        for(value in listOf("","\uFEFF","\uFEFF\uFEFFe\u0301 🌲\r\n\t  ","\uFFFEleading noncharacter","\u0000","a\u0000b\u0000")) {
            val id=notes.insertNote(Note(title=value,content=value,creationDate=100,modifiedDate=101))
            val before=row(id)
            assertEquals(value,before.title);assertEquals(value,before.content)
            notes.updateNotes(before.copy(isPinned=true))
            assertEquals(before.copy(isPinned=true),row(id))
            val actual=db.openHelper.readableDatabase.query("SELECT typeof(title),typeof(content),hex(title),hex(content) FROM notes WHERE id=$id").use{c->c.moveToFirst();(0..3).map{c.getString(it)}}
            val hex=value.toByteArray(Charsets.UTF_8).joinToString(""){"%02X".format(it.toInt() and 255)}
            assertEquals(listOf("text","text",hex,hex),actual)
        }
    }
    @Test fun persistentContentTriggerBlocksBeforeGeneratedUpdateOrInsert():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw))
        db.openHelper.writableDatabase.execSQL("CREATE TABLE custom_audit (value TEXT)")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER custom_note_update AFTER UPDATE ON notes BEGIN INSERT INTO custom_audit VALUES(NEW.content); END")
        assertBlockedUnchanged(id){notes.updateNotes(row(id).copy(isPinned=true))}
        val count=notes.getAll().first().size
        assertEquals("nodus_note_trigger_unsupported",failure{notes.insertNote(Note(title=raw,content=raw))}.message)
        assertEquals(count,notes.getAll().first().size);assertEquals(0,countAudit())
    }
    @Test fun temporaryContentTriggerIsCheckedOnActualWriterConnection():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw))
        db.openHelper.writableDatabase.execSQL("CREATE TABLE custom_audit (value TEXT)")
        db.withTransaction {
            db.openHelper.writableDatabase.execSQL("CREATE TEMP TRIGGER custom_temp AFTER UPDATE ON notes BEGIN INSERT INTO custom_audit VALUES(NEW.content); END")
            assertBlockedUnchanged(id){notes.updateNotes(row(id).copy(isPinned=true))}
        }
    }
    @Test fun trackingTableTriggerCannotMasqueradeAsHarmlessRoomInvalidation():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw))
        db.openHelper.writableDatabase.execSQL("CREATE TABLE custom_audit (value TEXT)")
        db.withTransaction {
            db.openHelper.writableDatabase.execSQL("CREATE TEMP TRIGGER custom_tracking AFTER UPDATE ON room_table_modification_log BEGIN INSERT INTO custom_audit VALUES('tracking side effect'); END")
            assertBlockedUnchanged(id){notes.updateNotes(row(id).copy(isPinned=true))}
        }
    }
    @Test fun exactRoomNameWithContentBodyIsNotAllowlisted():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw))
        db.openHelper.writableDatabase.execSQL("CREATE TABLE custom_audit (value TEXT)")
        db.withTransaction {
            // Owned fixture only: no observer is active. Replace any stale test tracking
            // trigger with a hostile same-name body; production guard never drops triggers.
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS temp.room_table_modification_trigger_notes_UPDATE")
            db.openHelper.writableDatabase.execSQL("CREATE TEMP TRIGGER room_table_modification_trigger_notes_UPDATE AFTER UPDATE ON notes BEGIN INSERT INTO custom_audit VALUES(NEW.content); END")
            assertBlockedUnchanged(id){notes.updateNotes(row(id).copy(isPinned=true))}
        }
    }
    @Test fun liveRoomObserverSeesOnlyFinalExactTextAndKeepsWorking():Unit=runBlocking {
        val id=notes.insertNote(Note(title="anchor",content="anchor"))
        val seen=Channel<Note>(Channel.UNLIMITED)
        val observer=scope.launch{notes.getById(id).collect{it?.let{note->seen.send(note)}}}
        try {
            assertEquals("anchor",withTimeout(5000){seen.receive()}.content)
            notes.updateNotes(row(id).copy(title=raw,content=raw,isPinned=true))
            var value:Note
            do {value=withTimeout(5000){seen.receive()};assertTrue(value.content=="anchor" || value.content==raw)}while(!value.isPinned)
            assertEquals(raw,value.title);assertEquals(raw,value.content)
            notes.updateNotes(row(id).copy(isHidden=true))
            do {value=withTimeout(5000){seen.receive()};assertEquals(raw,value.title);assertEquals(raw,value.content)}while(!value.isHidden)
            assertTrue(value.isPinned)
        } finally {observer.cancelAndJoin()}
    }
    @Test fun selectedPausedAndPrivateStayExactWhileLegacyRoutingIsUnchanged():Unit=runBlocking {
        val shared=notes.insertNote(Note(title=raw,content=raw,taskList=listOf(NoteTask(1,"retained",false))))
        bridge.deactivate();notes.updateNotes(row(shared).copy(isPinned=true))
        assertEquals(raw,row(shared).title);assertEquals(raw,row(shared).content)
        val legacyId=db.noteDao.insert(Note(title="anchor",content="anchor",taskList=listOf(NoteTask(2,"legacy key",false))).toEntity())
        db.noteDao.patchEditorText(legacyId,raw.toByteArray(),raw.toByteArray(),100)
        notes.updateNotes(row(legacyId).copy(isHidden=true)) // Paused selected Nodus normalizes missing keys safely.
        assertNotNull(row(legacyId).taskList.single().localKey);assertEquals(raw,row(legacyId).content)
        bridge.activate("c")
        val private=notes.insertNote(Note(title=raw,content=raw,isLocalOnly=true))
        notes.updateNotes(row(private).copy(isPinned=true));assertEquals(raw,row(private).content)
        bridge.deactivate();selected=false
        val ordinary=notes.insertNote(Note(title=raw,content=raw))
        assertEquals(raw.substring(1),row(ordinary).title);assertEquals(raw.substring(1),row(ordinary).content)
        notes.updateNotes(row(ordinary).copy(title=raw,content=raw,isPinned=true))
        assertEquals(raw.substring(1),row(ordinary).content) // Historical non-Nodus writer, not a preservation claim.
    }
    @Test fun abortInsertAndMissingUpdateNeverReplaceReviveOrLoseRelations():Unit=runBlocking {
        val id=notes.insertNote(Note(id=55,title=raw,content=raw,creationDate=100,modifiedDate=101))
        val tag=db.tagDao.insert(Tag("tag"));db.noteTagDao.insert(NoteTagJoin(tag,id))
        db.reminderDao.insert(Reminder("retained",id,100))
        val before=row(id);val captures=db.nodusDao.captures("c");val generation=db.nodusDao.integration()!!.generation
        failure{notes.insertNote(before.copy(title="must not replace"))}
        assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(generation,db.nodusDao.integration()!!.generation)
        failure{notes.updateNotes(before.copy(id=999))};assertNull(db.noteDao.getById(999).first())
        notes.moveNotesToBin(before)
        assertEquals(raw,row(id).title);assertEquals(raw,row(id).content);assertTrue(row(id).isDeleted)
        notes.restoreNotes(row(id))
        assertFalse(row(id).isDeleted);assertEquals(raw,row(id).content);assertEquals(100L,row(id).creationDate)
        assertEquals(before.tags,row(id).tags) // Reminder deletion on trash follows existing policy, not adapter cascade.
    }
    @Test fun outerCaptureFailureRollsBackGeneratedWriteAndExactRebind():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw))
        db.nodusDao.updateCapture(db.nodusDao.latestCapture("c")!!.copy(state="COMPILING"))
        val before=row(id);val captures=db.nodusDao.captures("c");val generation=db.nodusDao.integration()!!.generation
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        try {failure{notes.updateNotes(before.copy(title=raw+"new",content=raw+"new",isPinned=true))}}
        finally {db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_capture")}
        assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(generation,db.nodusDao.integration()!!.generation)
    }
    @Test fun unsupportedEncodingRejectsWholeRowWrappersBeforeAnyWrite():Unit=runBlocking {
        val path=File(directory,"utf16.db")
        android.database.sqlite.SQLiteDatabase.openDatabase(path.path,null,android.database.sqlite.SQLiteDatabase.CREATE_IF_NECESSARY or android.database.sqlite.SQLiteDatabase.NO_LOCALIZED_COLLATORS).use{it.execSQL("PRAGMA encoding='UTF-16le'");it.execSQL("CREATE TABLE encoding_probe (id INTEGER)")}
        val other=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,path.path).allowMainThreadQueries().build()
        try {
            val id=other.noteDao.insert(Note(title="original",content="original").toEntity())
            val before=other.noteDao.getById(id).first()!!
            assertEquals("UTF-16le",other.noteDao.textEncoding())
            assertEquals("editor_database_encoding_unsupported",failure{other.noteDao.updateNodusPreservingText(before.copy(title=raw,content=raw).toEntity())}.message)
            assertEquals("editor_database_encoding_unsupported",failure{other.noteDao.insertNodusPreservingText(before.copy(id=0,title=raw,content=raw).toEntity())}.message)
            assertEquals(before,other.noteDao.getById(id).first());assertEquals(1,other.noteDao.getAll(org.qosp.notes.preferences.SortMethod.MODIFIED_DESC).first().size)
        } finally {other.close()}
    }
    @Test fun malformedSecondBatchInputDoesNotPartiallyWriteFirst():Unit=runBlocking {
        val first=notes.insertNote(Note(title=raw,content=raw));val second=notes.insertNote(Note(title="second",content="second"))
        val before=row(first);val other=row(second);val captures=db.nodusDao.captures("c")
        val error=failure{db.noteDao.updateNodusPreservingText(before.copy(isPinned=true).toEntity(),other.copy(content="bad\uD800").toEntity())}
        assertTrue(error is java.nio.charset.CharacterCodingException)
        assertEquals(before,row(first));assertEquals(other,row(second));assertEquals(captures,db.nodusDao.captures("c"))
    }
}
