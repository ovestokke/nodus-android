package org.qosp.notes.ui.attachments.dialog

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.qosp.notes.data.repo.NoteRepository
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.PreferenceRepository
import java.time.Instant

class AttachmentDialogViewModel(private val noteRepository: NoteRepository, private val preferenceRepository: PreferenceRepository) : ViewModel() {
    private data class DescriptionContinuation(val nodus: Boolean, val targets: List<Attachment>?)
    private val descriptionSaves = Mutex()
    private val continuations = mutableMapOf<Pair<Long,Attachment>,DescriptionContinuation>()

    fun getAttachment(noteId: Long, target: Attachment) = noteRepository.getById(noteId).map { note ->
        note?.attachments?.find { it.sameReferenceAs(target) }
    }

    fun updateAttachmentDescription(noteId: Long, target: Attachment, description: String) {
        val id = noteId
        val observed = target.copy()
        val rawDescription = description
        viewModelScope.launch(Dispatchers.IO) { persistDescription(id, observed, rawDescription) }
    }

    /** VM-owned local work; losing an awaiter does not turn cancellation into success. */
    internal fun saveAttachmentDescription(noteId: Long, target: Attachment, description: String,
        expectedNodus: Boolean? = null): Deferred<Unit> {
        val observed = target.copy()
        // Acquire in call order before dispatching IO. Only this dialog's description saves
        // share this lane; a recreated view cannot race its retained predecessor's identity.
        return viewModelScope.async(start=CoroutineStart.UNDISPATCHED) {
            descriptionSaves.withLock {
                withContext(Dispatchers.IO) {
                    val nodus=preferenceRepository.get<CloudService>().first()==CloudService.NODUS
                    check(expectedNodus==null || expectedNodus==nodus) { "nodus_storage_selection_changed" }
                    val key=noteId to observed
                    val previous=continuations[key]
                    check(previous==null || previous.nodus==nodus) { "nodus_storage_selection_changed" }
                    check(previous==null || previous.targets!=null) { "private_description_target_changed" }
                    if(nodus) {
                        val committed=noteRepository.patchPrivateAttachmentDescriptionTargets(noteId,
                            previous?.targets ?: listOf(observed),description)
                        val next=committed.map { ref ->
                            // An already stable target needs no descriptor rebinding. Only its
                            // proven key is authority; the repository still reads current fields.
                            if(observed.localKey!=null && ref.localKey==observed.localKey) observed else ref
                        }
                        continuations[key]=DescriptionContinuation(true,next.takeIf { it.isNotEmpty() })
                        // Preserve raw Unit/no-match policy, but never claim a keyless draft saved
                        // when this command has no matched committed reference identity.
                        check(observed.localKey!=null || committed.isNotEmpty()) { "private_description_target_changed" }
                    } else {
                        persistDescription(noteId,observed,description,expectedNodus=false)
                        // The legacy Unit writer exposes no normalized identity result. Do not
                        // infer a replacement keyless target by path or its newly equal value.
                        continuations[key]=DescriptionContinuation(false,if(observed.localKey!=null)listOf(observed)else null)
                    }
                }
            }
        }
    }

    private suspend fun persistDescription(id: Long, observed: Attachment, rawDescription: String,
        expectedNodus: Boolean? = null) {
        val nodus = preferenceRepository.get<CloudService>().first() == CloudService.NODUS
        check(expectedNodus == null || expectedNodus == nodus) { "nodus_storage_selection_changed" }
        if (nodus) {
            noteRepository.patchPrivateAttachmentDescription(id, observed, rawDescription)
            return
        }
        val note = noteRepository.getById(id).first() ?: return
        noteRepository.updateNotes(
            note.copy(
                attachments = note.attachments.map {
                    if (it.sameReferenceAs(observed)) it.copy(description = rawDescription)
                    else it
                },
                modifiedDate = Instant.now().epochSecond,
            ),
            expectedStorage = false,
        )
    }
}
