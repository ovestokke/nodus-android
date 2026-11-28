package org.qosp.notes.data.sync.nodus.integration

import androidx.room.Room
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.repo.NoteRepositoryImpl
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.di.SyncScope
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** Local format/retention boundaries; no native provider or canonical transport. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusCaptureLifetimeFormatTest {
    private lateinit var db:AppDatabase
    private lateinit var directory:File
    private lateinit var bridge:NodusAppBridge
    private lateinit var notes:NoteRepositoryImpl
    private lateinit var background:CoroutineScope
    private lateinit var compiler:NodusCaptureCompiler
    private val http=FakeNodusTransport()
    private val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
    private val dao get()=db.nodusDao
    @Before fun setup():Unit=runBlocking {
        directory=Files.createTempDirectory("nodus-capture-lifetime-format").toFile()
        Files.setPosixFilePermissions(directory.toPath(),PosixFilePermissions.fromString("rwx------"))
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(directory,"notes.db").path).allowMainThreadQueries().build()
        bridge=NodusAppBridge(db){config}
        dao.createConnection(NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="realm-fixture"));bridge.activate("c")
        background=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing}returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true),bridge)
        val bytes=NodusByteStore(File(directory,"bytes"),publish={from,to->Files.createLink(to.toPath(),from.toPath());Unit},syncDirectory={})
        val binary=object:NodusBinaryTransport {
            override suspend fun upload(configuration:NodusConfiguration,operation:NodusOutbox,source:File):NodusHttpResult=error("no network")
            override suspend fun download(configuration:NodusConfiguration,blobId:String):NodusDownload=error("no network")
        }
        compiler=NodusCaptureCompiler(db,bridge,NodusAttachments(db,"c",{config},bytes,http,binary))
    }
    @After fun close(){background.cancel();db.close();println("CAPTURE_LIFETIME_FORMAT_PRIVATE_ROOM path=${directory.path}")}
    private fun legacy(graph:LocalGraph):String = " \n"+localJson.encodeToString(JsonObject(localJson.encodeToJsonElement(graph).jsonObject.filterKeys{it!="lifetimes"}))+"\n "
    private suspend fun legacyFixture():Triple<Note,NodusMapping,NodusLocalCapture> {
        val path="content://synthetic/retained-v1"
        val id=db.noteDao.insertNodusPreservingText(Note(title="legacy",content="\uFEFFexact legacy\r\n\u0000tail  ",creationDate=100,modifiedDate=200,
            attachments=listOf(Attachment(Attachment.Type.GENERIC,path,"old","old.bin",localKey="legacy-ref"))).toEntity())
        val row=requireNotNull(db.noteDao.getById(id).first())
        val mapping=NodusMapping("c","legacy-map",NodusResourceType.NOTE,"","legacy-wire","legacy-key",id)
        dao.addMappings("c",listOf(mapping))
        val capture=NodusLocalCapture(connectionId="c",deviceId="device",credentialEpoch="epoch",generation=1,
            beforeBody=legacy(LocalGraph(listOf(row.copy(content="before legacy")),emptyList(),emptyList())),
            afterBody=legacy(LocalGraph(listOf(row),emptyList(),emptyList())),removedReminders="[]")
        val captureId=dao.addCapture(capture)
        return Triple(row,mapping,dao.captures("c").single{it.id==captureId})
    }
    @Test fun rawV1RetainsBytesAssetsAndOriginalDirtyScopeButCannotEnrollOrRebind():Unit=runBlocking {
        val (row,original,capture)=legacyFixture()
        assertEquals(1,localJson.decodeFromString<LocalGraph>(capture.afterBody).version)
        assertEquals(row,localJson.decodeFromString<LocalGraph>(capture.afterBody).notes.single())
        val projection=NodusProjection(db,"c")
        assertEquals("uncompiled_local_capture",projection.dirtyReason(NodusResourceType.NOTE,original.wireId,"2"))
        compiler.compile(1)
        val blocked=dao.captures("c").single()
        assertEquals("BLOCKED",blocked.state)
        assertEquals(capture.beforeBody,blocked.beforeBody);assertEquals(capture.afterBody,blocked.afterBody)
        assertEquals(row,db.noteDao.getById(row.id).first());assertEquals(listOf(original),dao.mappings("c"));assertTrue(dao.operations("c").isEmpty())
        assertTrue(bridge.retainedAttachmentPaths().contains(row.attachments.single().path))
        notes.setNodusNoteLocality(notes.observeNodusNoteTarget(row),true)
        // Remove the synthetic non-readable ref from the NEW enrollment only. The raw v1 copy stays protected.
        notes.removeEditorAttachment(row.id,row.attachments.single())
        notes.patchEditorText(row.id,content="CURRENT explicit lifetime")
        notes.setNodusNoteLocality(notes.observeNodusNoteTarget(requireNotNull(notes.getById(row.id).first())),false)
        val current=requireNotNull(dao.mappingByLocalRow("c",NodusResourceType.NOTE,row.id))
        compiler.compile(100)
        assertEquals("uncompiled_local_capture",projection.dirtyReason(NodusResourceType.NOTE,original.wireId,"2"))
        assertEquals("pending_or_unknown_operation",projection.dirtyReason(NodusResourceType.NOTE,current.wireId,"2"))
        assertEquals(1,dao.operations("c").size);assertEquals(current.mappingId,dao.operations("c").single().mappingId)
        assertEquals(capture.beforeBody,dao.captures("c").single{it.id==capture.id}.beforeBody)
        assertEquals(capture.afterBody,dao.captures("c").single{it.id==capture.id}.afterBody)
        assertEquals("BLOCKED",dao.captures("c").single{it.id==capture.id}.state)
        assertTrue(bridge.retainedAttachmentPaths().contains(row.attachments.single().path));assertTrue(http.sent.isEmpty())
    }
    @Test fun rawV1CheckpointIsReadableAndRetainedButActivationCannotInventLifetime():Unit=runBlocking {
        val (row,_,capture)=legacyFixture()
        bridge.deactivate();dao.checkpoint("c",capture.afterBody,"device","epoch","[]")
        assertTrue(bridge.retainedAttachmentPaths().contains(row.attachments.single().path))
        assertEquals("legacy_capture_scope_unknown",runCatching{bridge.activate("c")}.exceptionOrNull()?.message)
        assertEquals(capture.afterBody,dao.connection("c")!!.inactiveGraph)
        assertNull(dao.integration()!!.activeConnectionId);assertEquals(row,db.noteDao.getById(row.id).first())
        assertTrue(dao.operations("c").isEmpty());assertEquals(1,dao.captures("c").size)
    }
    @Test fun unknownVersionRetainsRawRecordsAndFailsClosedForCompilationCheckpointAndCleanup():Unit=runBlocking {
        val (row,original,capture)=legacyFixture()
        val future=capture.afterBody.replace("\"version\":1","\"version\":99")
        assertNotEquals(capture.afterBody,future)
        dao.updateCapture(capture.copy(afterBody=future))
        compiler.compile(1)
        assertEquals("BLOCKED",dao.captures("c").single().state);assertEquals(future,dao.captures("c").single().afterBody)
        assertEquals(capture.beforeBody,dao.captures("c").single().beforeBody)
        assertTrue(runCatching{bridge.retainedAttachmentPaths()}.isFailure)
        dao.checkpoint("c",future,"device","epoch","[]");dao.putIntegration(dao.integration()!!.copy(activeConnectionId=null))
        assertTrue(runCatching{bridge.cleanupEligible(row.id+999)}.isFailure)
        assertTrue(runCatching{bridge.activate("c")}.isFailure)
        assertEquals(future,dao.connection("c")!!.inactiveGraph);assertNull(dao.integration()!!.activeConnectionId)
        assertEquals(row,db.noteDao.getById(row.id).first());assertEquals(listOf(original),dao.mappings("c"));assertTrue(dao.operations("c").isEmpty())
    }
    @Test fun coalescingKeepsOneExplicitEnrollmentKeyAndLatestExactSource():Unit=runBlocking {
        val id=notes.insertNote(Note(title="initial",content="old",creationDate=100,modifiedDate=200))
        val root=requireNotNull(dao.mappingByLocalRow("c",NodusResourceType.NOTE,id));val initial=dao.captures("c").single()
        val current="\uFEFFCURRENT\r\n\u0000e\u0301  "
        notes.patchEditorText(id,title="CURRENT title",content=current)
        val capture=dao.captures("c").single();assertEquals(initial.id,capture.id);assertEquals(initial.beforeBody,capture.beforeBody)
        val graph=localJson.decodeFromString<LocalGraph>(capture.afterBody)
        assertEquals(2,graph.version);assertEquals(root.mappingId,graph.lifetime(id)!!.mappingId);assertEquals(root.localKey,graph.lifetime(id)!!.enrollmentKey)
        compiler.compile(1);compiler.compile(1)
        val create=dao.operations("c").single();assertEquals(root.mappingId,create.mappingId)
        val body=NodusJson.decode(V2CreateNote.serializer(),requireNotNull(create.body).toString(Charsets.UTF_8))
        assertEquals(WireField.Present(current),body.text);assertEquals(WireField.Present("CURRENT title"),body.title)
        assertEquals(listOf(root),dao.mappings("c"));assertEquals(current,db.noteDao.getById(id).first()!!.content)
    }
    @Test fun unboundV2PublicGraphCannotAllocateRootFromAbsence():Unit=runBlocking {
        val id=db.noteDao.insertNodusPreservingText(Note(title="no enrollment authority",content="retained",creationDate=100).toEntity())
        val row=requireNotNull(db.noteDao.getById(id).first())
        val capture=NodusLocalCapture(connectionId="c",deviceId="device",credentialEpoch="epoch",generation=1,
            beforeBody=localJson.encodeToString(LocalGraph(emptyList(),emptyList(),emptyList(),version=2)),
            afterBody=localJson.encodeToString(LocalGraph(listOf(row),emptyList(),emptyList(),version=2,lifetimes=listOf(LocalNoteLifetime(id)))),removedReminders="[]")
        dao.addCapture(capture);compiler.compile(1)
        assertEquals("BLOCKED",dao.captures("c").single().state);assertEquals(capture.afterBody,dao.captures("c").single().afterBody)
        assertEquals(row,db.noteDao.getById(id).first());assertTrue(dao.mappings("c").isEmpty());assertTrue(dao.operations("c").isEmpty())
    }
}
