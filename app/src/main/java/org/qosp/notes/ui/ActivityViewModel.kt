package org.qosp.notes.ui

import android.net.Uri
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.msoul.datastore.defaultOf
import org.qosp.notes.components.MediaStorageManager
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.Notebook
import org.qosp.notes.data.repo.NodusPurgeTarget
import org.qosp.notes.data.repo.permanentDeleteSnapshot
import org.qosp.notes.data.repo.NoteRepository
import org.qosp.notes.data.repo.NotebookRepository
import org.qosp.notes.data.repo.ReminderRepository
import org.qosp.notes.data.repo.TagRepository
import org.qosp.notes.data.sync.core.BaseResult
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.GroupNotesWithoutNotebook
import org.qosp.notes.preferences.LayoutMode
import org.qosp.notes.preferences.NoteDeletionTime
import org.qosp.notes.preferences.PreferenceRepository
import org.qosp.notes.preferences.SortMethod
import org.qosp.notes.preferences.SortNavdrawerNotebooksMethod
import org.qosp.notes.preferences.SortTagsMethod
import org.qosp.notes.ui.reminders.ReminderManager
import org.qosp.notes.ui.utils.Toaster
import java.time.Instant

class ActivityViewModel(
    private val noteRepository: NoteRepository,
    private val notebookRepository: NotebookRepository,
    private val preferenceRepository: PreferenceRepository,
    private val reminderRepository: ReminderRepository,
    private val reminderManager: ReminderManager,
    private val tagRepository: TagRepository,
    private val mediaStorageManager: MediaStorageManager,
    private val syncScope: SyncScope,
    private val toaster: Toaster,
) : ViewModel() {

    val notebooks: StateFlow<Pair<Boolean, List<Notebook>>> =
        preferenceRepository.get<GroupNotesWithoutNotebook>().flatMapLatest { groupNotesWithoutNotebook ->
            notebookRepository.getAll().map { notebooks ->
                (groupNotesWithoutNotebook == GroupNotesWithoutNotebook.YES) to notebooks
            }
        }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = (defaultOf<GroupNotesWithoutNotebook>() == GroupNotesWithoutNotebook.YES) to listOf(),
            )

    var showHiddenNotes: Boolean = false
    var notesToBackup: Set<Note>? = null
    var tempPhotoUri: Uri? = null

    suspend fun isNodusSelected() = preferenceRepository.get<org.qosp.notes.preferences.CloudService>().first() == org.qosp.notes.preferences.CloudService.NODUS

    fun syncAsync(force: Boolean = false): Deferred<BaseResult> = syncScope.async { noteRepository.syncNotes(force) }

    fun discardEmptyNotesAsync() = viewModelScope.async(Dispatchers.IO) { noteRepository.discardEmptyNotes() }

    internal class PermanentDeleteRequest internal constructor(
        internal val notes: List<Note>, internal val targets: List<NodusPurgeTarget>?, internal val wholeBin: Boolean,
    ) { val count get() = notes.size }
    internal data class PermanentDeleteResult(val deleted: Int, val kept: Int, val reminderCleanupPending: Boolean)

    /** Resolve membership and root/graph assertions BEFORE displaying confirmation, never on its positive tap. */
    internal suspend fun preparePermanentDelete(observed: List<Note>? = null, expectedNodus: Boolean? = null): PermanentDeleteRequest = withContext(Dispatchers.IO) {
        val nodus = isNodusSelected()
        check(expectedNodus == null || expectedNodus == nodus) { "nodus_storage_selection_changed" }
        val snapshots = (observed ?: noteRepository.getDeleted().first()).map { it.permanentDeleteSnapshot() }
        val targets = if (nodus) snapshots.map { noteRepository.observeNodusPurgeTarget(it) } else null
        PermanentDeleteRequest(snapshots,targets,observed == null)
    }

    /** The VM owns an explicitly confirmed command; a destroyed dialog cannot retarget it or report success. */
    internal fun permanentlyDeleteConfirmed(request: PermanentDeleteRequest): Deferred<PermanentDeleteResult> = viewModelScope.async(Dispatchers.IO) {
        var deleted = 0
        var kept = 0
        for ((index,note) in request.notes.withIndex()) {
            try {
                if (request.targets != null) noteRepository.purgeNodusNote(request.targets[index])
                else noteRepository.deleteNotes(note,expectedStorage=false)
                deleted++
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { kept++ }
        }
        var reminderCleanupPending = false
        if (deleted > 0) {
            try { reminderManager.reconcile(force=true) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { reminderCleanupPending = true }
        }
        if (request.targets == null && request.wholeBin && deleted > 0) mediaStorageManager.cleanUpStorage()
        PermanentDeleteResult(deleted,kept,reminderCleanupPending)
    }

    internal data class NoteLifecycleResult(val committedIds: List<Long>, val failures: Map<Long,Throwable>, val reminderFailures: Map<Long,Throwable>,
        val nodus: Boolean = true, val permanent: Boolean = false)

    /** Local mutation outcomes, not a sync receipt. The Activity VM owns work beyond the requesting view. */
    internal fun requestNoteLifecycle(notes: List<Note>, deleted: Boolean, expectedNodus: Boolean? = null,
        onResult: (NoteLifecycleResult) -> Unit = {}): Deferred<NoteLifecycleResult> {
        val original = notes.map { it.permanentDeleteSnapshot() }
        return viewModelScope.async {
            val result = try {
                val nodus = expectedNodus ?: isNodusSelected()
                withContext(Dispatchers.IO) {
                    if (!nodus) {
                        check(!isNodusSelected()) { "nodus_storage_selection_changed" }
                        val permanent = if (deleted) legacyDelete(original) else {
                            noteRepository.restoreNotes(*original.toTypedArray(),expectedStorage=false)
                            false
                        }
                        NoteLifecycleResult(original.map { it.id },emptyMap(),emptyMap(),nodus=false,permanent=permanent)
                    } else {
                        val committed = mutableListOf<Long>()
                        val failures = linkedMapOf<Long,Throwable>()
                        val reminderFailures = linkedMapOf<Long,Throwable>()
                        for (note in original) {
                            try {
                                check(isNodusSelected()) { "nodus_storage_selection_changed" }
                                commitNodusLifecycle(note,deleted)
                                committed += note.id
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { failures[note.id] = error; continue }
                            try { reminderManager.reconcile(force=true) }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { reminderFailures[note.id] = error }
                        }
                        NoteLifecycleResult(committed.toList(),failures.toMap(),reminderFailures.toMap())
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { NoteLifecycleResult(emptyList(),original.associate { it.id to error },emptyMap(),nodus=expectedNodus ?: true) }
            onResult(result)
            result
        }
    }

    private suspend fun commitNodusLifecycle(note: Note, deleted: Boolean) {
        val target = noteRepository.observeNodusNoteTarget(note)
        if (deleted) noteRepository.trashNodusNote(target) else noteRepository.restoreNodusNote(target)
    }

    /** Preserve legacy batching, reminder order, deletion preference and cleanup; callers assert their mode. */
    private suspend fun legacyDelete(original: List<Note>): Boolean {
        original.forEach { reminderManager.cancelAllRemindersForNote(it.id) }
        return when (preferenceRepository.get<NoteDeletionTime>().first()) {
            NoteDeletionTime.INSTANTLY -> {
                noteRepository.deleteNotes(*original.toTypedArray(),expectedStorage=false)
                mediaStorageManager.cleanUpStorage()
                true
            }
            else -> { noteRepository.moveNotesToBin(*original.toTypedArray(),expectedStorage=false); false }
        }
    }

    fun deleteNotes(vararg notes: Note): Job {
        val original = notes.toList()
        return viewModelScope.launch(Dispatchers.IO) {
            if (isNodusSelected()) {
                original.forEach {
                    commitNodusLifecycle(it,true)
                    reminderManager.reconcile(force=true) // Only after this row and its capture commit.
                }
                return@launch
            }
            legacyDelete(original)
        }
    }

    fun restoreNotes(vararg notes: Note): Job {
        val original = notes.toList()
        return viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching {
                if (isNodusSelected()) original.forEach {
                    commitNodusLifecycle(it,false)
                    reminderManager.reconcile(force=true)
                } else noteRepository.restoreNotes(*original.toTypedArray(),expectedStorage=false)
            }
            if (result.isFailure) {
                toaster.showLong(result.exceptionOrNull()?.message ?: "Error restoring notes")
            }
        }
    }

    /** Archive uses the same local outcome shape, without reminder work or a server-receipt wait. */
    internal fun requestNoteArchive(notes: List<Note>, archived: Boolean, expectedNodus: Boolean? = null,
        onResult: (NoteLifecycleResult) -> Unit = {}): Deferred<NoteLifecycleResult> {
        val original = notes.map { it.permanentDeleteSnapshot() }
        return viewModelScope.async {
            val result = try {
                val nodus = expectedNodus ?: isNodusSelected()
                withContext(Dispatchers.IO) {
                    if (!nodus) {
                        check(!isNodusSelected()) { "nodus_storage_selection_changed" }
                        val updates = original.map { it.copy(isArchived=archived,modifiedDate=Instant.now().epochSecond) }
                        val committed = mutableListOf<Long>()
                        val failures = linkedMapOf<Long,Throwable>()
                        try {
                            // The legacy repository itself is an ordered per-row loop, not an atomic batch.
                            for (note in updates) {
                                noteRepository.updateNotes(note,expectedStorage=false)
                                committed += note.id
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (error: Exception) { original.filter { it.id !in committed }.forEach { failures[it.id] = error } }
                        NoteLifecycleResult(committed,failures,emptyMap(),nodus=false)
                    } else {
                        val committed = mutableListOf<Long>()
                        val failures = linkedMapOf<Long,Throwable>()
                        for (note in original) {
                            try {
                                check(isNodusSelected()) { "nodus_storage_selection_changed" }
                                noteRepository.patchActivityArchive(note.id,archived)
                                committed += note.id
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { failures[note.id] = error }
                        }
                        NoteLifecycleResult(committed,failures,emptyMap())
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { NoteLifecycleResult(emptyList(),original.associate { it.id to error },emptyMap(),nodus=expectedNodus ?: true) }
            onResult(result)
            result
        }
    }

    fun archiveNotes(vararg notes: Note) =
        updateOwnedField(notes, { noteRepository.patchActivityArchive(it, true) }) { it.copy(isArchived = true, modifiedDate = Instant.now().epochSecond) }

    fun unarchiveNotes(vararg notes: Note) =
        updateOwnedField(notes, { noteRepository.patchActivityArchive(it, false) }) { it.copy(isArchived = false, modifiedDate = Instant.now().epochSecond) }

    /** Visibility is an owned local field, not a new privacy boundary or a server receipt. */
    internal fun requestNoteVisibility(notes: List<Note>, hidden: Boolean, expectedNodus: Boolean? = null,
        onResult: (NoteLifecycleResult) -> Unit = {}): Deferred<NoteLifecycleResult> {
        val original = notes.map { it.permanentDeleteSnapshot() }
        return viewModelScope.async {
            val result = try {
                val nodus = expectedNodus ?: isNodusSelected()
                withContext(Dispatchers.IO) {
                    val committed = mutableListOf<Long>()
                    val failures = linkedMapOf<Long,Throwable>()
                    if (!nodus) {
                        check(!isNodusSelected()) { "nodus_storage_selection_changed" }
                        val updates = original.map { it.copy(isHidden=hidden,modifiedDate=Instant.now().epochSecond) }
                        try {
                            for (note in updates) {
                                noteRepository.updateNotes(note,expectedStorage=false)
                                committed += note.id
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (error: Exception) { original.filter { it.id !in committed }.forEach { failures[it.id] = error } }
                    } else {
                        for (note in original) {
                            try {
                                check(isNodusSelected()) { "nodus_storage_selection_changed" }
                                noteRepository.patchActivityHidden(note.id,hidden)
                                committed += note.id
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { failures[note.id] = error }
                        }
                    }
                    NoteLifecycleResult(committed,failures,emptyMap(),nodus=nodus)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { NoteLifecycleResult(emptyList(),original.associate { it.id to error },emptyMap(),nodus=expectedNodus ?: true) }
            onResult(result)
            result
        }
    }

    fun showNotes(vararg notes: Note) =
        updateOwnedField(notes, { noteRepository.patchActivityHidden(it, false) }) { it.copy(isHidden = false, modifiedDate = Instant.now().epochSecond) }

    fun hideNotes(vararg notes: Note) =
        updateOwnedField(notes, { noteRepository.patchActivityHidden(it, true) }) { it.copy(isHidden = true, modifiedDate = Instant.now().epochSecond) }

    /** Observed per-row inverse intent is frozen; widget work belongs to the application after LOCAL commit. */
    internal fun requestNotePin(notes: List<Note>, expectedNodus: Boolean? = null, afterCommit: () -> Unit = {},
        onResult: (NoteLifecycleResult) -> Unit = {}): Deferred<NoteLifecycleResult> {
        val original = notes.map { it.permanentDeleteSnapshot() }
        val targets = original.associate { it.id to !it.isPinned }
        return viewModelScope.async {
            val result = try {
                val nodus = expectedNodus ?: isNodusSelected()
                withContext(Dispatchers.IO) {
                    val committed = mutableListOf<Long>()
                    val failures = linkedMapOf<Long,Throwable>()
                    try {
                        if (!nodus) {
                            check(!isNodusSelected()) { "nodus_storage_selection_changed" }
                            val updates = original.map { it.copy(isPinned=targets.getValue(it.id),modifiedDate=Instant.now().epochSecond) }
                            try {
                                for (note in updates) {
                                    noteRepository.updateNotes(note,expectedStorage=false)
                                    committed += note.id
                                }
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { original.filter { it.id !in committed }.forEach { failures[it.id] = error } }
                        } else {
                            for (note in original) {
                                try {
                                    check(isNodusSelected()) { "nodus_storage_selection_changed" }
                                    noteRepository.patchActivityPin(note.id,targets.getValue(note.id))
                                    committed += note.id
                                } catch (cancel: CancellationException) { throw cancel }
                                catch (error: Exception) { failures[note.id] = error }
                            }
                        }
                        NoteLifecycleResult(committed,failures,emptyMap(),nodus=nodus)
                    } finally {
                        if (committed.isNotEmpty()) syncScope.launch(Dispatchers.Main) {
                            try { afterCommit() }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { Log.w("NotePin", "Postcommit widget refresh failed",error) }
                        }
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { NoteLifecycleResult(emptyList(),original.associate { it.id to error },emptyMap(),nodus=expectedNodus ?: true) }
            onResult(result)
            result
        }
    }

    fun pinNotes(vararg notes: Note): Job {
        val original = notes.toList()
        val targets = original.map { it.id to !it.isPinned }
        return viewModelScope.launch(Dispatchers.IO) {
            if (isNodusSelected()) targets.forEach { (id, pinned) -> noteRepository.patchActivityPin(id, pinned) }
            else noteRepository.updateNotes(*original.map { it.copy(isPinned = !it.isPinned, modifiedDate = Instant.now().epochSecond) }.toTypedArray(), expectedStorage=false)
        }
    }

    /** Preview is device-only: no modifiedDate, capture generation, reminder or widget work. */
    internal fun requestNotePreview(notes: List<Note>, compact: Boolean, expectedNodus: Boolean? = null,
        onResult: (NoteLifecycleResult) -> Unit = {}): Deferred<NoteLifecycleResult> {
        val original = notes.map { it.permanentDeleteSnapshot() }
        return viewModelScope.async {
            val result = try {
                val nodus = expectedNodus ?: isNodusSelected()
                withContext(Dispatchers.IO) {
                    val committed = mutableListOf<Long>()
                    val failures = linkedMapOf<Long,Throwable>()
                    if (!nodus) {
                        check(!isNodusSelected()) { "nodus_storage_selection_changed" }
                        val updates = original.map { it.copy(isCompactPreview=compact) }
                        try {
                            for (note in updates) {
                                noteRepository.updateNotes(note,expectedStorage=false)
                                committed += note.id
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (error: Exception) { original.filter { it.id !in committed }.forEach { failures[it.id] = error } }
                    } else {
                        for (note in original) {
                            try {
                                check(isNodusSelected()) { "nodus_storage_selection_changed" }
                                noteRepository.patchActivityCompactPreview(note.id,compact)
                                committed += note.id
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { failures[note.id] = error }
                        }
                    }
                    NoteLifecycleResult(committed,failures,emptyMap(),nodus=nodus)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { NoteLifecycleResult(emptyList(),original.associate { it.id to error },emptyMap(),nodus=expectedNodus ?: true) }
            onResult(result)
            result
        }
    }

    fun compactPreviewNotes(vararg notes: Note): Job {
        val original = notes.toList()
        val targets = original.map { it.id }
        return viewModelScope.launch(Dispatchers.IO) {
            if (isNodusSelected()) targets.forEach { noteRepository.patchActivityCompactPreview(it, true) }
            else noteRepository.updateNotes(*original.map { it.copy(isCompactPreview = true) }.toTypedArray(), expectedStorage=false)
        }
    }

    fun fullPreviewNotes(vararg notes: Note) = updateOwnedField(notes, { noteRepository.patchActivityCompactPreview(it, false) }) { it.copy(isCompactPreview = false) }

    internal suspend fun notebookMoveChoices(): List<Notebook> = withContext(Dispatchers.IO) { notebookRepository.getAll().first().toList() }

    internal fun requestNoteNotebookMove(notes: List<Note>, notebookId: Long?, expectedNodus: Boolean? = null,
        onResult: (NoteLifecycleResult) -> Unit = {}): Deferred<NoteLifecycleResult> {
        val original = notes.map { it.permanentDeleteSnapshot() }
        return viewModelScope.async {
            val result = try {
                val nodus = expectedNodus ?: isNodusSelected()
                withContext(Dispatchers.IO) {
                    val committed = mutableListOf<Long>()
                    val failures = linkedMapOf<Long,Throwable>()
                    if (!nodus) {
                        check(!isNodusSelected()) { "nodus_storage_selection_changed" }
                        val updates = original.map { it.copy(notebookId=notebookId,modifiedDate=Instant.now().epochSecond) }
                        try {
                            for (note in updates) {
                                noteRepository.updateNotes(note,expectedStorage=false)
                                committed += note.id
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (error: Exception) { original.filter { it.id !in committed }.forEach { failures[it.id] = error } }
                    } else {
                        for (note in original) {
                            try {
                                check(isNodusSelected()) { "nodus_storage_selection_changed" }
                                noteRepository.patchActivityNotebook(note.id,notebookId)
                                committed += note.id
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { failures[note.id] = error }
                        }
                    }
                    NoteLifecycleResult(committed,failures,emptyMap(),nodus=nodus)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { NoteLifecycleResult(emptyList(),original.associate { it.id to error },emptyMap(),nodus=expectedNodus ?: true) }
            onResult(result)
            result
        }
    }

    fun moveNotes(notebookId: Long?, vararg notes: Note): Job {
        val original = notes.toList()
        val targets = original.map { it.id }
        return viewModelScope.launch(Dispatchers.IO) {
            if (isNodusSelected()) targets.forEach { noteRepository.patchActivityNotebook(it, notebookId) }
            else noteRepository.updateNotes(*original.map { it.copy(notebookId = notebookId, modifiedDate = Instant.now().epochSecond) }.toTypedArray(), expectedStorage=false)
        }
    }

    fun makeNotesSyncable(vararg notes: Note) = updateLocality(notes, false)

    fun makeNotesLocal(vararg notes: Note) = updateLocality(notes, true)

    fun makeNotesFullPreview(vararg notes: Note) = updateOwnedField(notes, { noteRepository.patchActivityCompactPreview(it, false) }) { it.copy(isCompactPreview = false) }

    fun makeNotesCompactPreview(vararg notes: Note) = updateOwnedField(notes, { noteRepository.patchActivityCompactPreview(it, true) }) { it.copy(isCompactPreview = true) }

    internal fun requestNoteMarkdown(notes: List<Note>, enabled: Boolean, expectedNodus: Boolean? = null,
        onResult: (NoteLifecycleResult) -> Unit = {}): Deferred<NoteLifecycleResult> {
        val original = notes.map { it.permanentDeleteSnapshot() }
        return viewModelScope.async {
            val result = try {
                val nodus = expectedNodus ?: isNodusSelected()
                withContext(Dispatchers.IO) {
                    val committed = mutableListOf<Long>()
                    val failures = linkedMapOf<Long,Throwable>()
                    if (!nodus) {
                        check(!isNodusSelected()) { "nodus_storage_selection_changed" }
                        val updates = original.map { it.copy(isMarkdownEnabled=enabled,modifiedDate=Instant.now().epochSecond) }
                        try {
                            for (note in updates) {
                                noteRepository.updateNotes(note,expectedStorage=false)
                                committed += note.id
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (error: Exception) { original.filter { it.id !in committed }.forEach { failures[it.id] = error } }
                    } else {
                        for (note in original) {
                            try {
                                check(isNodusSelected()) { "nodus_storage_selection_changed" }
                                noteRepository.patchActivityMarkdown(note.id,enabled)
                                committed += note.id
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { failures[note.id] = error }
                        }
                    }
                    NoteLifecycleResult(committed,failures,emptyMap(),nodus=nodus)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { NoteLifecycleResult(emptyList(),original.associate { it.id to error },emptyMap(),nodus=expectedNodus ?: true) }
            onResult(result)
            result
        }
    }

    /** Stored screen intent is device-only; the originating editor observes it, never application scope. */
    internal fun requestNoteScreenAlwaysOn(notes: List<Note>, enabled: Boolean, expectedNodus: Boolean? = null,
        onResult: (NoteLifecycleResult) -> Unit = {}): Deferred<NoteLifecycleResult> {
        val original = notes.map { it.permanentDeleteSnapshot() }
        return viewModelScope.async {
            val result = try {
                val nodus = expectedNodus ?: isNodusSelected()
                withContext(Dispatchers.IO) {
                    val committed = mutableListOf<Long>()
                    val failures = linkedMapOf<Long,Throwable>()
                    if (!nodus) {
                        check(!isNodusSelected()) { "nodus_storage_selection_changed" }
                        val updates = original.map { it.copy(screenAlwaysOn=enabled) }
                        try {
                            for (note in updates) {
                                noteRepository.updateNotes(note,expectedStorage=false)
                                committed += note.id
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (error: Exception) { original.filter { it.id !in committed }.forEach { failures[it.id] = error } }
                    } else {
                        for (note in original) {
                            try {
                                check(isNodusSelected()) { "nodus_storage_selection_changed" }
                                noteRepository.patchActivityScreenAlwaysOn(note.id,enabled)
                                committed += note.id
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { failures[note.id] = error }
                        }
                    }
                    NoteLifecycleResult(committed,failures,emptyMap(),nodus=nodus)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { NoteLifecycleResult(emptyList(),original.associate { it.id to error },emptyMap(),nodus=expectedNodus ?: true) }
            onResult(result)
            result
        }
    }

    fun disableScreenAlwaysOn(vararg notes: Note) = updateOwnedField(notes, { noteRepository.patchActivityScreenAlwaysOn(it, false) }) { it.copy(screenAlwaysOn = false) }

    fun enableScreenAlwaysOn(vararg notes: Note) = updateOwnedField(notes, { noteRepository.patchActivityScreenAlwaysOn(it, true) }) { it.copy(screenAlwaysOn = true) }

    fun disableMarkdown(vararg notes: Note) =
        updateOwnedField(notes, { noteRepository.patchActivityMarkdown(it, false) }) { it.copy(isMarkdownEnabled = false, modifiedDate = Instant.now().epochSecond) }

    fun enableMarkdown(vararg notes: Note) =
        updateOwnedField(notes, { noteRepository.patchActivityMarkdown(it, true) }) { it.copy(isMarkdownEnabled = true, modifiedDate = Instant.now().epochSecond) }

    fun duplicateNotes(vararg notes: Note) = notes.forEachAsync { note ->
        val oldId = note.id
        val cloned = note.copy(
            id = 0L,
            creationDate = Instant.now().epochSecond,
            modifiedDate = Instant.now().epochSecond,
            deletionDate = if (note.isDeleted) Instant.now().epochSecond else null
        )

        val newId = noteRepository.insertNote(cloned)
        tagRepository.copyTags(oldId, newId)
        reminderRepository.copyReminders(oldId, newId)

        reminderRepository
            .getByNoteId(newId)
            .first()
            .forEach {
                reminderManager.schedule(it.id, it.date, it.noteId,it.name,it.alarmFingerprint)
            }
    }

    fun setLayoutMode(layoutMode: LayoutMode) {
        viewModelScope.launch(Dispatchers.IO) { preferenceRepository.set(layoutMode) }
    }

    fun setSortMethod(method: SortMethod) {
        viewModelScope.launch(Dispatchers.IO) { preferenceRepository.set(method) }
    }

    fun setSortTagsMethod(method: SortTagsMethod) {
        viewModelScope.launch(Dispatchers.IO) { preferenceRepository.set(method) }
    }

    fun setSortNavdrawerNotebooksMethod(method: SortNavdrawerNotebooksMethod) {
        viewModelScope.launch(Dispatchers.IO) { preferenceRepository.set(method) }
    }

    suspend fun createImageFile(): Uri? {
        val (uri, _) = mediaStorageManager.createMediaFile(type = MediaStorageManager.MediaType.IMAGE) ?: return null
        tempPhotoUri = uri
        return uri
    }

    /**
     * Creates a file for the shared media in app's private storage
     * @param uri The source URI of the media file
     * @param mimeType The MIME type of the media
     * @return The new URI in app's private storage, or null if creation failed
     */
    suspend fun copyMediaToPrivateStorage(uri: Uri, mimeType: String): Uri? = withContext(Dispatchers.IO) {
        val mediaType = when {
            mimeType.startsWith("image/") -> MediaStorageManager.MediaType.IMAGE
            mimeType.startsWith("video/") -> MediaStorageManager.MediaType.VIDEO
            mimeType.startsWith("audio/") -> MediaStorageManager.MediaType.AUDIO
            else -> return@withContext null
        }

        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)?.let { ".$it" }
            ?: mediaType.defaultExtension

        mediaStorageManager.createMediaFile(mediaType, extension)?.first
    }

    private fun updateOwnedField(
        notes: Array<out Note>,
        nodus: suspend (Long) -> Unit,
        legacy: (Note) -> Note,
    ): Job {
        val original = notes.toList()
        val targets = original.map { it.id }
        return viewModelScope.launch(Dispatchers.IO) {
            if (isNodusSelected()) targets.forEach { nodus(it) }
            else noteRepository.updateNotes(*original.map(legacy).toTypedArray(), expectedStorage=false)
        }
    }

    private fun updateLocality(notes: Array<out Note>, localOnly: Boolean): Job {
        val original = notes.toList()
        return viewModelScope.launch(Dispatchers.IO) {
            if (isNodusSelected()) original.forEach {
                noteRepository.setNodusNoteLocality(noteRepository.observeNodusNoteTarget(it),localOnly)
            } else noteRepository.updateNotes(*original.map { it.copy(isLocalOnly=localOnly) }.toTypedArray(),expectedStorage=false)
        }
    }

    private inline fun Array<out Note>.forEachAsync(crossinline block: suspend CoroutineScope.(Note) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) { forEach { block(it) } }
    }
}
