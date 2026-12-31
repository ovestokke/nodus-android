package org.qosp.notes.data.sync.nodus.integration

import android.util.AtomicFile
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonNull
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.*
import org.qosp.notes.data.model.Reminder
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.preferences.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.*
import java.nio.file.Files
import javax.crypto.KeyGenerator

internal class MemoryPreferences:DataStore<Preferences> {
    private val mutex=Mutex()
    private val value=MutableStateFlow(emptyPreferences())
    override val data:Flow<Preferences> = value
    override suspend fun updateData(transform:suspend(Preferences)->Preferences):Preferences=mutex.withLock { transform(value.value).also{value.value=it} }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusControllerTest {
    private lateinit var db:AppDatabase
    private lateinit var directory:File
    private lateinit var credentials:NodusConfigurationStore
    private lateinit var preferences:PreferenceRepository
    private lateinit var bridge:NodusAppBridge
    private lateinit var bytes:NodusByteStore
    private lateinit var controller:NodusController
    private var clock=System.currentTimeMillis()
    private val changeQueries=mutableListOf<Map<String,String>>()
    private var scheduled=0
    private var allowed=true
    private var caps=NodusFixtures.capabilities
    private var authenticated=200
    private var setupByteProbeAvailable=true
    private var responseStatus=200
    private var noteResponseStatus=200
    private val sent=mutableListOf<NodusOutbox>()
    private val gets=mutableListOf<String>()
    private val pairingInputs=mutableListOf<PairingRedeemInput>()
    private var pairingStatus=200
    private val server=RoundTripServer()
    private var roundTrip=false
    private var conflict:V2Conflict?=null
    private var freshNote:V2Note?=null
    private var feedNote:V2Note?=null
    private var sendResponse:((NodusOutbox)->NodusHttpResult)?=null
    private val conflictQueries=mutableListOf<Map<String,String>>()
    private val http=object:NodusEngineTransport {
        override suspend fun get(configuration:NodusConfiguration,path:String,query:Map<String,String>):NodusHttpResult {
            assertFalse(db.inTransaction());gets+=path
            if(path=="/api/v2/changes")changeQueries+=query.toMap()
            if(path=="/api/v2/conflicts")conflictQueries+=query.toMap()
            if(roundTrip)return server.get(configuration,path,query)
            return when(path) {
                "/api/v2/capabilities" -> NodusHttpResult(200,caps.toByteArray())
                "/api/v2/changes" -> {
                    val note=feedNote
                    val revision=note?.revision ?: "0"
                    val events=if(note!=null && decimalCompare(revision,query["after"] ?: "0")>0)listOf(V2Event.Note(revision,"note",note)) else emptyList()
                    NodusHttpResult(authenticated,NodusJson.encode(V2Changes.serializer(),V2Changes(events,revision,revision,false)).toByteArray())
                }
                "/api/v2/conflicts" -> NodusHttpResult(200,NodusJson.encode(V2Conflicts.serializer(),V2Conflicts(listOfNotNull(conflict),if(conflict==null)"0" else "50",if(conflict==null)"0" else "50",false)).toByteArray())
                else -> if(noteResponseStatus==200) NodusHttpResult(200,NodusJson.encode(V2Note.serializer(),requireNotNull(freshNote)).toByteArray())
                    else NodusHttpResult(noteResponseStatus,"""{"error":"not found"}""".toByteArray())
            }
        }
        override suspend fun send(configuration:NodusConfiguration,operation:NodusOutbox):NodusHttpResult {
            assertFalse(db.inTransaction());sent+=operation
            sendResponse?.let { return it(operation) }
            return if(roundTrip)server.send(configuration,operation) else if(responseStatus==200)FakeNodusTransport.receipt(operation.path.split('/')[3].dropLast(1),operation.path.split('/')[4],"1") else NodusHttpResult(responseStatus,"""{"error":"unavailable"}""".toByteArray(),"1")
        }
    }
    private val pairing=object:NodusPairingTransport {
        override suspend fun redeem(origin:NodusOrigin,input:PairingRedeemInput):NodusHttpResult {
            pairingInputs+=input
            return if(pairingStatus==200) NodusHttpResult(200,NodusJson.encode(PairingRedeem.serializer(),PairingRedeem("paired-token.${input.credentialSecret}","paired-token")).toByteArray())
            else NodusHttpResult(pairingStatus,"""{"error":"unavailable"}""".toByteArray())
        }
    }
    private val binary=object:NodusBinaryTransport {
        override suspend fun upload(configuration:NodusConfiguration,operation:NodusOutbox,source:File):NodusHttpResult=server.upload(configuration,operation,source)
        override suspend fun download(configuration:NodusConfiguration,blobId:String):NodusDownload=error("not needed")
    }
    private val dao get()=db.nodusDao
    @Before fun setup():Unit=runBlocking {
        directory=Files.createTempDirectory("nodus-controller").toFile()
        db=Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java).allowMainThreadQueries().build()
        val key=KeyGenerator.getInstance("AES").apply{init(256)}.generateKey()
        credentials=NodusConfigurationStore(AtomicFile(File(directory,"configuration"))){key}
        preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true))
        preferences.set(CloudService.NODUS)
        bridge=NodusAppBridge(db,selected={preferences.get<CloudService>().first()==CloudService.NODUS}){credentials.configuration()}
        bytes=NodusByteStore(File(directory,"bytes"),publish={from,to->check(setupByteProbeAvailable);Files.createLink(to.toPath(),from.toPath());Unit},syncDirectory={})
        val service=NodusSyncService(db,bridge,{credentials.configuration()},bytes,http,binary,{assertFalse(db.inTransaction());ByteArrayInputStream(byteArrayOf(1,2,3))},now={clock})
        controller=NodusController(db,bridge,credentials,bytes,service,http,pairing,preferences,{allowed},{scheduled++})
    }
    @After fun close(){db.close();directory.deleteRecursively()}
    private suspend fun configure()=controller.configureFresh("https://notes.example","synthetic-token",true)

    @Test fun pairingPersistsExactUnknownRedemptionAndRetriesWithoutReplacingSecret():Unit=runBlocking {
        pairingStatus=503
        assertThrows(Exception::class.java){runBlocking{controller.pair("https://notes.example","23456-789AB",true)}}
        val pending=requireNotNull(credentials.pendingPairing())
        assertTrue(controller.status().pairingPending)
        pairingStatus=200
        controller.pair("https://notes.example","",true)
        assertEquals(2,pairingInputs.size)
        assertEquals(pairingInputs[0],pairingInputs[1])
        assertEquals(pending.requestId,pairingInputs[1].requestId)
        assertEquals(pending.credentialSecret,pairingInputs[1].credentialSecret)
        assertNull(credentials.pendingPairing())
        assertEquals("paired-token.${pending.credentialSecret}",credentials.configuration()!!.bearerToken)
        val status=controller.status()
        assertTrue(status.tokenSaved);assertFalse(status.pairingPending);assertFalse(status.active)
        assertNotNull(status.connectionId)
    }

    @Test fun selectionAndConfigurationNeverActivateWithoutSeparateConfirmation():Unit=runBlocking {
        assertNull(bridge.active())
        configure()
        val status=controller.status()
        assertNotNull(status.connectionId);assertTrue(status.tokenSaved);assertFalse(status.active);assertFalse(status.synchronized)
        assertTrue(dao.captures(status.connectionId!!).isEmpty())
        assertThrows(Exception::class.java){runBlocking{controller.activate(false)}}
        controller.activate(true)
        assertTrue(controller.status().active);assertTrue(controller.status().pending>0)
        withTimeout(5000) { assertTrue(controller.observeStatus().first().active) }
        assertEquals(1,scheduled)
        controller.execute()
        assertTrue(controller.status().synchronized)
        withTimeout(5000) { assertTrue(controller.observeStatus().first().synchronized) }
        controller.select(CloudService.NEXTCLOUD)
        assertNull(bridge.active());assertNull(controller.workerIfSelected());assertNull(controller.syncIfSelected())
        controller.select(CloudService.NODUS);assertNull(bridge.active())
    }

    @Test fun invalidOriginAuthCapabilitiesAndByteStoreFailClosed():Unit=runBlocking {
        for(origin in listOf("http://notes.example","https://notes.example/api/v2","https://user@notes.example")) assertThrows(Exception::class.java){runBlocking{controller.configureFresh(origin,"secret",true)}}
        authenticated=401
        assertThrows(Exception::class.java){runBlocking{configure()}}
        authenticated=200;caps="{}"
        assertThrows(Exception::class.java){runBlocking{configure()}}
        assertNull(dao.integration());assertTrue(sent.isEmpty())
        val unusable=NodusByteStore(File(directory,"bad-bytes"),publish={_,_->throw IOException("denied")},syncDirectory={})
        assertThrows(Exception::class.java){unusable.checkAvailable()}
        assertFalse(controller.status().active)
    }

    @Test fun freshConnectionsNeverReuseOwnerScopeAndDisconnectPreservesHistory():Unit=runBlocking {
        configure();controller.activate(true)
        val first=controller.status().connectionId!!
        val owner=dao.connection(first)!!.ownerKey
        controller.disconnect()
        assertNull(bridge.active());assertTrue(controller.status().tokenSaved)
        configure()
        val second=controller.status().connectionId!!
        assertNotEquals(first,second);assertNotEquals(owner,dao.connection(second)!!.ownerKey)
        assertTrue(dao.captures(first).isNotEmpty())
        controller.disconnect(true)
        assertNull(credentials.configuration());assertFalse(controller.status().synchronized)
        assertNotNull(dao.connection(first));assertNotNull(dao.connection(second))
    }

    @Test fun credentialReplacementRequiresConfirmationAndNeverReplaysOldUnknownWork():Unit=runBlocking {
        val localId=db.noteDao.insert(Note(title="unknown").toEntity())
        configure();controller.activate(true)
        responseStatus=503
        controller.execute()
        val original=sent.single()
        assertEquals(NodusOutboxState.UNKNOWN,dao.outbox(original.connectionId,original.operationId)!!.state)
        assertThrows(Exception::class.java){runBlocking{controller.replaceCredential("new-secret",false)}}
        controller.disconnect()
        bridge.mutate { db.noteDao.update(db.noteDao.getById(localId).first()!!.copy(title="inactive edit").toEntity()) }
        controller.replaceCredential("new-secret",true)
        assertFalse(controller.status().active)
        controller.activate(true);responseStatus=200
        val capture=dao.latestCapture(original.connectionId)!!
        assertEquals(credentials.configuration()!!.credentialEpoch,capture.credentialEpoch)
        assertTrue(capture.afterBody.contains("inactive edit"))
        controller.execute()
        assertEquals(1,sent.size)
        val retained=dao.outbox(original.connectionId,original.operationId)!!
        assertEquals(original.requestId,retained.requestId);assertEquals(original.credentialEpoch,retained.credentialEpoch)
        assertTrue(controller.status().unknown>0);assertFalse(controller.status().synchronized)
    }

    @Test fun restoredNoBackupIdentityCannotActivateRetainedConnection():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        File(directory,"configuration").delete()
        assertFalse(controller.status().active)
        assertThrows(Exception::class.java){runBlocking{controller.activate(true)}}
        assertNotNull(dao.connection(id));assertTrue(dao.captures(id).isNotEmpty())
    }

    @Test fun unsupportedAttachmentsAndNetworkPolicyNeverReportSynchronized():Unit=runBlocking {
        db.noteDao.insert(Note(title="oversized metadata",attachments=listOf(Attachment(fileName="x".repeat(1025),path="content://original"))).toEntity())
        configure();controller.activate(true);controller.execute()
        assertTrue(controller.status().blocked>0);assertFalse(controller.status().synchronized)
        assertEquals("content://original",db.noteDao.getAll(SortMethod.MODIFIED_DESC).first().single().attachments.single().path)
        allowed=false
        assertEquals(androidx.work.ListenableWorker.Result.retry(),controller.workerIfSelected())
        assertTrue(controller.status().issues.contains("network_policy"))
    }

    @Test fun conflictsShowExactEvidenceAndApplyUsesFreshRevisionWithoutDeletingLocalDraft():Unit=runBlocking {
        val localId=db.noteDao.insert(Note(title="retained local draft").toEntity())
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val config=credentials.configuration()!!
        val transfers=NodusAttachments(db,id,{config},bytes,http,binary)
        NodusCaptureCompiler(db,bridge,transfers).compile()
        val root=dao.mappingByLocalRow(id,NodusResourceType.NOTE,localId)!!
        val input=V2EditNote(config.deviceId,"original-request","1",title=WireField.Present("proposal"))
        val exact=NodusJson.encode(V2EditNote.serializer(),input)
        val proposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/${root.wireId}",input,exact)
        val old=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(id=root.wireId,revision="20")
        freshNote=old.copy(revision="41")
        conflict=V2Conflict("clash",ConflictState.PENDING,"","revision_mismatch",proposal,old)
        val evidence=controller.refreshConflicts().single()
        assertEquals("proposal",evidence.proposed)
        assertEquals(old.title,evidence.current)
        assertFalse(evidence.toString().contains("original-request"))
        assertTrue(controller.status().conflicted>0)
        assertThrows(Exception::class.java){runBlocking{controller.resolve("clash",true,false)}}
        controller.resolve("clash",true,true)
        val apply=dao.operations(id).single{it.path.endsWith("/apply")}
        assertEquals("41",NodusJson.decode(V2Apply.serializer(),wireString(apply.body!!)).expectedRevision)
        controller.resolve("clash",true,true)
        assertEquals(1,dao.operations(id).count{it.path.endsWith("/apply")})
        assertThrows(Exception::class.java){runBlocking{controller.resolve("clash",false,true)}}
        conflict=V2Conflict("discard-clash",ConflictState.PENDING,"","revision_mismatch",proposal,old)
        controller.refreshConflicts();controller.resolve("discard-clash",false,true)
        assertTrue(dao.operations(id).any{it.path.endsWith("/discard")})
        assertEquals("retained local draft",db.noteDao.getById(localId).first()!!.title)
        assertEquals(evidence.copy(resolutionPending=true),controller.conflictList().first{it.id=="clash"})
        assertTrue(dao.captures(id).isNotEmpty())
    }

    @Test fun keepCurrentCompletesThroughControllerWorkerAndProjectionWithoutLosingEvidence():Unit=runBlocking { resolveExistingConflict(false) }
    @Test fun useProposedCompletesThroughControllerWorkerAndProjectionWithoutLosingEvidence():Unit=runBlocking { resolveExistingConflict(true) }

    private suspend fun resolveExistingConflict(apply:Boolean) {
        val localId=db.noteDao.insert(Note(title="original").toEntity())
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val config=credentials.configuration()!!
        NodusCaptureCompiler(db,bridge,NodusAttachments(db,id,{config},bytes,http,binary)).compile()
        val root=dao.mappingByLocalRow(id,NodusResourceType.NOTE,localId)!!
        val original=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(id=root.wireId,revision="1",title="original",
            state=NoteState.LIVE,trashedAt=null,sourceTrashedAt=null,items=emptyList(),attachments=emptyList(),reminders=emptyList(),primaryReminderId=null,tagIds=emptyList(),notebookId=null)
        feedNote=original
        controller.execute()
        assertTrue(controller.status().synchronized)
        bridge.mutate { db.noteDao.update(db.noteDao.getById(localId).first()!!.copy(title="local proposal").toEntity()) }
        NodusCaptureCompiler(db,bridge,NodusAttachments(db,id,{config},bytes,http,binary)).compile()
        val edit=dao.operations(id).last { it.method=="PATCH" }
        val exact=edit.body!!.clone()
        val proposal=V2Proposal.Native("v2",edit.method,edit.path,NodusJson.decode(V2EditNote.serializer(),wireString(exact)),wireString(exact))
        feedNote=original.copy(revision="3",title="server version")
        conflict=V2Conflict("clash",ConflictState.PENDING,"","revision_mismatch",proposal,feedNote)
        sendResponse={ FakeNodusTransport.clash("clash","4") }
        controller.execute()
        assertEquals(1,controller.status().conflicted)
        assertEquals("local proposal",db.noteDao.getById(localId).first()!!.title)
        freshNote=feedNote
        controller.resolve("clash",apply,true)
        assertTrue(controller.conflictList().single().resolutionPending)
        sendResponse={
            if(apply) {
                feedNote=original.copy(revision="6",title="local proposal")
                FakeNodusTransport.receipt("note",root.wireId,"6")
            } else NodusHttpResult(200,"""{"conflictId":"clash","revision":"5","state":"discarded"}""".toByteArray())
        }
        controller.execute()
        assertEquals(if(apply)"local proposal" else "server version",db.noteDao.getById(localId).first()!!.title)
        assertTrue(controller.conflictList().isEmpty())
        assertTrue(controller.status().synchronized)
        assertArrayEquals(exact,dao.outbox(id,edit.operationId)!!.body)
        assertTrue(dao.captures(id).all { it.state=="COMPILED" && it.beforeBody.isEmpty() && it.afterBody.isEmpty() })
        assertTrue(conflictQueries.all { it["after"]=="0" })
    }

    @Test fun incompleteDiscoveryCannotReportUpToDateOrNoRemainingWork():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        controller.execute()
        assertTrue(controller.status().synchronized)
        val input=V2EditNote(credentials.configuration()!!.deviceId,"source","1",title=WireField.Present("proposal"))
        val proposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/n",input,NodusJson.encode(V2EditNote.serializer(),input))
        val resolved=V2Conflict("closed",ConflictState.DISCARDED,"","revision_mismatch",proposal,null)
        dao.storePage(id,NodusStream.CONFLICTS,"0",null,"1","2",true,emptyList(),listOf(NodusConflictRecord(id,"closed","discarded","",NodusJson.encode(V2Conflict.serializer(),resolved).toByteArray())))
        val status=controller.status()
        assertEquals(0,status.conflicted)
        assertTrue(status.conflictsLoading)
        assertTrue(status.pending>0)
        assertFalse(status.synchronized)
    }

    @Test fun backgroundSyncRefreshesResolutionStatesWithoutOpeningReview():Unit=runBlocking {
        configure();controller.activate(true)
        val input=V2EditNote(credentials.configuration()!!.deviceId,"source","1",title=WireField.Present("proposal"))
        val proposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/n",input,NodusJson.encode(V2EditNote.serializer(),input))
        conflict=V2Conflict("clash",ConflictState.PENDING,"","revision_mismatch",proposal,null)
        controller.refreshConflicts()
        conflict=V2Conflict("clash",ConflictState.DISCARDED,"","revision_mismatch",proposal,null)
        controller.execute()
        assertEquals("0",conflictQueries.last()["after"])
        assertEquals(0,controller.status().conflicted)
        assertTrue(controller.conflictList().isEmpty())
    }

    @Test fun multiFieldPatchesAndContentChangesShowEveryValueWithoutRequestMetadata():Unit=runBlocking {
        configure();controller.activate(true)
        val config=credentials.configuration()!!
        val old=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(id="n")
        val input=V2EditNote(config.deviceId,"private-request","1",title=WireField.Present("new title"),hidden=WireField.Present(true))
        val proposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/n",input,NodusJson.encode(V2EditNote.serializer(),input))
        conflict=V2Conflict("multi",ConflictState.PENDING,"","revision_mismatch",proposal,old)
        val view=controller.refreshConflicts().single()
        assertTrue(view.proposed!!.contains("new title"));assertTrue(view.proposed.contains("Hidden: true"))
        assertTrue(view.current!!.contains(old.title));assertTrue(view.current.contains("Hidden: ${old.hidden}"))
        assertFalse(view.toString().contains("private-request"));assertFalse(view.toString().contains(config.deviceId))
        val content=V2Content(config.deviceId,"private-content-request","1",NoteKind.TEXT,text=WireField.Present("replacement text"))
        conflict=V2Conflict("content",ConflictState.PENDING,"","revision_mismatch",V2Proposal.Native("v2","POST","/api/v2/notes/n/content",content,NodusJson.encode(V2Content.serializer(),content)),old)
        val contentView=controller.refreshConflicts().single { it.id=="content" }
        assertTrue(contentView.proposed!!.contains("replacement text"))
        assertFalse(contentView.toString().contains("private-content-request"))
    }

    @Test fun matchingArchiveReviewCanCloseWithoutSetupByteProbeAndDoesNotHideDifferentEditTime():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val cfg=credentials.configuration()!!
        val old=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(id="n",archived=true)
        suspend fun review(input:V2EditNote):NodusConflictView {
            val proposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/n",input,NodusJson.encode(V2EditNote.serializer(),input))
            conflict=V2Conflict(input.requestId,ConflictState.PENDING,"","revision_mismatch",proposal,old)
            return controller.refreshConflicts().single { it.id==input.requestId }
        }
        val patch=V2EditNote(cfg.deviceId,"archive", "1", archived=WireField.Present(true))
        assertTrue(review(patch).description.contains("already matched"))
        val other=review(patch.copy(requestId="changed-time",editedAt=WireField.Present("2024-01-01T00:00:00Z")))
        assertFalse(other.description.contains("already matched"));assertTrue(other.current!!.contains(old.editedAt))
        assertTrue(other.proposed!!.contains("2024-01-01T00:00:00Z"))
        setupByteProbeAvailable=false
        assertThrows(IllegalStateException::class.java) { runBlocking { controller.testConnection(cfg.origin.toString(),cfg.bearerToken) } }
        controller.resolve("archive",false,true)
        controller.resolve("archive",false,true)
        assertEquals("/api/v2/conflicts/archive/discard",dao.operations(id).single().path)
        assertEquals("pending",dao.conflict(id,"archive")!!.state)
    }

    @Test fun deletedItemApplyFailsClearlyButKeepCurrentRemainsAvailable():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val config=credentials.configuration()!!
        val input=V2Toggle(config.deviceId,"deleted-item-request","1",true)
        val proposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/n/items/missing/checked",input,NodusJson.encode(V2Toggle.serializer(),input))
        freshNote=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(id="n",items=emptyList())
        conflict=V2Conflict("deleted-item",ConflictState.PENDING,"","deleted_target",proposal,freshNote)
        controller.refreshConflicts()
        val error=assertThrows(IllegalArgumentException::class.java) {runBlocking{controller.resolve("deleted-item",true,true)}}
        assertEquals("conflict_target_deleted",error.message)
        assertTrue(dao.operations(id).isEmpty())
        controller.resolve("deleted-item",false,true)
        assertTrue(dao.operations(id).single().path.endsWith("/discard"))
    }

    @Test fun reviewListsOnlyPendingConflictsAndKeepsResolvedEvidence():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val input=V2EditNote(credentials.configuration()!!.deviceId,"source","1",title=WireField.Present("proposal"))
        val proposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/n",input,NodusJson.encode(V2EditNote.serializer(),input))
        for(state in listOf(ConflictState.APPLIED,ConflictState.DISCARDED,ConflictState.PENDING)) {
            conflict=V2Conflict(state.name.lowercase(),state,"","revision_mismatch",proposal,null)
            controller.refreshConflicts()
        }
        assertEquals(listOf("pending"),controller.conflictList().map { it.id })
        assertEquals(1,controller.status().conflicted)
        assertEquals(3,dao.conflicts(id).size)
    }

    @Test fun foreignNoteEditCanBeAppliedWithoutAnExistingLocalMapping():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val input=V2EditNote(credentials.configuration()!!.deviceId,"foreign-edit","1",title=WireField.Present("proposal"))
        val proposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/foreign-note",input,NodusJson.encode(V2EditNote.serializer(),input))
        freshNote=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(id="foreign-note",revision="41")
        conflict=V2Conflict("foreign-edit",ConflictState.PENDING,"","revision_mismatch",proposal,freshNote)
        controller.refreshConflicts();controller.resolve("foreign-edit",true,true)
        assertNotNull(dao.mappingByWire(id,NodusResourceType.NOTE,"foreign-note"))
        assertEquals("41",NodusJson.decode(V2Apply.serializer(),wireString(dao.operations(id).single().body!!)).expectedRevision)
    }

    @Test fun itemConflictApplyUsesFreshItemRevisionInsteadOfAggregateRevision():Unit=runBlocking {
        val localId=db.noteDao.insert(Note(title="item conflict",isList=true,taskList=listOf(NoteTask(0,"task",false))).toEntity())
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val config=credentials.configuration()!!
        NodusCaptureCompiler(db,bridge,NodusAttachments(db,id,{config},bytes,http,binary)).compile()
        val root=dao.mappingByLocalRow(id,NodusResourceType.NOTE,localId)!!
        val item=dao.childMappings(id,root.wireId).single { it.resourceType==NodusResourceType.ITEM }
        val input=V2Toggle(config.deviceId,"original-item-request","5",true)
        val proposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/${root.wireId}/items/${item.wireId}/checked",input,NodusJson.encode(V2Toggle.serializer(),input))
        val current=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(id=root.wireId,kind=NoteKind.CHECKLIST,revision="41",state=NoteState.LIVE,
            trashedAt=null,sourceTrashedAt=null,items=listOf(Item(item.wireId,"task",false,0,"17",false)),attachments=emptyList(),reminders=emptyList(),primaryReminderId=null)
        freshNote=current
        conflict=V2Conflict("item-clash",ConflictState.PENDING,"","revision_mismatch",proposal,current.copy(revision="40",items=current.items.map { it.copy(revision="5") }))
        val view=controller.refreshConflicts().single()
        assertTrue(view.title.startsWith("Checklist item in"))
        assertEquals("Completed",view.proposed)
        assertEquals("Not completed",view.current)
        assertFalse(view.toString().contains("original-item-request"))
        controller.resolve("item-clash",true,true)
        val apply=dao.operations(id).single { it.path=="/api/v2/conflicts/item-clash/apply" }
        assertEquals("17",NodusJson.decode(V2Apply.serializer(),wireString(apply.body!!)).expectedRevision)
    }

    @Test fun reviewObservesReplacementEvenWhenConflictCountDoesNotChange():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val note=NodusJson.decode(V2Note.serializer(),NodusFixtures.note)
        val edit=V2EditNote(credentials.deviceId(),"source","1",title=WireField.Present("new"))
        val proposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/${note.id}",edit,NodusJson.encode(V2EditNote.serializer(),edit))
        fun row(key:String,state:ConflictState):NodusConflictRecord {
            val body=V2Conflict(key,state,"","revision_conflict",proposal,note)
            return NodusConflictRecord(id,key,state.name.lowercase(),"",NodusJson.encode(V2Conflict.serializer(),body).toByteArray())
        }
        dao.storePage(id,NodusStream.CONFLICTS,"0",null,"1","1",false,emptyList(),listOf(row("A",ConflictState.PENDING)))
        val initial=CompletableDeferred<Unit>()
        val replacement=async { withTimeout(5000) { controller.observeReview().first { (status,rows) ->
            if(rows.singleOrNull()?.id=="A") initial.complete(Unit)
            status.conflicted==1 && rows.singleOrNull()?.id=="B"
        } } }
        withTimeout(5000){initial.await()}
        dao.storePage(id,NodusStream.CONFLICTS,"1",null,"2","2",false,emptyList(),listOf(row("A",ConflictState.DISCARDED),row("B",ConflictState.PENDING)))
        assertEquals("B",replacement.await().second.single().id)
    }

    @Test fun oldFailedTrashAppliesSettleOncePerConflictWithoutLosingReceipts():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val engine=NodusCoordinator(db,id,{credentials.configuration()},http,bytes)
        val note=NodusJson.decode(V2Note.serializer(),NodusFixtures.note)
        freshNote=note
        val trash=V2Trash(credentials.deviceId(),"original-trash","1")
        val proposal=V2Proposal.Native("v2","POST","/api/v2/notes/${note.id}/trash",trash,NodusJson.encode(V2Trash.serializer(),trash))
        val mapping=NodusMapping(id,newNodusId(),NodusResourceType.NOTE,"",note.id,newNodusId(),null)
        dao.addMappings(id,listOf(mapping))
        fun clash(key:String)=V2Conflict(key,ConflictState.PENDING,if(key=="parent") "" else "parent","invalid_state",proposal,note)
        conflict=clash("parent");controller.refreshConflicts()
        // Recreate three failed 1.6.1 applies. Each receipt names a different child.
        repeat(3) { i ->
            engine.applyConflict(mapping.mappingId,"parent",note.revision)
            sendResponse={FakeNodusTransport.clash("child-$i")};engine.drain()
            conflict=clash("child-$i");controller.refreshConflicts()
        }
        assertEquals(4,controller.conflictList().size)
        for(key in listOf("parent","child-0","child-1","child-2")) {
            conflict=clash(key)
            repeat(2){engine.discoverConflicts(refresh=true,settleSatisfiedProposals=true)}
        }
        val choices=dao.operations(id).filter { it.path.endsWith("/discard") }
        assertEquals(4,choices.size);assertEquals(4,choices.map { it.requestId }.distinct().size)
        assertEquals(4,controller.conflictList().count { it.resolutionPending })
        sendResponse={op -> NodusHttpResult(200,"""{"conflictId":"${op.path.split('/')[4]}","revision":"10","state":"discarded"}""".toByteArray())}
        engine.drain();assertTrue(controller.conflictList().isEmpty());assertEquals(3,dao.operations(id).count { it.path.endsWith("/apply") })
    }

    @Test fun clientTextStaysRevisionGuardedAndDifferentTrashDateDoesNotReplayTrash():Unit=runBlocking {
        configure();controller.activate(true)
        val config=credentials.configuration()!!;val id=controller.status().connectionId!!
        val trashed=NodusJson.decode(V2Note.serializer(),NodusFixtures.note)
        val edit=V2EditNote(config.deviceId,"source","1",text=WireField.Present("exact local"))
        val live=trashed.copy(state=NoteState.LIVE,trashedAt=null,text="exact local")
        freshNote=live
        conflict=V2Conflict("edit",ConflictState.PENDING,"","revision_conflict",V2Proposal.Native("v2","PATCH","/api/v2/notes/${live.id}",edit,NodusJson.encode(V2EditNote.serializer(),edit)),live.copy(text="older"))
        controller.refreshConflicts();controller.resolve("edit",true,true)
        assertTrue(dao.operations(id).single().path.endsWith("/apply"))
        val trash=V2Trash(config.deviceId,"trash","1",WireField.Present("2024-03-02T00:00:00Z"))
        conflict=V2Conflict("date",ConflictState.PENDING,"","invalid_state",V2Proposal.Native("v2","POST","/api/v2/notes/${trashed.id}/trash",trash,NodusJson.encode(V2Trash.serializer(),trash)),trashed)
        freshNote=trashed
        NodusCoordinator(db,id,{credentials.configuration()},http,bytes).discoverConflicts(refresh=true,settleSatisfiedProposals=true)
        assertTrue(controller.conflictList().single{it.id=="date"}.clientUnavailable)
        assertThrows(IllegalArgumentException::class.java){runBlocking{controller.resolve("date",true,true)}}
        assertEquals(1,dao.operations(id).size)
    }

    @Test fun unmappedConflictCanBeDiscardedWithoutReadingTarget():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val config=credentials.configuration()!!
        val input=V2CreateNote(config.deviceId,"foreign-request",NoteKind.TEXT)
        val proposal=V2Proposal.Native("v2","PUT","/api/v2/notes/foreign-note",input,NodusJson.encode(V2CreateNote.serializer(),input))
        conflict=V2Conflict("foreign-clash",ConflictState.PENDING,"","deleted_dependency",proposal,null)
        controller.refreshConflicts()
        assertNull(dao.mappingByWire(id,NodusResourceType.NOTE,"foreign-note"))
        controller.resolve("foreign-clash",false,true)
        val discard=dao.operations(id).single { it.path=="/api/v2/conflicts/foreign-clash/discard" }
        assertEquals(config.deviceId,NodusJson.decode(V2Discard.serializer(),wireString(discard.body!!)).deviceId)
        assertNotNull(dao.mappingByWire(id,NodusResourceType.NOTE,"foreign-note"))
        assertFalse(gets.contains("/api/v2/notes/foreign-note"))
    }

    @Test fun canonicalHistoricalConflictIsReviewableAndDiscardableButApplyIsRejectedLocally():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val raw="{not executable legacy json"
        conflict=V2Conflict("historical-clash",ConflictState.PENDING,"","retained",
            V2Proposal.Historical("v1",true,raw),null,JsonNull)
        val view=controller.refreshConflicts().single()
        assertTrue(view.historical)
        assertFalse(view.toString().contains(raw))
        val reads=gets.size
        assertThrows(IllegalStateException::class.java){runBlocking{controller.resolve("historical-clash",true,true)}}
        assertEquals(reads,gets.size)
        assertTrue(dao.operations(id).none{it.path.contains("historical-clash")})
        controller.resolve("historical-clash",false,true)
        val discard=dao.operations(id).single { it.path=="/api/v2/conflicts/historical-clash/discard" }
        assertEquals(credentials.configuration()!!.deviceId,NodusJson.decode(V2Discard.serializer(),wireString(discard.body!!)).deviceId)
        assertEquals(raw,((NodusJson.decode(V2Conflict.serializer(),wireString(dao.conflict(id,"historical-clash")!!.body)).operation) as V2Proposal.Historical).rawOperation)
        assertFalse(gets.any{it.startsWith("/api/v2/notes/") || it.startsWith("/api/v2/tags/") || it.startsWith("/api/v2/notebooks/") || it.startsWith("/api/v2/blobs/")})
    }

    @Test fun retainedOldShapeHistoricalRowKeepsExactBytesAndCanOnlyBeDiscarded():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val old="""{"id":"old-history","state":"pending","parent":"","reason":"retained","operation":{"apiVersion":"v1","method":"PATCH","path":"/api/v1/notes/n","input":{"deviceId":"d","requestId":"r","expectedRevision":"1"},"submittedBody":"exact"},"snapshot":null}""".toByteArray()
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO nodus_conflicts(connectionId,conflictId,state,parentId,body) VALUES(?,?,?,?,?)",
            arrayOf(id,"old-history","pending","",old)
        )
        assertTrue(controller.conflictList().single().historical)
        conflict=V2Conflict("old-history",ConflictState.PENDING,"","retained",
            V2Proposal.Historical("v1",true,"canonical replacement"),null,JsonNull)
        controller.refreshConflicts()
        assertArrayEquals(old,dao.conflict(id,"old-history")!!.body)
        assertThrows(IllegalStateException::class.java){runBlocking{controller.resolve("old-history",true,true)}}
        assertArrayEquals(old,dao.conflict(id,"old-history")!!.body)
        controller.resolve("old-history",false,true)
        assertTrue(dao.operations(id).any{it.path=="/api/v2/conflicts/old-history/discard"})
        assertArrayEquals(old,dao.conflict(id,"old-history")!!.body)
        conflict=V2Conflict("old-history",ConflictState.DISCARDED,"","retained",
            V2Proposal.Historical("v1",true,"canonical replacement"),null,JsonNull)
        controller.refreshConflicts()
        assertEquals("discarded",dao.conflict(id,"old-history")!!.state)
        assertArrayEquals(old,dao.conflict(id,"old-history")!!.body)
    }

    @Test fun retainedQueuedHistoricalApplyIsQuarantinedAndDoesNotBlockDiscard():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val config=credentials.configuration()!!
        val mapping=NodusMapping(id,newNodusId(),NodusResourceType.NOTE,"","queued-note",newNodusId(),null)
        dao.addMappings(id,listOf(mapping))
        val input=V2EditNote(config.deviceId,"old-apply-source","1",title=WireField.Present("proposal"))
        val proposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/queued-note",input,NodusJson.encode(V2EditNote.serializer(),input))
        val native=V2Conflict("queued-history",ConflictState.PENDING,"","revision_mismatch",proposal,null)
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO nodus_conflicts(connectionId,conflictId,state,parentId,body) VALUES(?,?,?,?,?)",
            arrayOf(id,"queued-history","pending","",NodusJson.encode(V2Conflict.serializer(),native).toByteArray())
        )
        val apply=NodusCoordinator(db,id,{credentials.configuration()},http,bytes).applyConflict(mapping.mappingId,"queued-history","2")
        assertEquals(NodusOutboxState.PREPARED,dao.outbox(id,apply)!!.state)
        val old="""{"id":"queued-history","state":"pending","parent":"","reason":"retained","operation":{"apiVersion":"v1","method":"PATCH","path":"/api/v1/notes/queued-note","input":{"deviceId":"d","requestId":"r","expectedRevision":"1"},"submittedBody":"exact"},"snapshot":null}""".toByteArray()
        db.openHelper.writableDatabase.execSQL(
            "UPDATE nodus_conflicts SET body=? WHERE connectionId=? AND conflictId=?",
            arrayOf(old,id,"queued-history")
        )
        controller.resolve("queued-history",false,true)
        assertEquals(NodusOutboxState.RETIRED,dao.outbox(id,apply)!!.state)
        assertEquals("manual:historical_operation",dao.latestEvidence(id,apply)!!.errorCode)
        assertTrue(dao.operations(id).any{it.path=="/api/v2/conflicts/queued-history/discard" && it.state==NodusOutboxState.PREPARED})
        assertTrue(sent.none{it.path=="/api/v2/conflicts/queued-history/apply"})
        assertArrayEquals(old,dao.conflict(id,"queued-history")!!.body)
    }

    @Test fun nullSnapshotV2NoteCreateCanApplyWithAbsentTargetSentinelAfterDependencyRepair():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val config=credentials.configuration()!!
        val input=V2CreateNote(config.deviceId,"dependency-repair",NoteKind.TEXT,tagIds=WireField.Present(listOf("repaired-tag")))
        val proposal=V2Proposal.Native("v2","PUT","/api/v2/notes/repaired-note",input,NodusJson.encode(V2CreateNote.serializer(),input))
        conflict=V2Conflict("repairable-create",ConflictState.PENDING,"","dependency_deleted",proposal,null)
        noteResponseStatus=404
        controller.refreshConflicts();controller.resolve("repairable-create",true,true)
        val apply=dao.operations(id).single { it.path=="/api/v2/conflicts/repairable-create/apply" }
        assertEquals("0",NodusJson.decode(V2Apply.serializer(),wireString(apply.body!!)).expectedRevision)
        assertNotNull(dao.mappingByWire(id,NodusResourceType.NOTE,"repaired-note"))
        assertTrue(gets.contains("/api/v2/notes/repaired-note"))
    }

    @Test fun failedPassPersistsVisibleStatusInsteadOfClaimingLastSuccessfulState():Unit=runBlocking {
        configure();controller.activate(true);controller.execute()
        assertTrue(controller.status().synchronized)
        caps="{}";controller.execute()
        assertFalse(controller.status().synchronized)
        assertTrue(controller.status().blocked>0)
        assertNotNull(dao.integration()!!.lastError)
    }

    @Test fun selectedNodusManualSyncNeverFallsThroughLegacyBackend():Unit=runBlocking {
        val legacy=mockk<org.qosp.notes.data.sync.core.BackendProvider>(relaxed=true)
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        try {
            val repository=org.qosp.notes.data.repo.NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,legacy,mockk(relaxed=true),mockk(relaxed=true),org.qosp.notes.di.SyncScope(scope),mockk(relaxed=true),bridge,controller)
            assertTrue(repository.syncNotes() is org.qosp.notes.data.sync.core.GenericError)
            verify(exactly=0){legacy.isSyncing}
            verify(exactly=0){legacy.syncProvider}
        } finally {scope.cancel()}
    }

    @Test fun authenticatedRealmGuardsRetainedScopesAndExplicitOriginMoves():Unit=runBlocking {
        db.noteDao.insert(Note(title="retained").toEntity())
        configure();val original=dao.connection(controller.status().connectionId!!)!!
        assertEquals("realm-fixture",original.realmId)
        controller.activate(true)
        caps=caps.replace("realm-fixture","other-realm")
        controller.execute()
        assertTrue(sent.isEmpty());assertFalse(controller.status().synchronized)
        val credential=credentials.configuration()!!
        assertThrows(Exception::class.java){runBlocking{controller.replaceCredential("other",true)}}
        assertEquals(credential.credentialEpoch,credentials.configuration()!!.credentialEpoch)
        configure();val separate=dao.connection(controller.status().connectionId!!)!!
        assertNotEquals(original.connectionId,separate.connectionId)
        assertNotEquals(original.ownerKey,separate.ownerKey);assertEquals("other-realm",separate.realmId)
        val reads=gets.size
        controller.reviewConnection(original.connectionId)
        assertEquals(reads,gets.size);assertFalse(controller.status().active);assertFalse(controller.status().tokenSaved)
        controller.refreshConflicts();assertEquals(reads,gets.size)
        assertThrows(Exception::class.java){runBlocking{controller.activate(true)}}
        assertEquals(reads,gets.size)
        assertThrows(Exception::class.java){runBlocking{controller.replaceCredential("same-realm-token",true,"https://moved.example")}}
        caps=NodusFixtures.capabilities
        controller.replaceCredential("same-realm-token",true,"https://moved.example")
        val rebound=dao.connection(original.connectionId)!!
        assertEquals(original.realmId,rebound.realmId);assertEquals(original.ownerKey,rebound.ownerKey)
        assertEquals("https://moved.example/",rebound.origin)
        assertNotEquals(original.credentialEpoch,rebound.credentialEpoch)
        assertFalse(controller.status().active)
        controller.activate(true);assertTrue(controller.status().active)
        assertEquals(2,controller.retainedConnections().size)
    }

    @Test fun restoredServerRealmRotationQuarantinesUnknownWorkAndBootstrapsSeparateScopeFromZero():Unit=runBlocking {
        db.noteDao.insert(Note(title="recovery draft").toEntity())
        configure();controller.activate(true);responseStatus=503;controller.execute()
        val old=dao.connection(controller.status().connectionId!!)!!
        val unknown=dao.operations(old.connectionId).single()
        assertEquals(NodusOutboxState.UNKNOWN,unknown.state)
        dao.storePage(old.connectionId,NodusStream.CHANGES,"0",null,"999999","999999",false,emptyList(),emptyList())
        caps=caps.replace("realm-fixture","restored-realm")
        clock+=120000;controller.execute()
        assertFalse(controller.status().active);assertFalse(controller.status().tokenSaved)
        assertTrue(controller.status().issues.contains("realm_changed_fresh_connection_required"))
        val reads=gets.size
        controller.workerIfSelected()
        assertThrows(Exception::class.java){runBlocking{controller.activate(true)}}
        assertEquals(reads,gets.size);assertEquals(1,sent.size)
        assertNotNull(dao.connection(old.connectionId)!!.inactiveGraph)
        assertThrows(Exception::class.java){runBlocking{controller.replaceCredential("replacement",true)}}
        controller.configureFresh("https://notes.example","replacement",true)
        val fresh=dao.connection(controller.status().connectionId!!)!!
        assertNotEquals(old.connectionId,fresh.connectionId);assertNotEquals(old.ownerKey,fresh.ownerKey)
        assertNotEquals(old.credentialEpoch,fresh.credentialEpoch)
        assertEquals("restored-realm",fresh.realmId)
        assertNull(dao.cursor(fresh.connectionId,"v2",NodusStream.CHANGES))
        changeQueries.clear();responseStatus=200;controller.activate(true);controller.execute()
        assertTrue(changeQueries.isNotEmpty());assertTrue(changeQueries.all{it["after"]=="0"})
        assertEquals("999999",dao.cursor(old.connectionId,"v2",NodusStream.CHANGES)!!.cursor)
        assertEquals("0",dao.cursor(fresh.connectionId,"v2",NodusStream.CHANGES)!!.cursor)
        assertTrue(sent.drop(1).all{it.connectionId==fresh.connectionId && it.credentialEpoch==fresh.credentialEpoch})
        val retained=dao.outbox(old.connectionId,unknown.operationId)!!
        assertEquals(unknown.requestId,retained.requestId);assertEquals(unknown.credentialEpoch,retained.credentialEpoch)
        assertArrayEquals(unknown.body,retained.body);assertEquals(NodusOutboxState.UNKNOWN,retained.state)
    }

    @Test fun completeInventoryRoundTripsThroughConfigurationWorkerAndProjection():Unit=runBlocking {
        roundTrip=true
        val tag=db.tagDao.insert(Tag(" used tag "));db.tagDao.insert(Tag("unused"))
        val book=db.notebookDao.insert(Notebook("assigned"));db.notebookDao.insert(Notebook("empty"))
        val id=db.noteDao.insert(Note(title="raw title",content="# raw **text**\n",isList=false,
            taskList=listOf(NoteTask(31,"inactive checked",true),NoteTask(32,"inactive unchecked",false)),
            isArchived=true,isPinned=true,isHidden=true,isMarkdownEnabled=false,isCompactPreview=true,screenAlwaysOn=true,
            creationDate=946684800,modifiedDate=946684900,isDeleted=true,deletionDate=946685000,
            color=org.qosp.notes.data.model.NoteColor.Purple,notebookId=book,
            attachments=listOf(Attachment(Attachment.Type.AUDIO,"content://source"," raw description ","../../source.mp3"))).toEntity())
        db.noteTagDao.insert(NoteTagJoin(tag,id))
        db.reminderDao.insert(Reminder("one",id,946685100));db.reminderDao.insert(Reminder("two",id,946685200))
        db.noteDao.insert(Note(title="private",isLocalOnly=true).toEntity())
        val original=db.noteDao.getById(id).first()!!
        configure();controller.activate(true)
        var result:androidx.work.ListenableWorker.Result
        var attempts=0
        do { result=controller.workerIfSelected()!!;assertTrue(++attempts<20) } while(result==androidx.work.ListenableWorker.Result.retry())
        assertTrue(controller.status().synchronized)
        assertEquals(1,server.notes.size);assertEquals(2,server.tags.size);assertEquals(2,server.books.size)
        val projected=db.noteDao.getById(id).first()!!
        assertEquals(original.copy(attachments=projected.attachments,reminders=original.reminders.mapIndexed { index,row -> row.copy(alarmFingerprint=projected.reminders[index].alarmFingerprint) },taskList=original.taskList.mapIndexed { index,task -> task.copy(localKey=projected.taskList[index].localKey) }),projected)
        assertEquals(original.attachments.single().copy(path=projected.attachments.single().path,localKey=projected.attachments.single().localKey),projected.attachments.single())
        assertArrayEquals(byteArrayOf(1,2,3),File(java.net.URI(projected.attachments.single().path)).readBytes())
        assertFalse(sent.any{wireString(it.body ?: byteArrayOf()).contains("private")})
    }

    @Test fun resolvingConflictFamilyDiscardsPendingChildrenAndBlocksConcurrentResourceApply():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val config=credentials.configuration()!!
        val note=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(id="family-note",revision="20",state=NoteState.LIVE,trashedAt=null)
        freshNote=note
        val edit=V2EditNote(config.deviceId,"family-req","1",title=WireField.Present("client title"))
        val proposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/family-note",edit,NodusJson.encode(V2EditNote.serializer(),edit))
        conflict=V2Conflict("parent-c",ConflictState.PENDING,"","revision_mismatch",proposal,note);controller.refreshConflicts()
        conflict=V2Conflict("child-c",ConflictState.PENDING,"parent-c","revision_mismatch",proposal,note);controller.refreshConflicts()
        val otherEdit=V2EditNote(config.deviceId,"other-req","1",pinned=WireField.Present(true))
        val otherProposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/family-note",otherEdit,NodusJson.encode(V2EditNote.serializer(),otherEdit))
        conflict=V2Conflict("other-c",ConflictState.PENDING,"","revision_mismatch",otherProposal,note);controller.refreshConflicts()
        dao.putIntegration(dao.integration()!!.copy(retryAtMillis=clock+60_000))

        controller.resolve("parent-c",true,true)
        assertNull(dao.integration()!!.retryAtMillis)
        assertTrue(dao.operations(id).any { it.path=="/api/v2/conflicts/parent-c/apply" })
        assertTrue(dao.operations(id).any { it.path=="/api/v2/conflicts/child-c/discard" })
        val race=assertThrows(IllegalArgumentException::class.java){runBlocking{controller.resolve("other-c",true,true)}}
        assertEquals("resolution_already_pending",race.message)
    }

    @Test fun resolveAllKeepServerQueuesDiscardsForAllPendingConflictsAndClearsBackoff():Unit=runBlocking {
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val config=credentials.configuration()!!
        val note=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(id="n-all",state=NoteState.LIVE,trashedAt=null)
        val edit=V2EditNote(config.deviceId,"req-all","1",title=WireField.Present("local"))
        val proposal=V2Proposal.Native("v2","PATCH","/api/v2/notes/n-all",edit,NodusJson.encode(V2EditNote.serializer(),edit))
        conflict=V2Conflict("c-one",ConflictState.PENDING,"","revision_mismatch",proposal,note);controller.refreshConflicts()
        conflict=V2Conflict("c-two",ConflictState.PENDING,"","revision_mismatch",proposal,note);controller.refreshConflicts()
        dao.putIntegration(dao.integration()!!.copy(retryAtMillis=clock+60_000))

        controller.resolveAllKeepServer(true)
        assertNull(dao.integration()!!.retryAtMillis)
        assertEquals(setOf("/api/v2/conflicts/c-one/discard","/api/v2/conflicts/c-two/discard"),dao.operations(id).map { it.path }.toSet())
    }

    @Test fun checklistToggleDoesNotEmitRedundantNoteEditAndTextCoalesces():Unit=runBlocking {
        val localId=db.noteDao.insert(Note(title="list",isList=true,taskList=listOf(NoteTask(0,"Milk",false))).toEntity())
        configure();controller.activate(true)
        val id=controller.status().connectionId!!
        val config=credentials.configuration()!!
        val compiler=NodusCaptureCompiler(db,bridge,NodusAttachments(db,id,{config},bytes,http,binary))
        compiler.compile()
        val initialOps=dao.operations(id).size
        bridge.mutate {
            val current=db.noteDao.getById(localId).first()!!
            db.noteDao.update(current.copy(taskList=listOf(current.taskList.single().copy(content="Milky")),modifiedDate=current.modifiedDate+1).toEntity())
        }
        bridge.mutate {
            val current=db.noteDao.getById(localId).first()!!
            db.noteDao.update(current.copy(taskList=listOf(current.taskList.single().copy(content="Milky way")),modifiedDate=current.modifiedDate+2).toEntity())
        }
        assertEquals(1,dao.pendingCaptures(id,10).size)
        compiler.compile()
        val addedIntents=dao.intents(id).drop(initialOps).map(::decodeDraft)
        assertEquals(1,addedIntents.size)
        assertTrue(addedIntents.single().path.contains("/items/"))
        assertFalse(addedIntents.any { it.method=="PATCH" && !it.path.contains("/items/") })
    }

    @Test fun manualSyncNowBypassesRetryBackoffAndDrainsMultiStepQueueInOneCall():Unit=runBlocking {
        roundTrip=true
        val tag=db.tagDao.insert(Tag("shopping"))
        val book=db.notebookDao.insert(Notebook("home"))
        val id=db.noteDao.insert(Note(title="dinner",content="- [ ] potatoes",notebookId=book).toEntity())
        db.noteTagDao.insert(NoteTagJoin(tag,id))
        configure();controller.activate(true)
        dao.putIntegration(dao.integration()!!.copy(retryAtMillis=clock+60_000))

        // Background sync respects retry backoff.
        assertEquals(androidx.work.ListenableWorker.Result.retry(),controller.workerIfSelected())
        assertTrue(server.notes.isEmpty())

        // Manual Sync now clears backoff and drains tag, notebook, note, and projection in a single call.
        assertEquals(org.qosp.notes.data.sync.core.Success,controller.syncIfSelected(force=true))
        assertNull(dao.integration()!!.retryAtMillis)
        val finalStatus=controller.status()
        assertTrue(finalStatus.synchronized)
        assertTrue(finalStatus.recentLog.any { it.contains("Sync now") && it.contains("sent") })
        assertEquals("",finalStatus.pendingSummary)
        assertEquals(1,server.notes.size)
        assertEquals(1,server.tags.size)
        assertEquals(1,server.books.size)
    }

    @Test fun autoSyncDefersWhileEditorIsOpenAndFiresImmediatelyOnClose():Unit=runBlocking {
        scheduled=0
        controller.onEditorStarted()
        controller.onLocalChangeRecorded()
        controller.onLocalChangeRecorded()
        assertEquals(0,scheduled)

        controller.onEditorStopped()
        assertEquals(1,scheduled)

        // Closing again without new edits does not schedule redundant syncs.
        controller.onEditorStarted()
        controller.onEditorStopped()
        assertEquals(1,scheduled)

        // Changes outside the editor trigger background sync immediately.
        controller.onLocalChangeRecorded()
        assertEquals(2,scheduled)
    }

    @Test fun pastRemindersOnLiveNotesDoNotKeepAlarmBacklogOrSyncPending():Unit=runBlocking {
        roundTrip=true
        val noteId=db.noteDao.insert(Note(title="past reminder note").toEntity())
        val pastEpoch=java.time.Instant.now().epochSecond-3600
        db.reminderDao.insert(Reminder("already fired",noteId,pastEpoch))
        configure();controller.activate(true)
        assertEquals(org.qosp.notes.data.sync.core.Success,controller.syncIfSelected(force=true))
        assertEquals(0,db.reminderDao.alarmBacklog())
        val status=controller.status()
        assertTrue(status.synchronized)
        assertFalse("alarm_reconciliation_pending" in status.issues)
        assertEquals(0,status.pending)
    }
}

