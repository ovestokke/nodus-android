package org.qosp.notes.data.sync.nodus.integration

import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.*
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.mockk
import org.qosp.notes.ui.attachments.dialog.NodusAttachmentEditViewModel
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.NoteTask
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.data.sync.nodus.storage.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Disposable UNIT fixtures only; coordinated real-API fixtures have separate retention. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusAttachmentEditsTest {
    private lateinit var directory:File
    private lateinit var db:AppDatabase
    private lateinit var config:NodusConfiguration
    private lateinit var canonical:V2Note
    private var failSync=false
    private val dao get()=db.nodusDao
    private fun store()=NodusAttachmentDrafts(File(directory,"drafts")){dir->
        if(failSync)throw IOException("synthetic_disk_failure")
        java.nio.channels.FileChannel.open(dir.toPath(),java.nio.file.StandardOpenOption.READ).use{it.force(true)}
    }
    private fun edits()=NodusAttachmentEdits(db,NodusAppBridge(db){config},store())
    private fun openDb(){db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(directory,"db").path).allowMainThreadQueries().build()}
    private suspend fun local()=db.noteDao.getById(11).first()!!
    @Before fun setup():Unit=runBlocking {
        directory=Files.createTempDirectory("nodus-attachment-edit-unit").toFile();openDb()
        config=NodusConfiguration(NodusOrigin.parse("https://notes.example/"),"synthetic","epoch","device")
        dao.createConnection(NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="realm"))
        dao.putIntegration(NodusIntegrationState(configuredConnectionId="c",activeConnectionId="c",installationDeviceId="device",credentialEpoch="epoch",origin=config.origin.toString()))
        val refs=listOf(V2Attachment("a","shared",AttachmentKind.IMAGE,"first","one.png",0,false),V2Attachment("b","shared",AttachmentKind.IMAGE,"second","two.png",1,false),V2Attachment("c-ref","other",AttachmentKind.GENERIC,"third","three.pdf",2,false))
        canonical=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(id="n",revision="5",kind=NoteKind.TEXT,text="# Exact source  \n",title="Keep title",
            state=NoteState.LIVE,trashedAt=null,sourceTrashedAt=null,items=emptyList(),reminders=emptyList(),primaryReminderId=null,tagIds=emptyList(),notebookId=null,attachments=refs)
        db.noteDao.insert(Note(id=11,title="Keep title",content=canonical.text,taskList=listOf(NoteTask(7,"inactive task",true,"task-key")),
            attachments=refs.map{Attachment(Attachment.Type.valueOf(it.kind.name),"file:/retained/${it.blobId}",it.description,it.fileName,"key-${it.id}")}).toEntity())
        dao.addMappings("c",listOf(NodusMapping("c","root",NodusResourceType.NOTE,"","n","note-key",11))+refs.map{NodusMapping("c","map-${it.id}",NodusResourceType.ATTACHMENT,"n",it.id,"key-${it.id}",null)})
        val body=NodusJson.encode(V2Note.serializer(),canonical).toByteArray()
        dao.storePage("c",NodusStream.CHANGES,"0",null,"5","5",false,listOf(NodusSnapshot("c",NodusResourceType.NOTE,"n","5",body,false)),emptyList())
        dao.recordProjectionBase(NodusTracking("c","root",0,"5",body))
    }
    @After fun close(){db.close();directory.deleteRecursively()}
    private suspend fun success(draft:NodusAttachmentDraft,pull:Boolean=true) {
        val frozen=draft.frozen!!
        val body=FakeNodusTransport.receipt("note","n","6").body
        dao.recordOutcome(NodusEvidence("c",newNodusId(),frozen.operationId,"epoch",NodusEvidenceKind.RECEIPT,200,body,null,null))
        dao.retire("c",frozen.operationId)
        if(pull) {
            val input=NodusJson.decode(V2AttachmentEdit.serializer(),frozen.body)
            val note=canonical.copy(revision="6",attachments=canonical.attachments.map {if(it.id==draft.attachmentId)it.copy(fileName=(input.fileName as? WireField.Present)?.value ?: it.fileName,description=(input.description as? WireField.Present)?.value ?: it.description)else it})
            dao.storeCanonicalRead(NodusSnapshot("c",NodusResourceType.NOTE,"n","6",NodusJson.encode(V2Note.serializer(),note).toByteArray(),false))
        }
    }
    @Test fun metadataTargetsTheReferenceNotSharedBytesAndDoesNotReplaceTheLocalNote():Unit=runBlocking {
        val before=local()
        val opened=edits().openMetadata(11,"key-b").draft
        val staged=edits().stage(opened," new name.png ","new description").draft
        val queued=edits().queue(staged).draft
        val op=dao.operations("c").single()
        assertEquals("/api/v2/notes/n/attachments/b",op.path)
        val input=NodusJson.decode(V2AttachmentEdit.serializer(),wireString(op.body!!))
        assertEquals("5",input.expectedRevision);assertEquals(WireField.Present(" new name.png "),input.fileName)
        assertEquals(WireField.Absent,input.kind)
        assertEquals(before,local());assertFalse(edits().inspect(queued).canCloseConfirmed)
        success(queued)
        assertTrue(edits().inspect(queued).canCloseConfirmed)
        assertEquals(before,local()) // Canonical projection, not a whole-note editor copy, owns visible updates.
    }
    @Test fun changingOnlyFilenameDoesNotSubmitTheUnchangedDescriptionOrKind():Unit=runBlocking {
        val opened=edits().openMetadata(11,"key-a").draft
        val draft=edits().queue(edits().stage(opened,"renamed.svg",opened.description).draft).draft
        val input=NodusJson.decode(V2AttachmentEdit.serializer(),draft.frozen!!.body)
        assertEquals(WireField.Absent,input.description);assertEquals(WireField.Absent,input.kind)
        assertEquals(WireField.Present("renamed.svg"),input.fileName)
        assertEquals(local().attachments.first().description,opened.description)
    }
    @Test fun olderReceiptDoesNotClearOrCloseNewerInputAndDoesNotCreateAnotherRequest():Unit=runBlocking {
        val opened=edits().openMetadata(11,"key-a").draft
        val first=edits().queue(edits().stage(opened,"first.png","first edit").draft).draft
        val newer=edits().stage(first,"newer.png","keep this input").draft
        success(first)
        val state=edits().inspect(newer)
        assertEquals("newer_input_retained",state.code);assertFalse(state.canCloseConfirmed)
        assertEquals("newer.png",state.draft.fileName)
        val retry=edits().queue(state.draft)
        assertEquals(first.frozen,retry.draft.frozen);assertEquals(1,dao.operations("c").size)
        val fresh=edits().openMetadata(11,"key-a",explicitNew=true).draft
        assertEquals("6",fresh.observedRevision);assertEquals("first.png",fresh.fileName)
        assertNotEquals(first.id,fresh.id)
        assertEquals("newer.png",store().get(11,first.id).fileName)
    }
    @Test fun matchingCanonicalValuesAndConflictEvidenceAreNotSuccessReceipts():Unit=runBlocking {
        val draft=edits().queue(edits().stage(edits().openMetadata(11,"key-a").draft,"matching.png","same").draft).draft
        val note=canonical.copy(revision="6",attachments=canonical.attachments.map{if(it.id=="a")it.copy(fileName="matching.png",description="same")else it})
        dao.storeCanonicalRead(NodusSnapshot("c",NodusResourceType.NOTE,"n","6",NodusJson.encode(V2Note.serializer(),note).toByteArray(),false))
        assertFalse(edits().inspect(draft).canCloseConfirmed)
        val clash=FakeNodusTransport.clash("conflict","7")
        dao.recordOutcome(NodusEvidence("c",newNodusId(),draft.frozen!!.operationId,"epoch",NodusEvidenceKind.CONFLICT,409,clash.body,"conflict",null))
        dao.retire("c",draft.frozen.operationId)
        assertEquals("conflict_retained",edits().inspect(draft).code)
        assertFalse(edits().inspect(draft).canCloseConfirmed)
    }
    @Test fun diskFailureAfterPreparedPersistenceAndRoomReopenReuseExactIdentityAndBody():Unit=runBlocking {
        val staged=edits().stage(edits().openMetadata(11,"key-a").draft,"retained.png","retained").draft
        failSync=true
        assertThrows(IOException::class.java){runBlocking{edits().queue(staged)}}
        assertTrue(dao.operations("c").isEmpty())
        failSync=false
        val saved=store().get(11,staged.id)
        assertNotNull(saved.frozen)
        db.close();openDb()
        val resumed=edits().queue(saved).draft
        assertEquals(saved.frozen,resumed.frozen)
        assertEquals(saved.frozen!!.requestId,dao.operations("c").single().requestId)
        assertArrayEquals(saved.frozen.body.toByteArray(),dao.operations("c").single().body)
        assertEquals(saved,store().get(11,saved.id))
    }
    @Test fun epochChangeMakesRetainedInputReadOnlyWithoutRebuildingTheUnknownRequest():Unit=runBlocking {
        val draft=edits().queue(edits().stage(edits().openMetadata(11,"key-a").draft,"keep.png","private input").draft).draft
        val op=dao.operations("c").single()
        dao.recordOutcome(NodusEvidence("c",newNodusId(),op.operationId,"epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"retry_at:1"))
        config=NodusConfiguration(config.origin,"synthetic-replacement","new-epoch","device")
        dao.rotateCredentialEpoch("c","epoch","new-epoch")
        dao.putIntegration(dao.integration()!!.copy(credentialEpoch="new-epoch"))
        val resumed=edits().resume(11,draft.id)
        assertTrue(resumed.readOnly);assertEquals("keep.png",resumed.draft.fileName)
        assertThrows(IllegalArgumentException::class.java){runBlocking{edits().queue(resumed.draft)}}
        assertEquals(1,dao.operations("c").size);assertArrayEquals(op.body,dao.operations("c").single().body)
        assertEquals(draft.frozen,store().get(11,draft.id).frozen)
    }
    @Test fun orderContainsEveryLiveReferenceIdExactlyOnceAndNeverDropsANewReference():Unit=runBlocking {
        val opened=edits().openOrder(11).draft
        val changed=edits().stage(opened,"","",listOf("c-ref","a","b")).draft
        val queued=edits().queue(changed).draft
        val input=NodusJson.decode(V2AttachmentOrder.serializer(),queued.frozen!!.body)
        assertEquals(listOf("c-ref","a","b"),input.order)
        assertEquals(listOf("key-a","key-b","key-c-ref"),local().attachments.map{it.localKey})
        assertThrows(IllegalArgumentException::class.java){runBlocking{edits().stage(changed,"","",listOf("a","b"))}}
        val added=V2Attachment("new-ref","new-blob",AttachmentKind.GENERIC,"new","new.pdf",3,false)
        dao.addMappings("c",listOf(NodusMapping("c","map-new",NodusResourceType.ATTACHMENT,"n","new-ref","key-new",null)))
        db.noteDao.update(local().let{it.copy(attachments=it.attachments+Attachment(Attachment.Type.GENERIC,"file:/new","new","new.pdf","key-new"))}.toEntity())
        val note=canonical.copy(revision="6",attachments=canonical.attachments+added)
        dao.storeCanonicalRead(NodusSnapshot("c",NodusResourceType.NOTE,"n","6",NodusJson.encode(V2Note.serializer(),note).toByteArray(),false))
        assertTrue(edits().inspect(queued).readOnly)
        assertThrows(IllegalArgumentException::class.java){runBlocking{edits().queue(queued)}}
        assertEquals(4,local().attachments.size);assertEquals(changed.order,store().get(11,opened.id).order)
    }
    @Test fun earlierUnknownWriterBlocksANewIdentityAndExistingExpectationNeverAdvances():Unit=runBlocking {
        val draft=edits().stage(edits().openMetadata(11,"key-a").draft,"pending.png","pending").draft
        val other=NodusPlanning(db,"c").enqueue("root"){V2EditNote(it.deviceId,it.requestId,it.revision,title=WireField.Present("own earlier edit"))}
        assertThrows(IllegalArgumentException::class.java){runBlocking{edits().queue(draft)}}
        assertNull(store().get(11,draft.id).frozen)
        val receipt=FakeNodusTransport.receipt("note","n","6")
        dao.recordOutcome(NodusEvidence("c",newNodusId(),other,"epoch",NodusEvidenceKind.RECEIPT,200,receipt.body,null,null));dao.retire("c",other)
        val note=canonical.copy(revision="6",title="own earlier edit")
        dao.storeCanonicalRead(NodusSnapshot("c",NodusResourceType.NOTE,"n","6",NodusJson.encode(V2Note.serializer(),note).toByteArray(),false))
        val queued=edits().queue(draft).draft
        assertEquals("5",NodusJson.decode(V2AttachmentEdit.serializer(),queued.frozen!!.body).expectedRevision)
        assertEquals("5",queued.observedRevision)
    }
    @Test fun unknownSchemaAndMalformedDraftsAreRetainedForReadOnlyExportNotOverwritten():Unit=runBlocking {
        val draft=edits().openMetadata(11,"key-a").draft
        val file=File(File(directory,"drafts"),"11-${draft.id}.json")
        val future=file.readText().replace("\"schema\":1","\"schema\":999")
        file.writeText(future)
        assertNull(store().list(11).single().draft)
        assertThrows(IllegalArgumentException::class.java){runBlocking{edits().openMetadata(11,"key-a")}}
        assertEquals(future,store().export(11,draft.id).toString(Charsets.UTF_8));assertEquals(1,store().list(11).size)
        file.writeBytes(byteArrayOf(-1,0,1))
        assertNull(store().list(11).single().draft)
        assertArrayEquals(byteArrayOf(-1,0,1),store().export(11,draft.id))
    }
    @Test fun collidingIdsInAnotherRealmOpenTheOldDraftReadOnlyInsteadOfReplacingIt():Unit=runBlocking {
        val draft=edits().queue(edits().stage(edits().openMetadata(11,"key-a").draft,"keep realm input.png","keep").draft).draft
        dao.createConnection(NodusConnection("other","https://other.example/","other-owner","other-device","other-epoch",realmId="other-realm"))
        dao.addMappings("other",listOf(NodusMapping("other","other-root",NodusResourceType.NOTE,"","n","other-note",11))+canonical.attachments.map{NodusMapping("other","other-${it.id}",NodusResourceType.ATTACHMENT,"n",it.id,"key-${it.id}",null)})
        dao.storePage("other",NodusStream.CHANGES,"0",null,"5","5",false,listOf(NodusSnapshot("other",NodusResourceType.NOTE,"n","5",NodusJson.encode(V2Note.serializer(),canonical).toByteArray(),false)),emptyList())
        dao.putIntegration(NodusIntegrationState(configuredConnectionId="other",origin="https://other.example/"))
        val reopened=edits().openMetadata(11,"key-a")
        assertTrue(reopened.readOnly);assertEquals(draft.id,reopened.draft.id)
        assertEquals("keep realm input.png",reopened.draft.fileName)
        assertThrows(IllegalArgumentException::class.java){runBlocking{edits().queue(reopened.draft)}}
        assertTrue(dao.operations("other").isEmpty());assertEquals(draft.frozen,store().get(11,draft.id).frozen)
    }
    @Test fun deletedChosenReferenceIsReadOnlyEvenBeforeLocalProjectionCatchesUp():Unit=runBlocking {
        val draft=edits().stage(edits().openMetadata(11,"key-a").draft,"keep.png","keep").draft
        val note=canonical.copy(revision="6",attachments=canonical.attachments.map{if(it.id=="a")it.copy(deleted=true)else it.copy(position=it.position-1)})
        dao.storeCanonicalRead(NodusSnapshot("c",NodusResourceType.NOTE,"n","6",NodusJson.encode(V2Note.serializer(),note).toByteArray(),false))
        assertTrue(edits().inspect(draft).readOnly)
        assertThrows(IllegalArgumentException::class.java){runBlocking{edits().queue(draft)}}
        assertNull(store().get(11,draft.id).frozen);assertEquals("keep.png",store().get(11,draft.id).fileName)
    }
    private suspend fun waitFor(predicate:()->Boolean)=withTimeout(5000){while(!predicate())delay(10)}
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun dialogModelDoesNotCloseNewerInputWhenAnEarlierSubmittedVersionSucceeds():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val started=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val controller=mockk<NodusController>()
        val draft=edits().openMetadata(11,"key-a").draft
        coEvery{controller.syncIfSelected()} coAnswers {started.complete(Unit);release.await();success(store().get(11,draft.id));null}
        val model=NodusAttachmentEditViewModel(edits(),controller)
        try {
            model.open(11,"key-a",draft.id,false);waitFor{!model.state.value.busy}
            model.input("first.png","first");waitFor{model.state.value.locallySaved}
            model.save();started.await()
            val first=store().get(11,draft.id)
            model.input("newer.png","newer input");waitFor{model.state.value.locallySaved}
            release.complete(Unit);waitFor{!model.state.value.busy}
            assertNull(model.state.value.closeToken)
            assertEquals("newer_input_retained",model.state.value.code)
            assertEquals("newer.png",model.state.value.fileName)
            assertEquals(first.frozen,store().get(11,draft.id).frozen)
            assertTrue(model.canKeepDraft())
        } finally {model.viewModelScope.coroutineContext.job.cancelAndJoin();Dispatchers.resetMain()}
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun dialogModelClosesOnlyItsDurablyConfirmedExactVersion():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val controller=mockk<NodusController>()
        val draft=edits().openMetadata(11,"key-a").draft
        coEvery{controller.syncIfSelected()} coAnswers {success(store().get(11,draft.id));null}
        val model=NodusAttachmentEditViewModel(edits(),controller)
        try {
            model.open(11,"key-a",draft.id,false);waitFor{!model.state.value.busy}
            model.input("confirmed.png","confirmed");waitFor{model.state.value.locallySaved}
            assertNull(model.state.value.closeToken)
            model.save();waitFor{!model.state.value.busy}
            assertTrue(model.consumeConfirmedClose(requireNotNull(model.state.value.closeToken)))
            assertFalse(model.consumeConfirmedClose(model.state.value.inputToken))
            assertTrue(store().get(11,draft.id).confirmed)
        } finally {model.viewModelScope.coroutineContext.job.cancelAndJoin();Dispatchers.resetMain()}
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun manualKeepDoesNotWaitForNetworkAndPersistenceFailureKeepsInputVisible():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val started=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val controller=mockk<NodusController>()
        val draft=edits().openMetadata(11,"key-a").draft
        coEvery{controller.syncIfSelected()} coAnswers {started.complete(Unit);release.await();null}
        val model=NodusAttachmentEditViewModel(edits(),controller)
        try {
            model.open(11,"key-a",draft.id,false);waitFor{!model.state.value.busy}
            model.input("pending.png","pending");waitFor{model.state.value.locallySaved}
            model.save();started.await()
            assertTrue(withTimeout(1000){model.canKeepDraft()})
            failSync=true
            model.input("do not lose.png","not safely stored")
            waitFor{model.state.value.code=="draft_not_saved"}
            assertFalse(model.canKeepDraft());assertEquals("do not lose.png",model.state.value.fileName)
            assertNull(model.state.value.closeToken)
        } finally {release.complete(Unit);model.viewModelScope.coroutineContext.job.cancelAndJoin();Dispatchers.resetMain();failSync=false}
    }
    private suspend fun blockedPrefix():Long {
        val note=canonical.copy(id="unrelated",revision="4",attachments=emptyList())
        db.noteDao.insert(Note(id=12,title=note.title,content=note.text).toEntity())
        dao.addMappings("c",listOf(NodusMapping("c","unrelated-root",NodusResourceType.NOTE,"","unrelated","unrelated-key",12)))
        val body=NodusJson.encode(V2Note.serializer(),note).toByteArray()
        dao.storeCanonicalRead(NodusSnapshot("c",NodusResourceType.NOTE,"unrelated","4",body,false))
        dao.recordProjectionBase(NodusTracking("c","unrelated-root",0,"4",body))
        val id=NodusPlanning(db,"c").enqueue("unrelated-root"){V2EditNote(it.deviceId,it.requestId,it.revision,title=WireField.Present("manual blocker"))}
        dao.recordOutcome(NodusEvidence("c",newNodusId(),id,"epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"manual:unauthorized"))
        return requireNotNull(dao.nextPendingOperation("c",0)).scanRowId
    }
    private suspend fun lostResponseReplay(order:Boolean,firstStatus:Int?=null) {
        val prefix=blockedPrefix()
        val opened=if(order)edits().openOrder(11).draft else edits().openMetadata(11,"key-a").draft
        val staged=if(order)edits().stage(opened,"","",opened.order.reversed()).draft else edits().stage(opened,"committed.png","committed").draft
        val draft=edits().queue(staged).draft
        val frozen=draft.frozen!!
        val bytes=NodusByteStore(File(directory,"unused-bytes"),publish={from,to->Files.createLink(to.toPath(),from.toPath());Unit},syncDirectory={})
        val fake=FakeNodusTransport().apply{capabilitiesBody=NodusJson.encode(V2Capabilities.serializer(),NodusJson.decode(V2Capabilities.serializer(),NodusFixtures.capabilities).copy(realmId="realm"))}
        var clock=1000L;var mutations=0
        fake.sendHandler={
            if(fake.sent.size==1 && firstStatus!=null)NodusHttpResult(firstStatus,"""{"error":"limited"}""".toByteArray(),"2")
            else {
                if(mutations==0) {
                    mutations++
                    val note=if(order)canonical.copy(revision="6",attachments=staged.order.mapIndexed{position,id->canonical.attachments.single{it.id==id}.copy(position=position)})
                        else canonical.copy(revision="6",attachments=canonical.attachments.map{if(it.id=="a")it.copy(fileName="committed.png",description="committed")else it})
                    dao.storeCanonicalRead(NodusSnapshot("c",NodusResourceType.NOTE,"n","6",NodusJson.encode(V2Note.serializer(),note).toByteArray(),false))
                }
                if(fake.sent.size==1)throw IOException("synthetic_after_commit_lost_response")
                FakeNodusTransport.receipt("note","n","6")
            }
        }
        fun engine()=NodusCoordinator(db,"c",{config},fake,bytes){clock}
        val first=engine().drain()
        assertEquals(NodusOutboxState.UNKNOWN,dao.outbox("c",frozen.operationId)!!.state)
        assertFalse(edits().inspect(draft).canCloseConfirmed) // Values matching after a lost reply are not proof either.
        if(firstStatus!=null)assertEquals(3000L,first.retryAtMillis)
        val newer=if(order)edits().stage(draft,"","",opened.order).draft else edits().stage(draft,"newer.png","keep newer").draft
        assertEquals(prefix,first.queueContinuation!!.operationRowId) // Do not rewind the unrelated manual blocker.
        val early=engine().drain(continuation=first.queueContinuation)
        assertEquals(1,fake.sent.size);assertEquals(0,early.examinedRows)
        clock=requireNotNull(first.retryAtMillis)+1
        engine().drain(continuation=requireNotNull(early.queueContinuation))
        assertEquals(2,fake.sent.size);assertEquals(1,mutations)
        assertEquals(fake.sent[0].requestId,fake.sent[1].requestId);assertArrayEquals(fake.sent[0].body,fake.sent[1].body)
        assertEquals(NodusEvidenceKind.RECEIPT,dao.latestEvidence("c",frozen.operationId)!!.kind)
        val result=edits().inspect(newer)
        assertEquals("newer_input_retained",result.code);assertFalse(result.canCloseConfirmed)
        assertEquals(frozen,result.draft.frozen);assertEquals(staged.observedRevision,result.draft.observedRevision)
    }
    @Test fun lostPatchResponseReplaysExactBytesAndKeepsNewerInput():Unit=runBlocking{lostResponseReplay(false)}
    @Test fun lostOrderResponseReplaysCompleteStableIdsAndKeepsNewerInput():Unit=runBlocking{lostResponseReplay(true)}
    @Test fun rateLimitedCandidateResumesAfterRetryAfterWithoutRewindingManualPrefix():Unit=runBlocking{lostResponseReplay(false,429)}
    @Test fun unavailableCandidateResumesAfterRetryAfterWithoutRewindingManualPrefix():Unit=runBlocking{lostResponseReplay(true,503)}
    @Test fun ownAppliedReceiptForExactProposalConfirmsButDoesNotOverwriteUnrelatedDescription():Unit=runBlocking {
        val opened=edits().openMetadata(11,"key-a").draft
        val draft=edits().queue(edits().stage(opened,"proposed.png",opened.description).draft).draft
        val frozen=draft.frozen!!
        val remote=canonical.copy(revision="6",attachments=canonical.attachments.map{if(it.id=="a")it.copy(description="unrelated remote description")else it})
        dao.storeCanonicalRead(NodusSnapshot("c",NodusResourceType.NOTE,"n","6",NodusJson.encode(V2Note.serializer(),remote).toByteArray(),false))
        dao.recordOutcome(NodusEvidence("c",newNodusId(),frozen.operationId,"epoch",NodusEvidenceKind.CONFLICT,409,FakeNodusTransport.clash("clash","7").body,"clash",null));dao.retire("c",frozen.operationId)
        val proposal=V2Proposal.Native("v2",frozen.method,frozen.path,NodusJson.decode(V2AttachmentEdit.serializer(),frozen.body),frozen.body)
        val conflict=V2Conflict("clash",ConflictState.PENDING,"","revision_mismatch",proposal,remote)
        val fake=FakeNodusTransport().apply {
            capabilitiesBody=NodusJson.encode(V2Capabilities.serializer(),NodusJson.decode(V2Capabilities.serializer(),NodusFixtures.capabilities).copy(realmId="realm"))
            conflictPages.add(V2Conflicts(listOf(conflict),"7","7",false))
        }
        val bytes=NodusByteStore(File(directory,"unused-bytes"),publish={from,to->Files.createLink(to.toPath(),from.toPath());Unit},syncDirectory={})
        val engine=NodusCoordinator(db,"c",{config},fake,bytes)
        engine.discoverConflicts()
        assertFalse(edits().inspect(draft).canCloseConfirmed)
        engine.applyConflict("root","clash","6")
        fake.sendHandler={FakeNodusTransport.receipt("note","n","8")}
        engine.drain()
        assertFalse(edits().inspect(draft).canCloseConfirmed) // A canonical read must also catch up to the proof floor.
        val applied=remote.copy(revision="8",attachments=remote.attachments.map{if(it.id=="a")it.copy(fileName="proposed.png")else it})
        dao.storeCanonicalRead(NodusSnapshot("c",NodusResourceType.NOTE,"n","8",NodusJson.encode(V2Note.serializer(),applied).toByteArray(),false))
        assertTrue(edits().inspect(draft).canCloseConfirmed)
        assertEquals("unrelated remote description",applied.attachments.first().description)
        assertArrayEquals(frozen.body.toByteArray(),dao.outbox("c",frozen.operationId)!!.body)
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun confirmedRecoveryRecordRemainsReadableWithoutSpuriousAutomaticClosing():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val prepared=edits().queue(edits().stage(edits().openMetadata(11,"key-a").draft,"done.png","done").draft).draft
        success(prepared)
        val confirmed=edits().inspect(prepared).draft
        val controller=mockk<NodusController>()
        val model=NodusAttachmentEditViewModel(edits(),controller)
        try {
            model.open(11,null,confirmed.id,false);waitFor{!model.state.value.busy}
            delay(1100)
            assertTrue(model.state.value.edit!!.readOnly)
            assertNull(model.state.value.closeToken)
            assertTrue(model.canKeepDraft())
        } finally {model.viewModelScope.coroutineContext.job.cancelAndJoin();Dispatchers.resetMain()}
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun failedPreparedRequestFsyncRequiresExportOrRetryBeforeLeaving():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val draft=edits().stage(edits().openMetadata(11,"key-a").draft,"durable input.png","durable").draft
        val controller=mockk<NodusController>()
        val model=NodusAttachmentEditViewModel(edits(),controller)
        try {
            model.open(11,"key-a",draft.id,false);waitFor{!model.state.value.busy}
            failSync=true;model.save();waitFor{!model.state.value.busy}
            assertEquals("draft_not_saved",model.state.value.code)
            assertFalse(model.canKeepDraft());assertEquals("durable input.png",model.state.value.fileName)
            assertTrue(dao.operations("c").isEmpty())
        } finally {failSync=false;model.viewModelScope.coroutineContext.job.cancelAndJoin();Dispatchers.resetMain()}
    }
    @Test fun canonicalMetadataAssertionsAllowServerClocksButRejectUnrelatedChanges() {
        val after=canonical.copy(revision="6",updated="2001-01-01T00:00:00Z",editedAt="2001-01-01T00:00:00Z",
            attachments=canonical.attachments.map{if(it.id=="a")it.copy(fileName="new.png",description="new")else it})
        fun verify(note:V2Note)=CanonicalAttachmentScenarios.assertMetadataMutation(canonical,note,"a","new.png","new")
        verify(after)
        assertThrows(AssertionError::class.java){verify(after.copy(title="unrelated change"))}
        assertThrows(AssertionError::class.java){verify(after.copy(text=after.text.trim()))}
        assertThrows(AssertionError::class.java){verify(after.copy(attachments=after.attachments.map{if(it.id=="b")it.copy(fileName="other changed")else it}))}
        assertThrows(AssertionError::class.java){verify(after.copy(attachments=after.attachments.map{if(it.id=="a")it.copy(kind=AttachmentKind.GENERIC)else it}))}
        assertThrows(AssertionError::class.java){verify(after.copy(attachments=after.attachments.map{if(it.id=="a")it.copy(blobId="different")else it}))}
    }
    @Test fun servicePersistsRetryCandidateAndReplaysItAfterDeadlineWithNewerDraftRetained():Unit=runBlocking {
        val prefix=blockedPrefix()
        val draft=edits().queue(edits().stage(edits().openMetadata(11,"key-a").draft,"committed.png","committed").draft).draft
        val frozen=draft.frozen!!
        var clock=1000L
        val bytes=NodusByteStore(File(directory,"unused-bytes"),publish={from,to->Files.createLink(to.toPath(),from.toPath());Unit},syncDirectory={})
        val fake=FakeNodusTransport().apply{capabilitiesBody=NodusJson.encode(V2Capabilities.serializer(),NodusJson.decode(V2Capabilities.serializer(),NodusFixtures.capabilities).copy(realmId="realm"))}
        fake.sendHandler={
            if(fake.sent.size==1) {
                val note=canonical.copy(revision="6",attachments=canonical.attachments.map{if(it.id=="a")it.copy(fileName="committed.png",description="committed")else it})
                dao.storeCanonicalRead(NodusSnapshot("c",NodusResourceType.NOTE,"n","6",NodusJson.encode(V2Note.serializer(),note).toByteArray(),false))
                throw IOException("synthetic_after_commit")
            }
            FakeNodusTransport.receipt("note","n","6")
        }
        fun service()=NodusSyncService(db,NodusAppBridge(db){config},{config},bytes,fake,mockk<NodusBinaryTransport>(),{error("not used")},now={clock})
        val first=service().run()
        assertEquals(prefix,dao.integration()!!.operationRow)
        assertEquals(first.retryAtMillis,dao.integration()!!.retryAtMillis)
        val newer=edits().stage(draft,"keep newer.png","newer input").draft
        service().run();assertEquals(1,fake.sent.size)
        clock=requireNotNull(first.retryAtMillis)+1
        fake.pages.add(V2Changes(emptyList(),"6","6",false))
        service().run()
        assertEquals(2,fake.sent.size)
        assertEquals(NodusOutboxState.RETIRED,dao.outbox("c",frozen.operationId)!!.state)
        assertArrayEquals(fake.sent[0].body,fake.sent[1].body);assertEquals(fake.sent[0].requestId,fake.sent[1].requestId)
        assertEquals("newer_input_retained",edits().inspect(newer).code)
        assertEquals("keep newer.png",store().get(11,draft.id).fileName)
    }
    @Test fun interruptedAtomicBackupIsDiscoverableAfterRestart():Unit=runBlocking {
        val draft=edits().stage(edits().openMetadata(11,"key-a").draft,"retained.png","keep").draft
        val base=File(File(directory,"drafts"),"11-${draft.id}.json")
        assertTrue(base.renameTo(File(base.path+".bak")))
        assertEquals(draft,store().list(11).single().draft)
    }
}
