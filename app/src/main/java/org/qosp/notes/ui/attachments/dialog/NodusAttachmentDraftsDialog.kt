package org.qosp.notes.ui.attachments.dialog

import android.app.Dialog
import android.os.Bundle
import android.widget.ArrayAdapter
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.qosp.notes.R
import org.qosp.notes.data.sync.nodus.integration.NodusAttachmentDrafts
import org.qosp.notes.data.sync.nodus.integration.NodusDraftSummary

class NodusAttachmentDraftsDialog:DialogFragment() {
    private val drafts:NodusAttachmentDrafts by inject()
    override fun onCreateDialog(savedInstanceState:Bundle?):Dialog {
        val noteId=requireArguments().getLong("note")
        var rows=emptyList<NodusDraftSummary>()
        val adapter=ArrayAdapter(requireContext(),android.R.layout.simple_list_item_1,mutableListOf(getString(R.string.nodus_busy)))
        val dialog=MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.nodus_attachment_drafts)
            .setAdapter(adapter){_,index->rows.getOrNull(index)?.let{NodusAttachmentEditDialog.resume(noteId,it.id).show(parentFragmentManager,"attachment-draft")}}
            .setNegativeButton(R.string.nodus_attachment_close,null).create()
        lifecycleScope.launch {
            rows=drafts.list(noteId)
            adapter.clear()
            adapter.addAll(if(rows.isEmpty())listOf(getString(R.string.nodus_attachment_no_drafts)) else rows.map {row->
                row.draft?.let{draft->
                    val title=if(draft.kind=="order")getString(R.string.nodus_attachment_order) else draft.fileName.ifEmpty{getString(R.string.nodus_attachment_details)}
                    title+"\n"+getString(R.string.nodus_attachment_draft_scope,draft.scope.origin,draft.observedRevision)
                }
                    ?: getString(R.string.nodus_attachment_unreadable)
            })
        }
        return dialog
    }
    companion object {fun build(noteId:Long)=NodusAttachmentDraftsDialog().apply{arguments=bundleOf("note" to noteId)}}
}
