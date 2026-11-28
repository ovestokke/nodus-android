package org.qosp.notes.ui.attachments.dialog

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.qosp.notes.data.sync.nodus.integration.*

internal data class NodusAttachmentForm(
    val edit:NodusAttachmentEditState?=null,val fileName:String="",val description:String="",val order:List<String> = emptyList(),
    val busy:Boolean=true,val locallySaved:Boolean=false,val code:String?=null,val inputToken:Long=0,val closeToken:Long?=null,val observing:Boolean=false
)

/** Room persistence and enqueue are not success. Only the exact submitted version's
 * durable server receipt permits confirmation-driven closing of this attachment dialog.
 */
internal class NodusAttachmentEditViewModel(private val edits:NodusAttachmentEdits,private val controller:NodusController):ViewModel() {
    private val mutable=MutableStateFlow(NodusAttachmentForm())
    val state=mutable.asStateFlow()
    private var initialized=false
    private var writes:Job?=null
    @Volatile private var awaitingToken:Long?=null
    private fun presentation(edit:NodusAttachmentEditState)=if(edit.canCloseConfirmed && awaitingToken==null)
        edit.copy(code="confirmed_saved_draft",readOnly=true) else edit
    private fun code(error:Exception)=error.message?.takeIf {it in setOf("connection_inactive","earlier_request_pending","attachment_set_changed","unreadable_saved_draft","wait_for_snapshot","sync_first","no_attachments","input_invalid","input_changed","draft_changed","draft_not_saved")}
        ?: if(error is IllegalArgumentException && error.message=="Wire field too long")"input_invalid" else "attachment_action_failed"

