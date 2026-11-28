package org.qosp.notes.data.sync.nodus.integration

import androidx.room.withTransaction
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.data.sync.nodus.storage.*

internal data class NodusAttachmentEditState(val draft:NodusAttachmentDraft,val code:String?=null,val readOnly:Boolean=false,val canCloseConfirmed:Boolean=false)

/** Explicit attachment operations do not replace a local whole-note snapshot. Projection
 * updates the visible metadata/order after acknowledgement, preserving unrelated autosaves.
 */
internal class NodusAttachmentEdits(private val db:AppDatabase,private val bridge:NodusAppBridge,val drafts:NodusAttachmentDrafts) {
    private val dao get()=db.nodusDao
    private data class Context(val scope:NodusDraftScope,val revision:String,val refs:List<NodusDraftReference>)

    private suspend fun context(noteId:Long):Context {
        val state=requireNotNull(dao.integration()){"connection_unavailable"}
        val id=requireNotNull(state.configuredConnectionId){"connection_unavailable"}
        val connection=requireNotNull(dao.connection(id))
        val root=requireNotNull(dao.mappingByLocalRow(id,NodusResourceType.NOTE,noteId)){"target_changed"}
        require(!root.localRowDetached){"target_changed"}
        val local=requireNotNull(db.noteDao.getById(noteId).first()){"target_changed"}
        require(!local.isLocalOnly){"target_changed"}
        val snapshot=requireNotNull(dao.snapshot(id,NodusResourceType.NOTE,root.wireId)){"sync_first"}
        val note=NodusJson.decode(V2Note.serializer(),wireString(snapshot.body))
        require(note.id==root.wireId && note.state!=NoteState.PURGED){"target_changed"}
        dao.maximumAcknowledgedRevision(id,NodusResourceType.NOTE,note.id)?.let {floor->
            require(decimalCompare(note.revision,floor)>=0){"wait_for_snapshot"}
        }
        val refs=note.attachments.filterNot{it.deleted}.sortedBy{it.position}.map {ref->
            val mapping=requireNotNull(dao.mappingByWire(id,NodusResourceType.ATTACHMENT,ref.id,root.wireId)){"sync_first"}
            require(!mapping.localRowDetached){"target_changed"}
            NodusDraftReference(ref.id,ref.blobId,mapping.localKey,mapping.mappingId,ref.kind.name,ref.fileName,ref.description)
        }
        val localIds=local.attachments.map {ref->
            refs.firstOrNull{it.localKey==ref.localKey}?.id ?: error("sync_first")
        }
        require(localIds.size==refs.size && localIds.toSet()==refs.map{it.id}.toSet()){"sync_first"}
        return Context(NodusDraftScope(id,NodusOrigin.parse(connection.origin).toString(),requireNotNull(connection.realmId),connection.credentialEpoch,connection.deviceId,
            noteId,root.wireId,root.mappingId),note.revision,refs)
    }

    suspend fun openMetadata(noteId:Long,localKey:String,explicitNew:Boolean=false):NodusAttachmentEditState {
        val retained=drafts.list(noteId)
        if(!explicitNew) {
            require(retained.none{it.draft==null}){"unreadable_saved_draft"}
            retained.mapNotNull{it.draft}.firstOrNull{it.kind=="metadata" && it.references.any {ref->ref.id==it.attachmentId && ref.localKey==localKey}}?.takeUnless{it.confirmed}?.let {return inspect(it)}
        }
        val current=context(noteId)
        val ref=requireNotNull(current.refs.firstOrNull{it.localKey==localKey}){"target_changed"}
        val draft=NodusAttachmentDraft(scope=current.scope,observedRevision=current.revision,kind="metadata",references=current.refs,
            attachmentId=ref.id,fileName=ref.fileName,description=ref.description)
        return inspect(drafts.create(draft))
    }
    suspend fun openOrder(noteId:Long,explicitNew:Boolean=false):NodusAttachmentEditState {
        val retained=drafts.list(noteId)
        if(!explicitNew) {
            require(retained.none{it.draft==null}){"unreadable_saved_draft"}
            retained.mapNotNull{it.draft}.firstOrNull{it.kind=="order"}?.takeUnless{it.confirmed}?.let {return inspect(it)}
        }
        val current=context(noteId)
        require(current.refs.isNotEmpty()){"no_attachments"}
        return inspect(drafts.create(NodusAttachmentDraft(scope=current.scope,observedRevision=current.revision,kind="order",references=current.refs,order=current.refs.map{it.id})))
    }
    suspend fun resume(noteId:Long,id:String)=inspect(drafts.get(noteId,id))
    suspend fun stage(draft:NodusAttachmentDraft,fileName:String,description:String,order:List<String> = draft.order):NodusAttachmentEditState {
        // Retain an already-typed update even if its scope changed while IO was queued.
        // Only execution is forbidden; these fields never become a new target's command.
        return inspect(drafts.stage(draft,fileName,description,order))
    }

