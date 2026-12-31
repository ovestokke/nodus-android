package org.qosp.notes.data.repo

import kotlinx.coroutines.flow.Flow
import me.msoul.datastore.defaultOf
import org.qosp.notes.data.model.IdMapping
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.data.model.NoteTask
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.NoteColor
import org.qosp.notes.data.sync.core.BaseResult
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.SortMethod

data class NodusLocalRoot(val connectionId: String, val mappingId: String, val wireId: String, val purged: Boolean)
data class NodusLocalScope(
    val connectionId: String?, val origin: String?, val realmId: String?,
    val connectionDevice: String?, val connectionEpoch: String?,
    val credentialOrigin: String?, val credentialDevice: String?, val credentialEpoch: String?,
    val installationOrigin: String?, val installationDevice: String?, val installationEpoch: String?,
    val validated: Boolean, val activeConnectionId: String?, val roots: List<NodusLocalRoot>,
)
/** Command-start local identity/scope assertion, not old UI content or upload authority. */
data class NodusNoteTarget(val noteId: Long, val creationDate: Long, val localOnly: Boolean, val deleted: Boolean, val scope: NodusLocalScope)

/** Exact local confirmation input plus the independently checked root/scope assertion. */
class NodusPurgeTarget internal constructor(val identity: NodusNoteTarget, val note: Note,
    internal val owner: Any, internal val mutationRevision: Long, internal val scopeRevision: Long,
    internal val canonicalRevisions: Map<Pair<String,String>,String?>)

internal fun Note.permanentDeleteSnapshot() = copy(taskList=taskList.map { it.copy() }, attachments=attachments.map { it.copy() },
    tags=tags.sortedBy { it.id }, reminders=reminders.sortedBy { it.id })

interface NoteRepository {
    suspend fun insertNote(note: Note, sync: Boolean = true): Long
    /** Optional per-row dispatch assertion; null preserves existing callers, never grants capture authority. */
    suspend fun updateNotes(vararg notes: Note, sync: Boolean = true, expectedStorage: Boolean? = null)
    /** Nodus editor local field patch. Null is unchanged; completion is not remote acceptance. */
    suspend fun patchEditorText(noteId: Long, title: String? = null, content: String? = null)
    /** Nodus color-only local patch; completion is not remote acceptance. */
    suspend fun patchEditorColor(noteId: Long, color: NoteColor)
    /** Nodus-only action fields; no supplied Note or remote acceptance result. */
    suspend fun removeEditorAttachment(noteId: Long, attachment: Attachment)
    suspend fun appendEditorAttachments(noteId: Long, attachments: List<Attachment>)
    /** Selected-Nodus local-only description field; never shared receipt acceptance. */
    suspend fun patchPrivateAttachmentDescription(noteId: Long, target: Attachment, description: String)
    /** Exact matched group after existing key normalization, read inside its owned commit.
     * Empty preserves the existing no-match/date-only result; never infer identity later. */
    suspend fun patchPrivateAttachmentDescriptionTargets(noteId: Long, targets: List<Attachment>, description: String): List<Attachment>
    suspend fun replaceEditorTasks(noteId: Long, tasks: List<NoteTask>)
    suspend fun setEditorKind(noteId: Long, isList: Boolean)
    /** Nodus Activity fields; values/targets are immutable submission intent. */
    suspend fun patchActivityPin(noteId: Long, pinned: Boolean)
    suspend fun patchActivityNotebook(noteId: Long, notebookId: Long?)
    suspend fun patchActivityCompactPreview(noteId: Long, compact: Boolean)
    suspend fun patchActivityArchive(noteId: Long, archived: Boolean)
    suspend fun patchActivityHidden(noteId: Long, hidden: Boolean)
    suspend fun patchActivityMarkdown(noteId: Long, enabled: Boolean)
    suspend fun patchActivityScreenAlwaysOn(noteId: Long, enabled: Boolean)
    suspend fun observeNodusNoteTarget(observed: Note): NodusNoteTarget
    suspend fun setNodusNoteLocality(target: NodusNoteTarget, localOnly: Boolean)
    suspend fun trashNodusNote(target: NodusNoteTarget)
    suspend fun restoreNodusNote(target: NodusNoteTarget)
    suspend fun observeNodusPurgeTarget(observed: Note): NodusPurgeTarget
    suspend fun purgeNodusNote(target: NodusPurgeTarget)
    suspend fun deleteAutomaticNotes(vararg notes: Note)
    suspend fun moveNotesToBin(vararg notes: Note, sync: Boolean = true, expectedStorage: Boolean? = null)
    suspend fun restoreNotes(vararg notes: Note, expectedStorage: Boolean? = null)
    suspend fun deleteNotes(vararg notes: Note, sync: Boolean = true, expectedStorage: Boolean? = null)
    suspend fun discardEmptyNotes(): Boolean
    suspend fun permanentlyDeleteNotesInBin()

    suspend fun syncNotes(): BaseResult
    suspend fun syncNotes(force: Boolean): BaseResult = syncNotes()
    fun getById(noteId: Long): Flow<Note?>
    fun getDeleted(sortMethod: SortMethod = defaultOf()): Flow<List<Note>>
    fun getArchived(sortMethod: SortMethod = defaultOf()): Flow<List<Note>>
    fun getNonDeleted(sortMethod: SortMethod = defaultOf()): Flow<List<Note>>
    fun getNonDeletedOrArchived(sortMethod: SortMethod = defaultOf()): Flow<List<Note>>
    fun getAll(sortMethod: SortMethod = defaultOf()): Flow<List<Note>>
    fun getByNotebook(notebookId: Long, sortMethod: SortMethod = defaultOf()): Flow<List<Note>>
    fun getNonRemoteNotes(provider: CloudService, sortMethod: SortMethod = defaultOf()): Flow<List<Note>>
    fun getNotesWithoutNotebook(sortMethod: SortMethod = defaultOf()): Flow<List<Note>>
    suspend fun getNotesByCloudService(provider: CloudService): Map<IdMapping, Note?>
    suspend fun deleteIdMappingsForCloudService(cloudService: CloudService)
}
