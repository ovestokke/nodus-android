package org.qosp.notes.ui.attachments.dialog

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import org.qosp.notes.R
import org.qosp.notes.data.sync.nodus.integration.*
import org.qosp.notes.databinding.DialogNodusAttachmentBinding
import org.qosp.notes.ui.common.BaseDialog
import org.qosp.notes.ui.common.setButton
import org.qosp.notes.ui.utils.collect
import android.widget.Toast

class NodusAttachmentEditDialog:BaseDialog<DialogNodusAttachmentBinding>() {
    private val model:NodusAttachmentEditViewModel by viewModel()
    private val edits:NodusAttachmentEdits by inject()
    private var rendering=false
    private var exportedToken:Long?=null
    private var pendingExport:NodusAttachmentForm?=null
    private var recoveryId:String?=null
    private val noteId get()=requireArguments().getLong("note")
    private val localKey get()=arguments?.getString("key")
    private val ordering get()=arguments?.getBoolean("order")==true
    private lateinit var adapter:ArrayAdapter<String>
    private val export=registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")){uri->
        val snapshot=pendingExport
        pendingExport=null
        if(uri!=null)lifecycleScope.launch {
            try {
                // Never claim an older disk version exports input lost during picker recreation.
                requireNotNull(snapshot)
                val bytes=withContext(Dispatchers.IO) {
                    val draft=snapshot.edit?.draft
                    if(draft==null && snapshot.inputToken>0)buildJsonObject {
                        put("format","nodus.android-attachment-input/v1");put("localNoteId",noteId);put("draftId",recoveryId)
                        put("fileName",snapshot.fileName);put("description",snapshot.description)
                        put("order",JsonArray(snapshot.order.map{JsonPrimitive(it)}))
                    }.toString().toByteArray()
                    else if(draft==null)edits.drafts.export(noteId,requireNotNull(recoveryId))
                    else {
                        val current=draft.copy(fileName=snapshot.fileName,description=snapshot.description,order=snapshot.order,
                            inputVersion=if(snapshot.locallySaved)draft.inputVersion else draft.inputVersion+1,confirmed=if(snapshot.locallySaved)draft.confirmed else false)
                        localJson.encodeToString(current).toByteArray()
                    }
                }
                withContext(Dispatchers.IO){requireNotNull(requireContext().contentResolver.openOutputStream(uri,"wt")).use{it.write(bytes)}}
                val form=model.state.value
                if(form.edit?.draft?.id==snapshot.edit?.draft?.id && form.inputToken==snapshot.inputToken && form.fileName==snapshot.fileName && form.description==snapshot.description && form.order==snapshot.order)exportedToken=form.inputToken
                toast(R.string.nodus_attachment_exported)
            } catch(_:Exception){toast(R.string.nodus_attachment_export_failed)}
        }
    }
    override fun createBinding(inflater:LayoutInflater)=DialogNodusAttachmentBinding.inflate(inflater)
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        isCancelable=false // Leaving is explicit: keep durable input or finish an export first.
        recoveryId=savedInstanceState?.getString("draft") ?: arguments?.getString("draft")
    }
    override fun onViewCreated(view:View,savedInstanceState:Bundle?) {
        adapter=ArrayAdapter(requireContext(),android.R.layout.simple_list_item_1,mutableListOf())
        adapter.setNotifyOnChange(false)
        binding.orderList.adapter=adapter
        binding.filename.doAfterTextChanged{if(!rendering)model.input(it.toString(),binding.description.text.toString())}
        binding.description.doAfterTextChanged{if(!rendering)model.input(binding.filename.text.toString(),it.toString())}
        binding.orderList.setOnItemClickListener {_,_,index,_->
            val form=model.state.value
            if(form.edit?.readOnly==true || form.observing)return@setOnItemClickListener
            val id=form.order.getOrNull(index) ?: return@setOnItemClickListener
            val moves=listOf(-1,1).filter{index+it in form.order.indices}
            MaterialAlertDialogBuilder(requireContext()).setTitle(adapter.getItem(index)).setItems(moves.map{getString(if(it<0)R.string.nodus_attachment_move_up else R.string.nodus_attachment_move_down)}.toTypedArray()){_,which->
                val latest=model.state.value
                if(latest.edit?.readOnly==true || latest.observing)return@setItems
                val position=latest.order.indexOf(id);val destination=position+moves[which]
                if(position in latest.order.indices && destination in latest.order.indices) {
                    val order=latest.order.toMutableList();java.util.Collections.swap(order,position,destination)
                    model.input(latest.fileName,latest.description,order)
                }
            }.show()
        }
        binding.startNew.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext()).setMessage(R.string.nodus_attachment_new_warning)
                .setNegativeButton(android.R.string.cancel,null).setPositiveButton(R.string.nodus_attachment_new_confirm){_,_->model.startNew(noteId,localKey,ordering)}.show()
        }
        dialog.setButton(AlertDialog.BUTTON_POSITIVE,getString(R.string.action_save),this){model.save()}
        dialog.setButton(AlertDialog.BUTTON_NEGATIVE,getString(R.string.nodus_attachment_keep),this){
            lifecycleScope.launch {
                if(exportedToken==model.state.value.inputToken || model.canKeepDraft())dismiss()
                else MaterialAlertDialogBuilder(requireContext()).setMessage(R.string.nodus_attachment_not_saved)
                    .setNegativeButton(android.R.string.cancel,null).setPositiveButton(R.string.nodus_attachment_export){_,_->exportDraft()}.show()
            }
        }
        dialog.setButton(AlertDialog.BUTTON_NEUTRAL,getString(R.string.nodus_attachment_export),this){
            if(model.state.value.edit==null && recoveryId==null) {
                NodusAttachmentDraftsDialog.build(noteId).show(parentFragmentManager,"attachment-drafts");dismiss()
            } else exportDraft()
        }
        model.state.collect(this){form->
            form.edit?.draft?.id?.let{recoveryId=it}
            val isOrder=form.edit?.draft?.kind=="order" || ordering
            dialog.setTitle(if(isOrder)R.string.nodus_attachment_order else R.string.nodus_attachment_details)
            rendering=true
            if(binding.filename.text.toString()!=form.fileName)binding.filename.setText(form.fileName)
            if(binding.description.text.toString()!=form.description)binding.description.setText(form.description)
            rendering=false
            binding.filenameLayout.isVisible=!isOrder;binding.descriptionLayout.isVisible=!isOrder;binding.orderList.isVisible=isOrder
            val editable=form.edit!=null && form.edit.readOnly.not() && !form.observing
            binding.filename.isEnabled=editable;binding.description.isEnabled=editable;binding.orderList.isEnabled=editable
            adapter.setNotifyOnChange(false)
            adapter.clear()
            val refs=form.edit?.draft?.references.orEmpty().associateBy{it.id}
            adapter.addAll(form.order.mapIndexed{index,id->"${index+1}. ${refs[id]?.fileName.orEmpty()}\n${refs[id]?.description.orEmpty()}"})
            adapter.notifyDataSetChanged()
            binding.status.setText(message(form))
            binding.startNew.isVisible=form.edit?.readOnly==true || form.code=="newer_input_retained" || form.code=="unreadable_saved_draft" || form.code=="observed_version_changed" || form.edit?.canCloseConfirmed==true
            binding.startNew.isEnabled=!form.busy
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                val original=form.edit?.draft?.references?.firstOrNull{it.id==form.edit.draft.attachmentId}
                val changed=isOrder || form.edit?.draft?.frozen!=null || original?.fileName!=form.fileName || original?.description!=form.description
                isEnabled=changed && !form.busy && form.edit!=null && !form.edit.readOnly && form.code !in setOf("conflict_retained","request_needs_review")
                setText(if(form.edit?.draft?.frozen!=null)R.string.nodus_attachment_retry else R.string.action_save)
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setText(if(form.edit==null || !form.locallySaved)R.string.nodus_attachment_close else R.string.nodus_attachment_keep)
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setText(if(form.edit==null && recoveryId==null)R.string.nodus_attachment_drafts else R.string.nodus_attachment_export)
            form.closeToken?.let{if(model.consumeConfirmedClose(it))dismiss()}
        }
        model.open(noteId,localKey,recoveryId,ordering,savedInstanceState?.getString("pendingName"),savedInstanceState?.getString("pendingDescription"),savedInstanceState?.getStringArrayList("pendingOrder"))
    }
    private fun message(form:NodusAttachmentForm):Int=when {
        form.code=="draft_not_saved" -> R.string.nodus_attachment_not_saved
        !form.locallySaved && form.inputToken>0 -> R.string.nodus_attachment_storing
        form.code=="confirmed_saved_draft" || form.edit?.canCloseConfirmed==true -> R.string.nodus_attachment_confirmed
        form.code=="input_invalid" -> R.string.nodus_attachment_input_invalid
        form.code=="scope_or_target_changed" || form.code=="invalid_saved_request" -> R.string.nodus_attachment_readonly
        form.code=="unreadable_saved_draft" -> R.string.nodus_attachment_unreadable
        form.code=="newer_input_retained" -> R.string.nodus_attachment_newer
        form.code=="observed_version_changed" -> R.string.nodus_attachment_version_changed
        form.code=="conflict_retained" -> R.string.nodus_attachment_conflict
        form.code=="request_needs_review" -> R.string.nodus_attachment_review
        form.code=="outcome_unknown" -> R.string.nodus_attachment_unknown
        form.code=="earlier_request_pending" -> R.string.nodus_attachment_earlier
        form.code in setOf("draft_changed","input_changed") -> R.string.nodus_attachment_changed
        form.code in setOf("waiting_for_snapshot","wait_for_snapshot","sync_first") -> R.string.nodus_attachment_snapshot
        form.code=="connection_inactive" -> R.string.nodus_conflict_paused
        form.edit==null && form.busy -> R.string.nodus_busy
        form.edit==null || form.code=="attachment_action_failed" || form.code=="input_invalid" -> R.string.nodus_attachment_failed
        !form.locallySaved -> R.string.nodus_attachment_storing
        form.edit.draft.frozen!=null -> R.string.nodus_attachment_waiting
        form.edit.draft.kind=="order" -> R.string.nodus_attachment_move_help
        else -> R.string.nodus_attachment_local
    }
    private fun exportDraft() {
        pendingExport=model.state.value
        export.launch("attachment-draft-${recoveryId ?: "input"}.json")
    }
    private fun toast(message:Int){context?.let{Toast.makeText(it,message,Toast.LENGTH_LONG).show()}}
    override fun onSaveInstanceState(outState:Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("draft",recoveryId)
        val form=model.state.value
        // Durable files are primary. A bounded Android-state fallback retains in-flight small input.
        if(!form.locallySaved && form.fileName.toByteArray().size+form.description.toByteArray().size+form.order.sumOf{it.toByteArray().size}<65536) {
            outState.putString("pendingName",form.fileName);outState.putString("pendingDescription",form.description)
            outState.putStringArrayList("pendingOrder",ArrayList(form.order))
        }
    }
    companion object {
        fun metadata(noteId:Long,key:String)=NodusAttachmentEditDialog().apply{arguments=bundleOf("note" to noteId,"key" to key)}
        fun order(noteId:Long)=NodusAttachmentEditDialog().apply{arguments=bundleOf("note" to noteId,"order" to true)}
        fun resume(noteId:Long,id:String)=NodusAttachmentEditDialog().apply{arguments=bundleOf("note" to noteId,"draft" to id)}
    }
}