    fun open(noteId:Long,key:String?,draftId:String?,order:Boolean,restoredName:String?=null,restoredDescription:String?=null,restoredOrder:List<String>?=null) {
        if(initialized)return
        initialized=true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val retained=edits.drafts.list(noteId)
                // Refresh before a NEW observation only. Existing drafts never advance their expectation.
                if(draftId==null && retained.none{it.draft==null || !it.draft.confirmed}) controller.syncIfSelected()
                var edit=when {draftId!=null->edits.resume(noteId,draftId);order->edits.openOrder(noteId);else->edits.openMetadata(noteId,requireNotNull(key))}
                if(draftId==null && edit.canCloseConfirmed) {
                    controller.syncIfSelected() // Previous submission is proven complete; this is a NEW observation.
                    edit=if(order)edits.openOrder(noteId,true)else edits.openMetadata(noteId,requireNotNull(key),true)
                }
                edit=presentation(edit)
                val draft=edit.draft
                mutable.value=NodusAttachmentForm(edit,draft.fileName,draft.description,draft.order,busy=false,locallySaved=true,code=edit.code)
                if(restoredName!=null && (restoredName!=draft.fileName || restoredDescription!=draft.description || restoredOrder!=draft.order)) {
                    if(edit.readOnly && edit.code!="confirmed_saved_draft")mutable.update{it.copy(fileName=restoredName,description=restoredDescription ?: draft.description,order=restoredOrder ?: draft.order,locallySaved=false,inputToken=1,code="draft_not_saved")}
                    else input(restoredName,restoredDescription ?: draft.description,restoredOrder ?: draft.order)
                }
                watch()
            } catch(cancel:CancellationException){throw cancel}
            catch(error:Exception){mutable.update{it.copy(busy=false,code=code(error),fileName=restoredName.orEmpty(),description=restoredDescription.orEmpty(),order=restoredOrder.orEmpty(),inputToken=if(restoredName==null)0 else 1)}}
        }
    }
    fun input(fileName:String,description:String,order:List<String> = state.value.order) {
        val old=mutable.value
        val draft=old.edit?.draft ?: return
        if(old.fileName==fileName && old.description==description && old.order==order)return
        val token=old.inputToken+1
        mutable.value=old.copy(fileName=fileName,description=description,order=order,inputToken=token,locallySaved=false,closeToken=null)
        val previous=writes
        writes=viewModelScope.launch(Dispatchers.IO) {
            previous?.join()
            try {
                val latest=edits.drafts.get(draft.scope.localNoteId,draft.id)
                val edit=edits.stage(latest,fileName,description,order)
                mutable.update {current->if(current.edit?.draft?.id!=draft.id)current else current.copy(edit=edit,
                    locallySaved=current.inputToken==token,code=edit.code,closeToken=null)}
            } catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){mutable.update{it.copy(locallySaved=false,code="draft_not_saved",closeToken=null)}}
        }
    }
    private suspend fun flush() {
        while(true){val pending=writes;pending?.join();if(pending===writes)return}
    }
    suspend fun canKeepDraft():Boolean {
        flush()
        val form=mutable.value
        val draft=form.edit?.draft ?: return form.inputToken==0L
        if(!form.locallySaved)return false
        return try {
            val saved=edits.drafts.get(draft.scope.localNoteId,draft.id)
            saved.scope==draft.scope && saved.observedRevision==draft.observedRevision && saved.inputVersion==draft.inputVersion && sameInput(form,saved)
        } catch(cancel:CancellationException){throw cancel} catch(_:Exception){false}
    }
    fun save() {
        if(mutable.value.busy || mutable.value.edit?.readOnly==true)return
        val clicked=mutable.value
        val pendingAtClick=writes
        mutable.update{it.copy(busy=true,closeToken=null)}
        viewModelScope.launch(Dispatchers.IO) {
            try {
                pendingAtClick?.join()
                require(mutable.value.inputToken==clicked.inputToken){"input_changed"}
                var form=mutable.value
                val draft=requireNotNull(form.edit?.draft)
                if(!form.locallySaved) {
                    val latest=edits.drafts.get(draft.scope.localNoteId,draft.id)
                    val staged=edits.stage(latest,form.fileName,form.description,form.order)
                    mutable.update{it.copy(edit=staged,locallySaved=it.inputToken==form.inputToken,code=staged.code)}
                }
                form=mutable.value
                val submittedToken=clicked.inputToken
                require(form.inputToken==submittedToken){"input_changed"}
                val current=edits.drafts.get(draft.scope.localNoteId,draft.id)
                require(sameInput(form,current)){"draft_changed"}
                // A retry may finish a pending pull; it never changes this draft's expectation.
                if(form.edit?.code=="waiting_for_snapshot")controller.syncIfSelected()
                val queued=edits.queue(current)
                awaitingToken=submittedToken
                mutable.update{if((it.edit?.draft?.inputVersion ?: -1)>queued.draft.inputVersion)it else it.copy(edit=queued,code=queued.code)}
                controller.syncIfSelected()
                flush()
                val result=edits.resume(draft.scope.localNoteId,draft.id)
                mutable.update{if((it.edit?.draft?.inputVersion ?: -1)>result.draft.inputVersion)it.copy(busy=false,closeToken=null)
                    else it.copy(edit=result,busy=false,code=result.code,
                        closeToken=if(result.canCloseConfirmed && it.inputToken==submittedToken && it.locallySaved)submittedToken else null)}
            } catch(cancel:CancellationException){throw cancel}
            catch(error:Exception){mutable.update{it.copy(busy=false,locallySaved=it.locallySaved && error !is NodusDraftPersistenceFailure,code=code(error),closeToken=null)}}
        }
    }
    fun startNew(noteId:Long,key:String?,order:Boolean) {
        if(mutable.value.busy)return
        awaitingToken=null
        mutable.update{it.copy(busy=true,observing=true,closeToken=null)}
        viewModelScope.launch(Dispatchers.IO) {
            try {
                require(canKeepDraft()){"draft_not_saved"}
                controller.syncIfSelected()
                val old=mutable.value.edit?.draft
                val localKey=key ?: old?.references?.firstOrNull{it.id==old.attachmentId}?.localKey
                val result=if(order || old?.kind=="order")edits.openOrder(noteId,true) else edits.openMetadata(noteId,requireNotNull(localKey),true)
                mutable.value=NodusAttachmentForm(result,result.draft.fileName,result.draft.description,result.draft.order,busy=false,locallySaved=true,code=result.code)
            } catch(cancel:CancellationException){throw cancel}
            catch(error:Exception){mutable.update{it.copy(busy=false,observing=false,code=code(error))}}
        }
    }
    fun consumeConfirmedClose(token:Long):Boolean {
        val form=mutable.value
        if(form.closeToken!=token || form.inputToken!=token || !form.locallySaved || form.edit?.canCloseConfirmed!=true || !sameInput(form,form.edit.draft))return false
        awaitingToken=null
        mutable.value=form.copy(closeToken=null)
        return true
    }
    private fun sameInput(form:NodusAttachmentForm,draft:NodusAttachmentDraft)=form.fileName==draft.fileName && form.description==draft.description && form.order==draft.order
    private fun watch()=viewModelScope.launch(Dispatchers.IO) {
        while(isActive) {
            delay(1000)
            if(mutable.value.busy || writes?.isActive==true || !mutable.value.locallySaved)continue
            val old=mutable.value
            val draft=old.edit?.draft ?: continue
            try {
                val result=presentation(edits.resume(draft.scope.localNoteId,draft.id))
                mutable.update{form->when {
                    form.edit?.draft?.id!=draft.id || form.inputToken!=old.inputToken || !form.locallySaved -> form
                    form.edit?.draft?.inputVersion!=result.draft.inputVersion || !sameInput(form,result.draft) -> form.copy(edit=form.edit?.copy(readOnly=true),locallySaved=false,code="draft_changed",closeToken=null)
                    else -> form.copy(edit=result,code=result.code,closeToken=if(result.canCloseConfirmed && awaitingToken==form.inputToken)form.inputToken else null)
                }}
            } catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){mutable.update{it.copy(code="attachment_action_failed",closeToken=null)}}
        }
    }
}
