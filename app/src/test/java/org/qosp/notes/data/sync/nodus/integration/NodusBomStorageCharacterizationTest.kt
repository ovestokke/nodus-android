package org.qosp.notes.data.sync.nodus.integration

import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.room.withTransaction
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.decodeFromString
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.NoteTask
import org.qosp.notes.data.model.NoteColor as LocalColor
import org.qosp.notes.data.repo.*
import org.qosp.notes.data.sync.core.*
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.*
import org.qosp.notes.ui.editor.EditorViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/** Test-only characterization of existing defects, NOT source-preservation acceptance.
 * Historical loss assertions below are now preservation regressions under the approved fix.
 * Real Room/coordinator projection/repository/compiler; fake canonical GETs only, no send.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusBomStorageCharacterizationTest {
    private lateinit var db:AppDatabase
    private lateinit var directory:File
    private lateinit var bytes:NodusByteStore
    private lateinit var bridge:NodusAppBridge
    private lateinit var notes:NoteRepositoryImpl
    private lateinit var books:NotebookRepository
    private lateinit var scope:CoroutineScope
    private val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
    private val fake=FakeNodusTransport().also{it.sendHandler={error("characterization must not send")}}
    private val dao get()=db.nodusDao
    private val binary=object:NodusBinaryTransport {
        override suspend fun upload(configuration:NodusConfiguration,operation:NodusOutbox,source:File):NodusHttpResult=error("no upload")
        override suspend fun download(configuration:NodusConfiguration,blobId:String):NodusDownload=error("no download")
    }
    @Before fun setup():Unit=runBlocking {
        directory=Files.createTempDirectory("nodus-bom-characterization-unit").toFile()
        bytes=NodusByteStore(File(directory,"bytes"),publish={from,to->Files.createLink(to.toPath(),from.toPath());Unit},syncDirectory={})
        scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        open()
        dao.createConnection(NodusConnection("c",config.origin.toString(),"owner",config.deviceId,config.credentialEpoch,realmId="realm-fixture"))
        bridge.activate("c")
    }
    private fun open() {
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(directory,"journal.db").path).allowMainThreadQueries().build()
        bridge=NodusAppBridge(db){config}
        val backend=mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing} returns false}
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,backend,mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),bridge)
        books=NotebookRepository(db.notebookDao,notes,bridge)
    }
    @After fun close(){if(this::scope.isInitialized)scope.cancel();if(this::db.isInitialized)db.close();if(this::directory.isInitialized)directory.deleteRecursively()} // Disposable unit DB only.
    private fun remote(revision:String,title:String,text:String)=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(
        id="n",revision=revision,kind=NoteKind.TEXT,title=title,text=text,state=NoteState.LIVE,trashedAt=null,sourceTrashedAt=null,
        tagIds=emptyList(),notebookId=null,items=emptyList(),attachments=emptyList(),reminders=emptyList(),primaryReminderId=null,
        archived=false,pinned=false,hidden=false,markdownEnabled=true,color=NoteColor.DEFAULT)
    private fun engine()=NodusCoordinator(db,"c",{config},fake,bytes)
    private suspend fun root()=dao.mappingByWire("c",NodusResourceType.NOTE,"n")!!
    private suspend fun local()=db.noteDao.getById(root().localRowId!!).first()!!
    private suspend fun pull(note:V2Note) {
        fake.pages.add(V2Changes(listOf(V2Event.Note(note.revision,"note",note)),note.revision,note.revision,false))
        val result=engine().pullChanges()
        assertTrue(result.blocked.toString(),result.blocked.isEmpty());assertEquals(1,result.projections!!.applied)
    }
    private suspend fun compile()=NodusCaptureCompiler(db,bridge,NodusAttachments(db,"c",{config},bytes,fake,binary)).compile(100)
    private fun graph(body:String)=localJson.decodeFromString<LocalGraph>(body)
    private suspend fun drafts()=dao.recentResourceIntents("c",NodusResourceType.NOTE,"n").map{it to decodeDraft(it)}
    private fun edit(draft:NodusDraft)=NodusJson.decode(V2EditNote.serializer(),wireString(draft.body))
    private suspend fun assertNoAcceptance() {
        assertTrue(fake.sent.isEmpty());assertNull(dao.maximumAcknowledgedRevision("c",NodusResourceType.NOTE,"n"))
        for(op in dao.operations("c"))assertNull(dao.latestEvidence("c",op.operationId))
    }
    private fun hex(id:Long)=db.openHelper.readableDatabase.query("SELECT typeof(title),typeof(content),hex(title),hex(content) FROM notes WHERE id=$id").use{it.moveToFirst();(0..3).map{index->it.getString(index)}}

    @Test fun projectionRejectsCustomTriggerBeforePlaceholderGraphOrBaseWrite():Unit=runBlocking {
        db.openHelper.writableDatabase.execSQL("CREATE TABLE custom_audit (value TEXT)")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER custom_insert AFTER INSERT ON notes BEGIN INSERT INTO custom_audit VALUES(NEW.content); END")
        val canonical=remote("1","\uFEFFtitle","\uFEFFsource")
        fake.pages.add(V2Changes(listOf(V2Event.Note("1","note",canonical)),"1","1",false))
        val error=assertThrows(IllegalStateException::class.java){runBlocking{engine().pullChanges()}}
        assertEquals("nodus_note_trigger_unsupported",error.message)
        assertTrue(notes.getAll().first().isEmpty());assertTrue(dao.mappings("c").isEmpty())
        val count=db.openHelper.readableDatabase.query("SELECT count(*) FROM custom_audit").use{it.moveToFirst();it.getInt(0)}
        assertEquals(0,count)
        assertNotNull(dao.snapshot("c",NodusResourceType.NOTE,"n")) // Canonical ingestion evidence is retained, not undone/accepted.
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun desiredProjectionAndLaterMetadataMustPreserveCanonicalTextInProposal():Unit=runBlocking {
        val canonical=remote("1","\uFEFF\uFEFFcanonical title","\uFEFF\uFEFFcanonical source e\u0301\r\n\t  ")
        pull(canonical)
        notes.updateNotes(local().copy(color=LocalColor.Teal))
        val capture=dao.latestCapture("c")!!
        compile()
        val proposed=NodusJson.decode(V2EditNote.serializer(),wireString(dao.operations("c").single().body!!))
        assertNoAcceptance()
        // Desired preservation, deliberately red until a separately approved storage fix.
        assertEquals("metadata must preserve BOTH canonical title and source in its proposal",
            listOf(WireField.Present(canonical.title),WireField.Present(canonical.text)),listOf(proposed.title,proposed.text))
        assertEquals(canonical.title,graph(capture.afterBody).notes.single().title)
        assertEquals(canonical.text,graph(capture.afterBody).notes.single().content)
    }

    @Test fun desiredLegacyKeyNormalizationMustPreservePatchedRawTextInCreateProposal():Unit=runBlocking {
        val id=db.noteDao.insert(Note(title="legacy",content="legacy",taskList=listOf(NoteTask(7,"inactive legacy",false))).toEntity())
        // Explicit synthetic initial enrollment, while task normalization still occurs inside the patch.
        dao.addMappings("c",listOf(NodusMapping("c","legacy-enrollment",NodusResourceType.NOTE,"","legacy-enrollment-wire","enrollment:legacy-fixture",id)))
        val title="\uFEFFpatched title";val source="\uFEFF\uFEFFpatched source 🌲\r\n\t "
        notes.patchEditorText(id,title,source)
        val capture=dao.latestCapture("c")!!
        compile()
        val proposed=NodusJson.decode(V2CreateNote.serializer(),wireString(dao.operations("c").single().body!!))
        assertTrue(fake.sent.isEmpty())
        assertNotNull(db.noteDao.getById(id).first()!!.taskList.single().localKey)
        // Do not weaken/skip this assertion to turn the characterized loss into a pass.
        assertEquals("key normalization must preserve BOTH patched title and source in its create proposal",
            listOf(WireField.Present(title),WireField.Present(source)),listOf(proposed.title,proposed.text))
        assertEquals(source,graph(capture.afterBody).notes.single().content)
    }

    @Test fun ownedSchemaHasNoContentDependentTriggersViewsOrFts():Unit=runBlocking {
        val observing=CompletableDeferred<Unit>();val stop=CompletableDeferred<Unit>()
        val observer=scope.launch(Dispatchers.IO){notes.getAll().collect{observing.complete(Unit);stop.await()}}
        withTimeout(5000){observing.await()}
        try {db.withTransaction {
        val main=db.openHelper.readableDatabase.query("SELECT type,name,sql FROM sqlite_master WHERE type IN ('trigger','view') OR sql LIKE '%VIRTUAL TABLE%'").use{cursor->
            buildList{while(cursor.moveToNext())add((0..2).map{cursor.getString(it)})}
        }
        assertTrue("application schema unexpectedly has content side effects: $main",main.isEmpty())
        val temp=db.openHelper.readableDatabase.query("SELECT name,sql FROM sqlite_temp_master WHERE type='trigger'").use{cursor->
            buildList{while(cursor.moveToNext())add(cursor.getString(0) to cursor.getString(1))}
        }
        for((name,sql)in temp) {
            assertTrue(name,name.startsWith("room_table_modification_trigger_"))
            assertTrue(sql,sql.contains("room_table_modification_log"))
            assertFalse(sql,sql.contains("NEW.",ignoreCase=true));assertFalse(sql,sql.contains("OLD.",ignoreCase=true))
        }
        println("BOM_SCHEMA_AUDIT active observer + writer transaction; application triggers/views/FTS=$main; temporary Room invalidation triggers=$temp")
        }} finally {stop.complete(Unit);observer.cancelAndJoin()}
    }

    @Test fun canonicalProjectionPreservesBomAndCanonicalSnapshotAndBase():Unit=runBlocking {
        var localId:Long?=null
        for(count in 1..2) {
            val bom="\uFEFF".repeat(count)
            val canonical=remote(count.toString(),bom+"title e\u0301 🌲",bom+"# source\r\n\ttrailing  ")
            val encoded=NodusJson.encode(V2Note.serializer(),canonical).toByteArray(Charsets.UTF_8)
            pull(canonical)
            val row=local()
            assertEquals(canonical.title,row.title);assertEquals(canonical.text,row.content)
            if(localId!=null)assertEquals(localId,row.id);localId=row.id
            assertArrayEquals(encoded,dao.snapshot("c",NodusResourceType.NOTE,"n")!!.body)
            assertArrayEquals(encoded,dao.tracking("c",root().mappingId)!!.baseBody)
            assertEquals(canonical.revision,dao.tracking("c",root().mappingId)!!.baseRevision)
            assertTrue(dao.captures("c").isEmpty());assertTrue(dao.intents("c").isEmpty());assertEquals(0,dao.projectionBacklog("c"))
            assertNull(NodusProjection(db,"c",bytes).dirtyReason(NodusResourceType.NOTE,"n",canonical.revision))
            println("BOM_CHARACTERIZATION projection sourceBomCount=$count raw retained in snapshot/base AND local row; typedHex=${hex(row.id)}; no capture/intent/receipt")
        }
        val before=local();db.close();open()
        assertEquals(before,local());assertNoAcceptance()
    }

    @Test fun projectedTextRemainsExactInLaterColorCaptureAndPreparedEditWithoutSourceInput():Unit=runBlocking {
        val canonical=remote("1","\uFEFFtitle","\uFEFFsource\r\n\t  ")
        pull(canonical)
        val before=local()
        notes.updateNotes(before.copy(color=LocalColor.Teal)) // Actual existing non-text repository path.
        val capture=dao.latestCapture("c")!!
        assertEquals(before.title,graph(capture.beforeBody).notes.single().title)
        assertEquals(before.content,graph(capture.afterBody).notes.single().content)
        assertEquals(LocalColor.Teal,graph(capture.afterBody).notes.single().color)
        compile()
        val operation=dao.operations("c").single()
        val proposed=NodusJson.decode(V2EditNote.serializer(),wireString(operation.body!!))
        assertEquals(WireField.Present(canonical.title),proposed.title)
        assertEquals(WireField.Present(canonical.text),proposed.text)
        assertEquals(NodusOutboxState.PREPARED,operation.state)
        assertEquals(canonical.text,NodusJson.decode(V2Note.serializer(),wireString(dao.tracking("c",root().mappingId)!!.baseBody!!)).text)
        assertNoAcceptance()
        println("BOM_PRESERVATION exact projected text retained in non-text capture and PREPARED PATCH title/text; canonical base unchanged, request NOT sent/accepted")
    }

    @Test fun actualColorCallbackAfterSafeTextPatchKeepsBomAndExactSuccessor():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        var model:EditorViewModel?=null
        try {
            pull(remote("1","original","original"))
            var frozenOperation:NodusOutbox?=null
            for(count in 1..2) {
                val title="\uFEFF".repeat(count)+"raw title e\u0301";val source="\uFEFF".repeat(count)+"raw 🌲\r\n\t  "
                notes.patchEditorText(local().id,title,source)
                assertEquals(title,local().title);assertEquals(source,local().content)
                compile()
                val exact=drafts().first{(_,draft)->edit(draft).title==WireField.Present(title)}
                val operations=dao.intentOperations("c",exact.first.intentId)
                if(count==1) {
                    assertEquals(1,operations.size)
                    val operation=operations.single()
                    assertEquals(NodusOutboxState.PREPARED,operation.state)
                    frozenOperation=operation.copy(body=requireNotNull(operation.body).copyOf())
                } else assertTrue("later exact input remains an unprepared dependent intent",operations.isEmpty())
                val frozen=requireNotNull(frozenOperation)
                val exactIntent=exact.first.body.copyOf()
                println("BOM_OUTBOX_CORRESPONDENCE case=$count exactIntent=${exact.first.intentId} operations=${operations.map{it.operationId}} protectedOperation=${frozen.operationId} protectedIntent=${frozen.intentId}")
                val prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(CloudService.NODUS)}
                val editor=EditorViewModel(notes,books,prefs).also{model=it}
                editor.initialize(local().id,"","",emptyList(),false,null)
                withTimeout(5000){editor.data.first{it.note?.title==title && it.nodusSelected}}
                val nextColor=if(count==1)LocalColor.Teal else LocalColor.Purple
                editor.setColor(nextColor) // Actual Nodus VM callback now uses the color-only patch API.
                withTimeout(5000){notes.getById(local().id).first{it?.color==nextColor}}
                val row=local();assertEquals(title,row.title);assertEquals(source,row.content)
                val changed=dao.latestCapture("c")!!
                assertEquals(title,graph(changed.beforeBody).notes.single().title)
                assertEquals(source,graph(changed.afterBody).notes.single().content)
                assertEquals(nextColor,graph(changed.afterBody).notes.single().color)
                compile()
                val successor=drafts().first().second
                assertEquals(WireField.Present(title),edit(successor).title)
                assertEquals(WireField.Present(source),edit(successor).text)
                assertEquals(WireField.Present(if(count==1)NoteColor.TEAL else NoteColor.PURPLE),edit(successor).color)
                assertNotNull(successor.predecessor) // Earlier unresolved own work remains a barrier, not escaped.
                val stillFrozen=requireNotNull(dao.outbox("c",frozen.operationId))
                assertEquals(frozen.copy(body=null),stillFrozen.copy(body=null)) // Identity, target, epoch and PREPARED state.
                assertArrayEquals(requireNotNull(frozen.body),stillFrozen.body)
                assertArrayEquals(exactIntent,dao.intent("c",exact.first.intentId)!!.body)
                editor.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();model=null
                println("BOM_PRESERVATION actual setColor after safe patch bomCount=$count keeps both fields exact; unsent dependent proposal retained")
            }
            assertNoAcceptance()
        } finally {model?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin();Dispatchers.resetMain()}
    }

    @Test fun deviceOnlyWholeRowUpdatePreservesTextWithoutSharedLossCapture():Unit=runBlocking {
        pull(remote("1","original","original"))
        notes.patchEditorText(local().id,"\uFEFFtitle","\uFEFFsource")
        val before=local()
        assertEquals(before.content,graph(dao.latestCapture("c")!!.afterBody).notes.single().content)
        compile()
        val captures=dao.captures("c")
        assertEquals("COMPILED",captures.last().state)
        assertTrue(captures.last().afterBody.isEmpty())
        notes.updateNotes(before.copy(isCompactPreview=!before.isCompactPreview))
        assertEquals(captures,dao.captures("c"))
        assertEquals("\uFEFFtitle",local().title);assertEquals("\uFEFFsource",local().content)
        compile()
        assertEquals(WireField.Present("\uFEFFsource"),edit(drafts().first().second).text)
        assertNoAcceptance()
        println("BOM_PRESERVATION device-only full-row write keeps exact text and creates no new shared capture")
    }

    @Test fun bridgeKeyNormalizationPreservesTextInsideSafePatch():Unit=runBlocking {
        val id=db.noteDao.insert(Note(title="legacy",content="legacy",taskList=listOf(NoteTask(7,"inactive legacy",false))).toEntity())
        // Explicit synthetic initial enrollment; do not normalize the legacy task ahead of the patch.
        dao.addMappings("c",listOf(NodusMapping("c","legacy-enrollment",NodusResourceType.NOTE,"","legacy-enrollment-wire","enrollment:legacy-fixture",id)))
        assertNull(db.noteDao.getById(id).first()!!.taskList.single().localKey)
        notes.patchEditorText(id,"\uFEFFtitle","\uFEFFsource")
        val row=db.noteDao.getById(id).first()!!
        assertNotNull(row.taskList.single().localKey)
        assertEquals("\uFEFFtitle",row.title);assertEquals("\uFEFFsource",row.content)
        assertEquals(row,graph(dao.latestCapture("c")!!.afterBody).notes.single())
        compile()
        val root=dao.mappingByLocalRow("c",NodusResourceType.NOTE,id)!!
        val operation=dao.operations("c").single()
        val proposed=NodusJson.decode(V2CreateNote.serializer(),wireString(operation.body!!))
        assertEquals(WireField.Present("\uFEFFtitle"),proposed.title);assertEquals(WireField.Present("\uFEFFsource"),proposed.text)
        assertEquals(root.wireId,operation.path.substringAfterLast('/'));assertTrue(fake.sent.isEmpty())
        println("BOM_PRESERVATION safe SQL patch and same-mutation legacy-key normalization retain exact title/source")
    }

    @Test fun purgedCanonicalReadOnlyHidesLocalRowWithoutRebindingLossOrSendingPurge():Unit=runBlocking {
        val canonical=remote("1","\uFEFF\uFEFFretained title","\uFEFFretained source\r\n ")
        pull(canonical)
        val before=local()
        pull(canonical.copy(revision="2",state=NoteState.PURGED,title="",text=""))
        val after=local()
        assertEquals(before.copy(isDeleted=true,isHidden=true),after)
        assertTrue(dao.operations("c").isEmpty());assertTrue(fake.sent.isEmpty())
        assertEquals("2",dao.tracking("c",root().mappingId)!!.baseRevision)
    }

    @Test fun freshEnrollmentWholeRowSeedPreservesExistingRawBom():Unit=runBlocking {
        val id=db.noteDao.insert(Note(title="anchor",content="anchor").toEntity())
        // Seed a pre-existing raw row without a capture on this owned fixture, so the
        // fresh seed's actual empty-mapping/capture preconditions hold.
        assertEquals("UTF-8",db.noteDao.textEncoding())
        db.noteDao.patchEditorText(id,"\uFEFF\uFEFFtitle".toByteArray(),"\uFEFF\uFEFFsource".toByteArray(),946684800)
        assertEquals("\uFEFF\uFEFFsource",db.noteDao.getById(id).first()!!.content)
        assertTrue(dao.captures("c").isEmpty())
        bridge.seedFreshConnection()
        val row=db.noteDao.getById(id).first()!!
        assertEquals("\uFEFF\uFEFFtitle",row.title);assertEquals("\uFEFF\uFEFFsource",row.content)
        assertEquals(row,graph(dao.latestCapture("c")!!.afterBody).notes.single())
        compile()
        val proposed=NodusJson.decode(V2CreateNote.serializer(),wireString(dao.operations("c").single().body!!))
        assertEquals(WireField.Present(row.title),proposed.title);assertEquals(WireField.Present(row.content),proposed.text)
        assertTrue(fake.sent.isEmpty())
        println("BOM_PRESERVATION fresh connection seed keeps all BOMs in local row/capture/create proposal; no request sent")
    }
}