    private fun prepare(draft:NodusAttachmentDraft):NodusFrozenAttachmentEdit {
        requireDecimal(draft.observedRevision)
        val original=draft.references.firstOrNull{it.id==draft.attachmentId}
        if(draft.kind=="metadata")require(original!=null && (draft.fileName!=original.fileName || draft.description!=original.description)){"no_changes"}
        val requestId=newNodusId()
        val path:String
        val input:WireInput
        if(draft.kind=="metadata") {
            val id=requireNotNull(draft.attachmentId)
            require(draft.references.any{it.id==id})
            path="/api/v2/notes/${draft.scope.noteId}/attachments/$id"
            input=V2AttachmentEdit(draft.scope.deviceId,requestId,draft.observedRevision,
                description=if(draft.description!=original!!.description)WireField.Present(draft.description)else WireField.Absent,
                fileName=if(draft.fileName!=original.fileName)WireField.Present(draft.fileName)else WireField.Absent)
        } else {
            require(draft.order.size==draft.references.size && draft.order.toSet()==draft.references.map{it.id}.toSet()){"attachment_set_changed"}
            path="/api/v2/notes/${draft.scope.noteId}/attachments/order"
            input=V2AttachmentOrder(draft.scope.deviceId,requestId,draft.observedRevision,draft.order)
        }
        val body=encodeInput(input)
        require(body.toByteArray().size<=1048576){"input_invalid"}
        return NodusFrozenAttachmentEdit(newNodusId(),requestId,if(draft.kind=="metadata")"PATCH" else "POST",path,body,draft.inputVersion)
    }
    private fun validateFrozen(draft:NodusAttachmentDraft):NodusFrozenAttachmentEdit {
        val frozen=requireNotNull(draft.frozen)
        require(frozen.inputVersion in 0..draft.inputVersion)
        require(Regex("[A-Za-z0-9_-]{1,128}").matches(frozen.operationId))
        if(draft.kind=="metadata") {
            require(frozen.method=="PATCH" && frozen.path=="/api/v2/notes/${draft.scope.noteId}/attachments/${draft.attachmentId}")
            val input=NodusJson.decode(V2AttachmentEdit.serializer(),frozen.body)
            require(input.deviceId==draft.scope.deviceId && input.requestId==frozen.requestId && input.expectedRevision==draft.observedRevision)
            require(input.kind==WireField.Absent && input.editedAt==WireField.Absent)
            require(input.description is WireField.Present || input.fileName is WireField.Present)
        } else {
            require(frozen.method=="POST" && frozen.path=="/api/v2/notes/${draft.scope.noteId}/attachments/order")
            val input=NodusJson.decode(V2AttachmentOrder.serializer(),frozen.body)
            require(input.deviceId==draft.scope.deviceId && input.requestId==frozen.requestId && input.expectedRevision==draft.observedRevision)
            require(input.order.size==draft.references.size && input.order.toSet()==draft.references.map{it.id}.toSet())
        }
        return frozen
    }
    private suspend fun checkedContext(draft:NodusAttachmentDraft):Context {
        // Detect a deleted/changed chosen target even before a blocked projection catches up.
        val snapshot=requireNotNull(dao.snapshot(draft.scope.connectionId,NodusResourceType.NOTE,draft.scope.noteId))
        val note=NodusJson.decode(V2Note.serializer(),wireString(snapshot.body))
        require(note.state!=NoteState.PURGED){"target_changed"}
        val live=note.attachments.filterNot{it.deleted}
        if(draft.kind=="metadata") {
            val original=requireNotNull(draft.references.firstOrNull{it.id==draft.attachmentId})
            require(live.any{it.id==original.id && it.blobId==original.blobId}){"target_changed"}
        } else require(live.size==draft.references.size && live.map{it.id}.toSet()==draft.references.map{it.id}.toSet()){"attachment_set_changed"}
        val current=context(draft.scope.localNoteId)
        require(current.scope==draft.scope){"scope_changed"}
        if(draft.kind=="metadata") {
            val original=requireNotNull(draft.references.firstOrNull{it.id==draft.attachmentId})
            require(current.refs.any{it.id==original.id && it.blobId==original.blobId && it.localKey==original.localKey && it.mappingId==original.mappingId}){"target_changed"}
        } else require(current.refs.size==draft.references.size && current.refs.map{it.id}.toSet()==draft.references.map{it.id}.toSet()){"attachment_set_changed"}
        return current
    }
    private fun matches(op:NodusOutbox,draft:NodusAttachmentDraft,frozen:NodusFrozenAttachmentEdit):Boolean =
        op.operationId==frozen.operationId && op.requestId==frozen.requestId && op.deviceId==draft.scope.deviceId && op.credentialEpoch==draft.scope.credentialEpoch &&
            op.method==frozen.method && op.path==frozen.path && op.body?.contentEquals(frozen.body.toByteArray())==true

