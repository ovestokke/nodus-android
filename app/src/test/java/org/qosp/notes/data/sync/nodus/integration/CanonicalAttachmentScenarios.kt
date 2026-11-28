package org.qosp.notes.data.sync.nodus.integration

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.data.sync.nodus.storage.*
import java.io.File
import java.security.MessageDigest

/** Invoked only by the opt-in canonical test, never ordinary unit tests or an APK. */
internal class CanonicalAttachmentScenarios(
    private val fixture:CanonicalFixture,private val db:AppDatabase,private val bytes:NodusByteStore,
    private val bridge:NodusAppBridge,private val controller:NodusController,private val credentials:NodusConfigurationStore,
    private val http:NodusEngineTransport,private val directory:File,private val publicTokenId:()->String?,
    private val synchronize:suspend()->Unit,private val phase:(String)->Unit
) {
    internal data class Recovery(val source:String,val draft:NodusAttachmentDraft)
    private val dao get()=db.nodusDao
    private val drafts=NodusAttachmentDrafts(File(directory,"attachment-drafts")){dir->
        java.nio.channels.FileChannel.open(dir.toPath(),java.nio.file.StandardOpenOption.READ).use{it.force(true)}
    }
    private val edits=NodusAttachmentEdits(db,bridge,drafts)
    private val picker=NodusMarkdownAttachments(db,bridge,NodusLocalAssets(db,bytes))
    private lateinit var connectionId:String
    private fun engine()=NodusCoordinator(db,connectionId,{credentials.configuration()},http,bytes)
    private suspend fun local(id:Long)=requireNotNull(db.noteDao.getById(id).first())
    private fun verifiedNote(id:String)=NodusJson.decode(V2Note.serializer(),fixture.call("verify_note",mapOf("noteId" to id)).getValue("note").toString())
    private suspend fun cachedNote(id:String)=NodusJson.decode(V2Note.serializer(),wireString(requireNotNull(dao.snapshot(connectionId,NodusResourceType.NOTE,id)).body))
    private fun attach(noteId:String,blobId:String,name:String):String=fixture.call("attach_ref",mapOf("noteId" to noteId,"blobId" to blobId,"kind" to "image","fileName" to name,"description" to "shared reference")).getValue("attachmentId").jsonPrimitive.content
    private fun arm(draft:NodusAttachmentDraft) {
        val frozen=requireNotNull(draft.frozen)
        assertTrue(fixture.call("drop_response",mapOf("deviceId" to draft.scope.deviceId,"method" to frozen.method,"path" to frozen.path)).getValue("armed").jsonPrimitive.boolean)
    }
    private fun attempts(draft:NodusAttachmentDraft):List<JsonObject> {
        val frozen=requireNotNull(draft.frozen)
        return fixture.call("observations",mapOf("deviceId" to draft.scope.deviceId,"method" to frozen.method,"path" to frozen.path)).getValue("requests").jsonArray
            .map{it.jsonObject}.filter{it["requestId"]?.jsonPrimitive?.contentOrNull==frozen.requestId}
    }
    private fun proveReplay(draft:NodusAttachmentDraft) {
        val frozen=requireNotNull(draft.frozen)
        val entries=attempts(draft)
        val hash=MessageDigest.getInstance("SHA-256").digest(frozen.body.toByteArray()).joinToString(""){"%02x".format(it.toInt() and 255)}
        assertReplay(entries,hash)
    }
    private suspend fun unknown(draft:NodusAttachmentDraft) {
        waitForDroppedAttempt({engine().drain(maxOperations=1)},{attempts(draft)},pause={delay(it)})
        assertEquals(NodusOutboxState.UNKNOWN,dao.outbox(connectionId,draft.frozen!!.operationId)!!.state)
        // A read may also be throttled. Complete the real pull without executing/replaying a write.
        withTimeout(180000) {
            while(true) {
                val result=engine().pullChanges()
                val deadline=result.retryAtMillis
                if(deadline!=null){delay((deadline-System.currentTimeMillis()).coerceAtLeast(1));continue}
                if(!result.hasMore)break
            }
        }
        assertFalse(edits.inspect(draft).canCloseConfirmed)
    }
    suspend fun run(noteId:String,localId:Long,pngBlobId:String,unsafeBlobId:String):Recovery {
        connectionId=requireNotNull(controller.status().connectionId)
        val tokenId=requireNotNull(publicTokenId()) // Public native-redemption identity, not deviceId or bearer parsing.
        val sourceBefore=local(localId).content
        phase("shared_reference_metadata_drop")
        val alias=attach(noteId,pngBlobId,"shared alias.png")
        synchronize()
        val before=verifiedNote(noteId)
        assertEquals(2,before.attachments.count{!it.deleted && it.blobId==pngBlobId})
        val primaryId=before.attachments.single{!it.deleted && it.blobId==pngBlobId && it.id!=alias}.id
        val aliasMap=requireNotNull(dao.mappingByWire(connectionId,NodusResourceType.ATTACHMENT,alias,noteId))
        val observed=edits.openMetadata(localId,aliasMap.localKey).draft
        val submitted=edits.stage(observed," renamed [æøå].png ","exact submitted description").draft
        val prepared=edits.queue(submitted).draft
        arm(prepared);unknown(prepared)
        phase("metadata_isolated_fields")
        val committed=verifiedNote(noteId)
        assertMetadataMutation(before,committed,alias,submitted.fileName,submitted.description)
        assertEquals(sourceBefore,committed.text)
        assertEquals(submitted.fileName,cachedNote(noteId).attachments.single{it.id==alias}.fileName)
        assertFalse(edits.inspect(prepared).canCloseConfirmed) // Matching canonical values are not acknowledgement.
        phase("metadata_replay_receipt")
        val newer=edits.stage(prepared,"retained newer name.png","retained newer input").draft
        synchronize()
        val after=edits.inspect(newer)
        assertEquals("newer_input_retained",after.code);assertFalse(after.canCloseConfirmed)
        assertEquals(newer.fileName,drafts.get(localId,newer.id).fileName)
        assertEquals(prepared.frozen,after.draft.frozen);proveReplay(prepared)

        phase("ready_picker_source_and_shared_detach")
        val choices=picker.choices(localId)
        val choice=choices.single{it.binding.attachmentId==alias}
        assertTrue(choice.image)
        val svg=choices.single{it.binding.blobId==unsafeBlobId}
        assertFalse(svg.image)
        assertThrows(IllegalArgumentException::class.java){kotlinx.coroutines.runBlocking{picker.insert(NodusSourceRange(localId,sourceBefore,0,0),svg,true)}}
        val source=picker.insert(NodusSourceRange(localId,sourceBefore,sourceBefore.length,sourceBefore.length),choice,false)
        assertArrayEquals(sourceBefore.toByteArray(),source.substring(0,sourceBefore.length).toByteArray())
        synchronize()
        assertEquals(source,verifiedNote(noteId).text)
        val stale=picker.choices(localId).single{it.binding.attachmentId==alias}
        bridge.mutate {db.noteDao.update(local(localId).let{note->note.copy(attachments=note.attachments.filterNot{it.localKey==aliasMap.localKey})}.toEntity())}
        synchronize()
        assertThrows(Exception::class.java){kotlinx.coroutines.runBlocking{picker.insert(NodusSourceRange(localId,source,0,0),stale,true)}}
        assertEquals(source,local(localId).content)
        assertEquals(source,verifiedNote(noteId).text)
        assertTrue(edits.resume(localId,newer.id).readOnly)
        assertEquals(newer.fileName,drafts.get(localId,newer.id).fileName)
        val asset=NodusLocalAssets(db,bytes).resolve(localId,"/api/v2/blobs/$pngBlobId/content",true)
        NodusLocalAssets(db,bytes).open(asset).use{assertTrue(it.read()>-1)} // The other shared ref and bytes remain usable.

        phase("concurrent_reference_before_complete_order")
        attach(noteId,pngBlobId,"shared for order.png")
        synchronize()
        val original=edits.openOrder(localId).draft
        val oldOrder=edits.stage(original,"","",original.order.reversed()).draft
        val concurrent=attach(noteId,pngBlobId,"concurrent reference.png") // After observation, before submission.
        val submittedOld=edits.queue(oldOrder).draft
        engine().drain()
        val conflictEvidence=requireNotNull(dao.latestEvidence(connectionId,submittedOld.frozen!!.operationId))
        assertEquals(NodusEvidenceKind.CONFLICT,conflictEvidence.kind)
        assertFalse(edits.inspect(submittedOld).canCloseConfirmed)
        val canonical=verifiedNote(noteId)
        assertTrue(canonical.attachments.any{it.id==concurrent && !it.deleted})
        assertEquals(original.order+concurrent,canonical.attachments.filterNot{it.deleted}.sortedBy{it.position}.map{it.id})
        engine().pullChanges();engine().discoverConflicts(refresh=true)
        assertTrue(edits.resume(localId,oldOrder.id).readOnly)
        controller.resolve(requireNotNull(conflictEvidence.conflictId),false,true)
        synchronize()
        assertFalse(drafts.get(localId,oldOrder.id).confirmed) // A discard receipt is not the order's success receipt.

        phase("complete_order_drop_and_newer_input")
        val current=edits.openOrder(localId,true).draft
        assertTrue(concurrent in current.order)
        val reordered=edits.stage(current,"","",current.order.reversed()).draft
        val orderPrepared=edits.queue(reordered).draft
        arm(orderPrepared);unknown(orderPrepared)
        assertEquals(reordered.order,cachedNote(noteId).attachments.filterNot{it.deleted}.sortedBy{it.position}.map{it.id})
        assertFalse(edits.inspect(orderPrepared).canCloseConfirmed)
        val newerOrder=edits.stage(orderPrepared,"","",current.order).draft
        synchronize()
        proveReplay(orderPrepared)
        assertEquals(reordered.order,verifiedNote(noteId).attachments.filterNot{it.deleted}.sortedBy{it.position}.map{it.id})
        assertEquals(newerOrder.order,drafts.get(localId,newerOrder.id).order)
        assertEquals("newer_input_retained",edits.inspect(newerOrder).code)

        phase("revoked_unknown_and_new_credential_epoch")
        val primary=requireNotNull(dao.mappingByWire(connectionId,NodusResourceType.ATTACHMENT,primaryId,noteId))
        val revokeObserved=edits.openMetadata(localId,primary.localKey,true).draft
        val revokeSubmitted=edits.stage(revokeObserved,"submitted before revoke.png","submitted before revoke").draft
        val revokePrepared=edits.queue(revokeSubmitted).draft
        arm(revokePrepared);unknown(revokePrepared)
        val retained=edits.stage(revokePrepared,"keep after revocation.png","do not send around original").draft
        fixture.call("revoke_client",mapOf("tokenId" to tokenId))
        controller.execute() // Real auth denial; matching state never turns into a made-up receipt.
        assertFalse(edits.inspect(retained).canCloseConfirmed)
        val requestsBeforeRepair=attempts(revokePrepared).size
        val code=fixture.call("issue_pairing",mapOf("label" to "Android epoch recovery acceptance")).getValue("code").jsonPrimitive.content
        controller.pair(fixture.origin.toString(),code,true);controller.activate(true)
        controller.execute()
        assertNotEquals(revokePrepared.scope.credentialEpoch,credentials.configuration()!!.credentialEpoch)
        assertEquals(requestsBeforeRepair,attempts(revokePrepared).size) // Original request was not sent under the new credential.
        val recovery=edits.resume(localId,retained.id)
        assertTrue(recovery.readOnly);assertFalse(recovery.canCloseConfirmed)
        assertEquals(retained.fileName,recovery.draft.fileName);assertEquals(revokePrepared.frozen,recovery.draft.frozen)
        val op=requireNotNull(dao.outbox(connectionId,revokePrepared.frozen!!.operationId))
        assertEquals(NodusOutboxState.UNKNOWN,op.state)
        assertArrayEquals(revokePrepared.frozen.body.toByteArray(),op.body)
        val later=edits.stage(edits.openMetadata(localId,primary.localKey,true).draft,"later stays local.png","must not bypass original").draft
        assertThrows(IllegalArgumentException::class.java){kotlinx.coroutines.runBlocking{edits.queue(later)}}
        assertNull(drafts.get(localId,later.id).frozen)
        assertEquals(requestsBeforeRepair,attempts(revokePrepared).size)
        val final=verifiedNote(noteId)
        assertEquals(revokeSubmitted.fileName,final.attachments.single{it.id==primary.wireId}.fileName)
        assertEquals(source,final.text)
        return Recovery(source,recovery.draft)
    }
    companion object {
        suspend fun waitForDroppedAttempt(drain:suspend()->NodusSyncProgress,observations:()->List<JsonObject>,
            now:()->Long=System::currentTimeMillis,pause:suspend(Long)->Unit)=withTimeout(180000) {
            while(true) {
                val progress=drain()
                val successes=observations().filter{it.getValue("status").jsonPrimitive.int==200}
                check(successes.none{!it.getValue("responseDropped").jsonPrimitive.boolean}){"success_was_not_withheld"}
                if(successes.size==1)break // Stop BEFORE any replay; assert UNKNOWN next.
                check(successes.isEmpty()){"multiple_withheld_successes"}
                val deadline=requireNotNull(progress.retryAtMillis){"blocked_without_retry"}
                pause((deadline-now()).coerceAtLeast(1)) // Full real Retry-After, not a premature polling send.
            }
        }
        fun assertReplay(entries:List<JsonObject>,expectedHash:String) {
            val successes=entries.filter{it.getValue("status").jsonPrimitive.int==200}
            assertEquals(2,successes.size)
            assertTrue(successes.first().getValue("responseDropped").jsonPrimitive.boolean)
            assertFalse(successes.last().getValue("responseDropped").jsonPrimitive.boolean)
            entries.forEach {entry->
                val status=entry.getValue("status").jsonPrimitive.int
                assertTrue(status in setOf(200,429,503))
                entry["bodySha256"]?.jsonPrimitive?.contentOrNull?.let{assertEquals(expectedHash,it)}
                if(status==200)assertEquals(expectedHash,entry.getValue("bodySha256").jsonPrimitive.content)
            }
        }
        fun assertMetadataMutation(before:V2Note,after:V2Note,id:String,fileName:String,description:String) {
            val original=before.attachments.single{it.id==id}
            val changed=after.attachments.single{it.id==id}
            assertEquals(original.copy(fileName=fileName,description=description),changed)
            assertEquals(before.attachments.filter{it.id!=id},after.attachments.filter{it.id!=id})
            // updated/editedAt are canonical mutation clocks, not untouched client-owned fields.
            assertEquals(before.copy(revision=after.revision,updated=after.updated,editedAt=after.editedAt,attachments=after.attachments),after)
        }
    }
}
