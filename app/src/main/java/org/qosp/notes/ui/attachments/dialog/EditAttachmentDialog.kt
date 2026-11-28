package org.qosp.notes.ui.attachments.dialog

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.os.BundleCompat
import androidx.core.os.bundleOf
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel
import org.qosp.notes.R
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.databinding.DialogEditAttachmentBinding
import org.qosp.notes.ui.common.BaseDialog
import org.qosp.notes.ui.common.setButton
import org.qosp.notes.ui.utils.requestFocusAndKeyboard

class EditAttachmentDialog : BaseDialog<DialogEditAttachmentBinding>() {
    private val model: AttachmentDialogViewModel by viewModel()
    private var attachment: Attachment? = null
    private var noteId: Long? = null
    private var descriptionView: View? = null
    private var observation: Job? = null
    private var saveWaiter: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        attachment = arguments?.let { BundleCompat.getParcelable(it, ATTACHMENT, Attachment::class.java) }
        noteId = arguments?.getLong(NOTE_ID)
    }

    override fun createBinding(inflater: LayoutInflater) = DialogEditAttachmentBinding.inflate(layoutInflater)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val noteId = noteId ?: return
        val target = attachment ?: return
        val origin = dialog
        val input = binding.editTextDescription
        val expectedNodus = arguments?.takeIf { it.containsKey(EXPECTED_NODUS) }?.getBoolean(EXPECTED_NODUS)
        descriptionView = view
        var version = 0L
        var rendering = false
        var saving = false
        var firstRender = true
        fun current() = descriptionView === view && isAdded && !isRemoving && origin.isShowing

        input.doAfterTextChanged {
            if (!rendering) { version++; input.error = null }
        }
        origin.setTitle(getString(R.string.attachments_edit_description))
        origin.setButton(AlertDialog.BUTTON_POSITIVE,getString(R.string.action_save),this) {
            if (!current() || saving) return@setButton
            val submittedVersion = version
            val raw = input.text.toString()
            saving = true
            input.error = null
            origin.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            val command = model.saveAttachmentDescription(noteId,target,raw,expectedNodus)
            saveWaiter = lifecycleScope.launch {
                try {
                    var failure: Exception? = null
                    try { command.await() }
                    catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        failure = cancelled
                    } catch (error: Exception) { failure = error }
                    // Account once, present only on this exact surviving resumed dialog. A pause
                    // cannot cause a committed command to be resubmitted merely to close the UI.
                    lifecycle.withResumed {
                        if (!current()) return@withResumed
                        when {
                            failure is CancellationException -> input.error = getString(R.string.private_description_interrupted)
                            failure?.message == "private_description_target_changed" -> input.error = getString(R.string.private_description_target_changed)
                            failure != null -> input.error = getString(R.string.private_description_failed)
                            version == submittedVersion -> dismiss()
                            else -> Toast.makeText(origin.context,R.string.private_description_newer,Toast.LENGTH_LONG).show()
                        }
                    }
                } finally {
                    saving = false
                    if (current()) origin.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                }
            }
        }
        observation?.cancel()
        observation = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.getAttachment(noteId,target).collect { attachment ->
                    if (attachment == null || !current() || version != 0L || saving) return@collect
                    rendering = true
                    try {
                        if (input.text.toString() != attachment.description) input.setText(attachment.description)
                        if (firstRender && attachment.description.isEmpty()) input.requestFocusAndKeyboard()
                        firstRender = false
                    } finally { rendering = false }
                }
            }
        }
    }

    override fun onDestroyView() {
        descriptionView = null
        observation?.cancel(); observation = null
        saveWaiter?.cancel(); saveWaiter = null
        super.onDestroyView()
    }

    companion object {
        private const val ATTACHMENT = "ATTACHMENT"
        private const val NOTE_ID = "NOTE_ID"
        private const val EXPECTED_NODUS = "EXPECTED_NODUS"

        fun build(noteId: Long, attachment: Attachment, expectedNodus: Boolean? = null): EditAttachmentDialog {
            return EditAttachmentDialog().apply {
                arguments = bundleOf(ATTACHMENT to attachment,NOTE_ID to noteId).apply {
                    expectedNodus?.let { putBoolean(EXPECTED_NODUS,it) }
                }
            }
        }
    }
}