    private suspend fun noEarlierWriter(draft:NodusAttachmentDraft,operationId:String?) {
        val earlier=dao.unsettledIntents(draft.scope.connectionId,NodusResourceType.NOTE,draft.scope.noteId)
        require(earlier.size<=100 && earlier.none{it.intentId!=operationId && operationAcknowledgement(dao,draft.scope.connectionId,it.intentId)==null}){"earlier_request_pending"}
    }
    suspend fun queue(draft:NodusAttachmentDraft):NodusAttachmentEditState {
        val latest=drafts.get(draft.scope.localNoteId,draft.id)
        require(latest.inputVersion==draft.inputVersion){"draft_changed"}
        checkedContext(latest)
        require(bridge.active()?.activeConnectionId==latest.scope.connectionId){"connection_inactive"}
        val existingId=latest.frozen?.operationId
        if(existingId==null || dao.outbox(latest.scope.connectionId,existingId)==null) noEarlierWriter(latest,existingId)
        val prepared=drafts.freeze(latest,::prepare) // Persist identities/body BEFORE any Room enqueue.
        val frozen=validateFrozen(prepared)
        db.withTransaction {
            checkedContext(prepared)
            require(bridge.active()?.activeConnectionId==prepared.scope.connectionId){"connection_inactive"}
            dao.outbox(prepared.scope.connectionId,frozen.operationId)?.let {require(matches(it,prepared,frozen));return@withTransaction}
            // Do not send a later aggregate edit around an earlier blocked/unknown writer.
            noEarlierWriter(prepared,frozen.operationId)
            val mapping=if(prepared.kind=="metadata")requireNotNull(prepared.references.firstOrNull{it.id==prepared.attachmentId}).mappingId else prepared.scope.rootMappingId
            val original=dao.intent(prepared.scope.connectionId,frozen.operationId)
            val value=NodusDraft(frozen.method,frozen.path,frozen.body.toByteArray(),prepared.scope.deviceId,frozen.requestId,prepared.scope.credentialEpoch,null)
            if(original==null) dao.recordLocalChange(prepared.scope.connectionId,mapping,dao.tracking(prepared.scope.connectionId,mapping)?.generation ?: 0,
                frozen.operationId,NodusJson.encode(NodusDraft.serializer(),value).toByteArray())
            else require(original.body.contentEquals(NodusJson.encode(NodusDraft.serializer(),value).toByteArray()))
            val intent=requireNotNull(dao.intent(prepared.scope.connectionId,frozen.operationId))
            dao.prepare(NodusOutbox(prepared.scope.connectionId,frozen.operationId,frozen.operationId,mapping,intent.generation,"v2",frozen.method,frozen.path,
                "application/json",frozen.body.toByteArray(),null,null,null,prepared.scope.deviceId,frozen.requestId,prepared.scope.credentialEpoch,NodusOutboxState.PREPARED))
        }
        return inspect(prepared)
    }
    private suspend fun ownApplyReceipt(draft:NodusAttachmentDraft,frozen:NodusFrozenAttachmentEdit,evidence:NodusEvidence?):Boolean {
        val id=evidence?.takeIf{it.kind==NodusEvidenceKind.CONFLICT}?.conflictId ?: return false
        val record=dao.conflict(draft.scope.connectionId,id) ?: return false
        val proposal=(NodusJson.decode(V2Conflict.serializer(),wireString(record.body)).operation as? V2Proposal.Native) ?: return false
        if(proposal.method!=frozen.method || proposal.path!=frozen.path || proposal.submittedBody!=frozen.body)return false
        if(draft.kind=="metadata") {
            val original=NodusJson.decode(V2AttachmentEdit.serializer(),frozen.body)
            val applied=proposal.input as? V2AttachmentEdit ?: return false
            if(applied.fileName!=original.fileName || applied.description!=original.description || applied.kind!=original.kind || applied.editedAt!=original.editedAt)return false
        } else if((proposal.input as? V2AttachmentOrder)?.order!=NodusJson.decode(V2AttachmentOrder.serializer(),frozen.body).order)return false
        val receipt=dao.resolutionReceipt(draft.scope.connectionId,"/api/v2/conflicts/$id/apply") ?: return false
        val resolution=dao.outbox(draft.scope.connectionId,receipt.operationId ?: return false) ?: return false
        return resolution.state==NodusOutboxState.RETIRED && resolution.credentialEpoch==draft.scope.credentialEpoch && resolution.deviceId==draft.scope.deviceId &&
            receipt.credentialEpoch==draft.scope.credentialEpoch && receipt.resourceType==NodusResourceType.NOTE && receipt.resourceId==draft.scope.noteId &&
            receipt.resourceRevision!=null && operationAcknowledgement(dao,draft.scope.connectionId,frozen.operationId)?.revision==receipt.resourceRevision
    }
    suspend fun inspect(draft:NodusAttachmentDraft):NodusAttachmentEditState {
        val latest=drafts.get(draft.scope.localNoteId,draft.id)
        val current=try {checkedContext(latest)} catch(cancel:CancellationException){throw cancel}
        catch(error:Exception){return if(error.message in setOf("wait_for_snapshot","sync_first"))
            NodusAttachmentEditState(latest,"waiting_for_snapshot") else NodusAttachmentEditState(latest,"scope_or_target_changed",true)}
        val frozen=latest.frozen ?: return NodusAttachmentEditState(latest,if(current.revision!=latest.observedRevision)"observed_version_changed" else null)
        try {validateFrozen(latest)} catch(_:Exception){return NodusAttachmentEditState(latest,"invalid_saved_request",true)}
        val operation=dao.outbox(latest.scope.connectionId,frozen.operationId) ?: return NodusAttachmentEditState(latest,"prepared_locally")
        if(!matches(operation,latest,frozen))return NodusAttachmentEditState(latest,"invalid_saved_request",true)
        val evidence=dao.latestEvidence(latest.scope.connectionId,frozen.operationId)
        val direct=operation.state==NodusOutboxState.RETIRED && evidence?.kind==NodusEvidenceKind.RECEIPT &&
            evidence.resourceType==NodusResourceType.NOTE && evidence.resourceId==latest.scope.noteId && evidence.resourceRevision!=null &&
            NodusOutcome.classify(requireNotNull(evidence.httpStatus),wireString(requireNotNull(evidence.body))).kind==OutcomeKind.SUCCESS
        if(direct || ownApplyReceipt(latest,frozen,evidence)) {
            if(latest.inputVersion!=frozen.inputVersion)return NodusAttachmentEditState(latest,"newer_input_retained")
            val confirmed=drafts.confirm(latest)
            return NodusAttachmentEditState(confirmed,canCloseConfirmed=confirmed.confirmed && confirmed.inputVersion==frozen.inputVersion)
        }
        val code=when {
            evidence?.kind==NodusEvidenceKind.CONFLICT -> "conflict_retained"
            evidence?.errorCode?.startsWith("manual:")==true -> "request_needs_review"
            operation.state==NodusOutboxState.UNKNOWN -> "outcome_unknown"
            else -> "waiting_for_server"
        }
        return NodusAttachmentEditState(latest,code)
    }
}