private class RoundTripServer:NodusEngineTransport,NodusBinaryTransport {
    val notes=mutableMapOf<String,V2Note>()
    val tags=mutableMapOf<String,V2Tag>()
    val books=mutableMapOf<String,V2Notebook>()
    private val blobs=mutableMapOf<String,V2Blob>()
    private val events=mutableListOf<V2Event>()
    private var revision=0
    private val time="2000-01-01T00:00:00Z"
    private fun <T> WireField<T>.value()=(this as WireField.Present<T>).value
    override suspend fun get(configuration:NodusConfiguration,path:String,query:Map<String,String>):NodusHttpResult=when(path) {
        "/api/v2/capabilities" -> NodusHttpResult(200,NodusFixtures.capabilities.toByteArray())
        "/api/v2/changes" -> {
            val after=query["after"]!!.toInt();val until=query["until"]?.toInt() ?: revision
            val eligible=events.filter{it.revision.toInt() in (after+1)..until}
            val page=eligible.take(query["limit"]?.toInt() ?: 100);val more=eligible.size>page.size
            NodusHttpResult(200,NodusJson.encode(V2Changes.serializer(),V2Changes(page,if(more)page.last().revision else until.toString(),until.toString(),more)).toByteArray())
        }
        "/api/v2/conflicts" -> NodusHttpResult(200,NodusJson.encode(V2Conflicts.serializer(),V2Conflicts(emptyList(),revision.toString(),revision.toString(),false)).toByteArray())
        else -> NodusHttpResult(200,NodusJson.encode(V2Blob.serializer(),blobs.getValue(path.substringAfterLast('/'))).toByteArray())
    }
    override suspend fun send(configuration:NodusConfiguration,operation:NodusOutbox):NodusHttpResult {
        val pieces=operation.path.split('/');val id=pieces[4];val rev=(++revision).toString();val body=wireString(operation.body!!)
        when(pieces[3]) {
            "tags" -> {val input=NodusJson.decode(V2OrganizationCreate.serializer(),body);val value=V2Tag(id,input.name,rev,time,time,false);tags[id]=value;events+=V2Event.Tag(rev,"tag",value)}
            "notebooks" -> {val input=NodusJson.decode(V2OrganizationCreate.serializer(),body);val value=V2Notebook(id,input.name,rev,time,time,false);books[id]=value;events+=V2Event.Notebook(rev,"notebook",value)}
            "blobs" -> {
                val input=NodusJson.decode(V2BlobReserve.serializer(),body)
                blobs[id]=V2Blob(id,input.size,input.sha256,input.mediaType,BlobState.PENDING,rev,time)
                return NodusHttpResult(200,"""{"resourceType":"blob","resourceId":"$id","revision":"$rev","state":"pending"}""".toByteArray())
            }
            "notes" -> {
                val value=if(pieces.size==5) {
                    val input=NodusJson.decode(V2CreateNote.serializer(),body)
                    V2Note(id,input.kind,input.title.value(),input.text.value(),input.archived.value(),input.pinned.value(),input.hidden.value(),input.markdownEnabled.value(),input.color.value(),input.notebookId.value(),input.tagIds.value(),input.primaryReminderId.value(),
                        input.items.value().mapIndexed{position,item->Item(item.id,item.text.value(),item.checked.value(),position,rev,false)},rev,time,time,input.authoredAt.value(),input.editedAt.value(),if(input.state.value()==InitialNoteState.TRASH)NoteState.TRASH else NoteState.LIVE,
                        if(input.state.value()==InitialNoteState.TRASH)time else null,(input.sourceTrashedAt as? WireField.Present)?.value,input.attachments.value().mapIndexed { index,ref -> require(blobs.getValue(ref.blobId).state==BlobState.READY);V2Attachment(ref.id,ref.blobId,ref.kind,ref.description.value(),ref.fileName.value(),index,false) },input.reminders.value().map{V2Reminder(it.id,it.name.value(),it.dueAt,false)})
                } else if(pieces.last()=="order") {
                    val input=NodusJson.decode(V2AttachmentOrder.serializer(),body)
                    notes.getValue(id).copy(revision=rev,attachments=input.order.mapIndexed{position,ref->notes.getValue(id).attachments.first{it.id==ref}.copy(position=position)})
                } else {
                    val input=NodusJson.decode(V2AttachmentCreate.serializer(),body)
                    notes.getValue(id).copy(revision=rev,attachments=notes.getValue(id).attachments+V2Attachment(input.id,input.blobId,input.kind,input.description.value(),input.fileName.value(),0,false))
                }
                notes[id]=value;events+=V2Event.Note(rev,"note",value)
            }
        }
        return FakeNodusTransport.receipt(pieces[3].dropLast(1),id,rev)
    }
    override suspend fun upload(configuration:NodusConfiguration,operation:NodusOutbox,source:File):NodusHttpResult {
        val id=operation.path.split('/')[4];val rev=(++revision).toString()
        assertArrayEquals(byteArrayOf(1,2,3),source.readBytes())
        blobs[id]=blobs.getValue(id).copy(state=BlobState.READY,revision=rev)
        return NodusHttpResult(200,"""{"resourceType":"blob","resourceId":"$id","revision":"$rev","state":"ready"}""".toByteArray())
    }
    override suspend fun download(configuration:NodusConfiguration,blobId:String):NodusDownload=error("not needed")
}
