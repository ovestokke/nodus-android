package org.qosp.notes.data.repo

import android.util.Log
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.msoul.datastore.defaultOf
import org.qosp.notes.data.DatabaseConverters
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.data.model.NoteTask
import org.qosp.notes.data.dao.IdMappingDao
import org.qosp.notes.data.dao.NoteDao
import org.qosp.notes.data.dao.ReminderDao
import org.qosp.notes.data.model.IdMapping
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.NoteEntity
import org.qosp.notes.data.model.NoteColor
import org.qosp.notes.data.sync.core.AvailabilityStatus
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.core.BaseResult
import org.qosp.notes.data.sync.core.GenericError
import org.qosp.notes.data.sync.core.ISyncBackend
import org.qosp.notes.data.sync.core.NoteAction
import org.qosp.notes.data.sync.core.ProcessRemoteActions
import org.qosp.notes.data.sync.core.RemoteOperation.Create
import org.qosp.notes.data.sync.core.RemoteOperation.Delete
import org.qosp.notes.data.sync.core.RemoteOperation.Update
import org.qosp.notes.data.sync.core.Success
import org.qosp.notes.data.sync.core.SyncMethod
import org.qosp.notes.data.sync.core.SyncNotesResult
import org.qosp.notes.data.sync.core.SynchronizeNotes
import org.qosp.notes.data.sync.getMapping
import org.qosp.notes.data.sync.toLocalNote
import org.qosp.notes.data.sync.updateLocalNote
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.SortMethod
import org.qosp.notes.ui.utils.Toaster
import java.time.Instant
import org.qosp.notes.data.sync.nodus.storage.NodusNoteText

class NoteRepositoryImpl(
    private val noteDao: NoteDao,
    private val idMappingDao: IdMappingDao,
    private val reminderDao: ReminderDao,
    private val backendProvider: BackendProvider,
    private val synchronizeNotes: SynchronizeNotes,
    private val processRemoteActions: ProcessRemoteActions,
    private val syncingScope: SyncScope,
    private val toaster: Toaster,
    private val nodus: org.qosp.notes.data.sync.nodus.integration.NodusAppBridge? = null,
    private val nodusController: org.qosp.notes.data.sync.nodus.integration.NodusController? = null
) : NoteRepository {

    private suspend fun <T> capture(shared: Boolean = true, expectedStorage: Boolean? = null, scope: org.qosp.notes.data.sync.nodus.integration.NodusMutationScope = org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Full, block: suspend () -> T): T = nodus?.mutate(shared, expectedStorage=expectedStorage, scope=scope, block=block) ?: block()

    private val tag = NoteRepositoryImpl::class.java.simpleName
    private val syncMutex = Mutex()

    private suspend fun cleanMappingsForLocalNotes(vararg notes: Note) {
        val n = notes.filter { it.isLocalOnly }
        Log.d(tag, "cleanMappingsForLocalNotes: Cleaning ${n.size} local-only notes from ${notes.size} total")
        idMappingDao.setNotesToBeDeleted(*n.map { it.id }.toLongArray())
    }

    override suspend fun syncNotes(): BaseResult = syncNotes(force = false)

    override suspend fun syncNotes(force: Boolean): BaseResult {
        nodusController?.syncIfSelected(force = force)?.let { return it }
        Log.d(tag, "syncNotes: Starting synchronization")

        val syncProvider = backendProvider.syncProvider.value
        if (syncProvider == null || !backendProvider.isSyncing) {
            Log.i(tag, "syncNotes: Sync not available or disabled")
            return Success
        }

        // Check backend availability before proceeding
        when (val status = syncProvider.isAvailable()) {
            is AvailabilityStatus.Available -> {
                Log.d(tag, "syncNotes: Backend is available")
            }

            is AvailabilityStatus.Unavailable -> {
                Log.w(tag, "syncNotes: Backend unavailable - ${status.reason}")
                toaster.showLong(status.reason)
                return GenericError(status.reason)
            }
        }

        return syncMutex.withLock {
            val syncMethod =
                if (idMappingDao.getCountByCloudService(syncProvider.type) == 0)
                    SyncMethod.TITLE else SyncMethod.MAPPING
            try {
                // Get all local notes (excluding local-only ones)
                val localNotes = getAll().first().filterNot { it.isLocalOnly || it.isDeleted }

                // Get all remote notes and convert to metadata
                val allRemoteNotes =
                    syncProvider.getAll() ?: return@withLock GenericError("Failed to fetch remote notes")
                Log.d(
                    tag, "syncNotes: Syncing by $syncMethod. " +
                        "Found ${allRemoteNotes.size} remote notes, and ${localNotes.size} local notes"
                )

                // Use SynchronizeNotes to determine what updates are needed
                val syncResult =
                    synchronizeNotes(localNotes, allRemoteNotes, service = syncProvider.type, syncMethod)
                Log.d(
                    tag, "sync updates: ${syncResult.localUpdates.size} local, " +
                        "${syncResult.remoteUpdates.size} remote"
                )

                if (syncMethod == SyncMethod.TITLE) applyMappingChanges(syncResult, syncProvider) // Initial import
                applyLocalUpdates(syncResult.localUpdates, syncProvider)
                applyRemoteUpdates(syncResult.remoteUpdates)
                Log.i(tag, "syncNotes: Synchronization completed successfully")
            } catch (e: Exception) {
                Log.e(tag, "syncNotes: Synchronization failed: ${e.message}", e)
                return@withLock GenericError(e.message ?: "Unknown error")
            }
            Success
        }
    }

    private suspend fun applyLocalUpdates(localUpdates: List<NoteAction>, syncProvider: ISyncBackend) {
        for (action in localUpdates) {
            try {
                when (action) {
                    is NoteAction.Create -> {
                        val syncNote = action.remoteNote
                        val noteId = insertNote(syncNote.toLocalNote(defaultPinned = false), sync = false)
                        idMappingDao.insert(syncNote.getMapping(noteId, syncProvider.type))
                    }

                    is NoteAction.Update -> {
                        val mergedNote = action.remoteNote.updateLocalNote(action.note)
                        val note = if (action.note.isList) {
                            val tasks = mergedNote.mdToTaskList(mergedNote.content)
                            mergedNote.copy(content = "", taskList = tasks, isList = true)
                        } else {
                            mergedNote
                        }
                        idMappingDao.updateNoteExtras(
                            localId = action.note.id,
                            cloudService = syncProvider.type,
                            extras = action.remoteNote.extra
                        )
                        updateNote(note, sync = false)
                    }

                    is NoteAction.Delete -> {
                        moveNotesToBin(action.note, sync = false)
                    }
                }
            } catch (e: Exception) {
                Log.e(tag, "applyLocalUpdates: Failed to apply action $action: ${e.message}")
            }
        }
    }

    private fun applyRemoteUpdates(remoteUpdates: List<NoteAction>) {
        for (action in remoteUpdates) {
            try {
                when (action) {
                    is NoteAction.Create -> processRemoteActions(action.note.id, Create(action.note))
                    is NoteAction.Update -> processRemoteActions(action.note.id, Update(action.note))
                    is NoteAction.Delete -> processRemoteActions(action.note.id, Delete(action.note))
                }
            } catch (e: Exception) {
                Log.e(tag, "applyRemoteUpdates: Failed to apply action $action: ${e.message}")
            }
        }
    }

    private suspend fun applyMappingChanges(syncResult: SyncNotesResult, syncProvider: ISyncBackend) {
        syncResult.newMappings.forEach { idMappingDao.insert(it) }
        syncResult.localUpdates.filterIsInstance<NoteAction.Update>().map {
            it.remoteNote.getMapping(it.note.id, syncProvider.type)
        }.forEach { idMappingDao.insert(it) }
        syncResult.remoteUpdates.filterIsInstance<NoteAction.Update>().map {
            it.remoteNote.getMapping(it.note.id, syncProvider.type)
        }.forEach { idMappingDao.insert(it) }
    }

    override suspend fun insertNote(note: Note, sync: Boolean): Long {
        Log.d(tag, "insertNote: Creating note, isLocalOnly=${note.isLocalOnly}")
        val nodusStorage = nodus?.selectedForStorage() == true
        val entity = note.copy(taskList=note.taskList.map { it.copy(localKey=java.util.UUID.randomUUID().toString()) },attachments=note.attachments.map { it.copy(localKey=java.util.UUID.randomUUID().toString()) }).toEntity()
        val scope = if (note.id > 0L) org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=setOf(note.id))
        else org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.CreatedNote
        val noteId = capture(sync, expectedStorage=nodusStorage, scope=scope) { if(nodusStorage)noteDao.insertNodusPreservingText(entity) else noteDao.insert(entity) }
        if (note.isLocalOnly.not() && backendProvider.isSyncing && sync) {
            val note1 = note.copy(id = noteId)
            processRemoteActions(note1.id, Create(note1))
        }
        return noteId
    }

    override suspend fun updateNotes(vararg notes: Note, sync: Boolean, expectedStorage: Boolean?) = notes.forEach { updateNote(it, sync, expectedStorage) }

    override suspend fun patchEditorText(noteId: Long, title: String?, content: String?) {
        require(noteId > 0 && (title != null || content != null))
        val titleBytes = NodusNoteText.utf8(title)
        val contentBytes = NodusNoteText.utf8(content)
        capture(expectedStorage=true, scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=setOf(noteId))) {
            NodusNoteText.requireUtf8(noteDao.textEncoding())
            check(noteDao.patchEditorText(noteId, titleBytes, contentBytes, Instant.now().epochSecond) == 1) { "editor_target_missing" }
        }
    }

    override suspend fun patchEditorColor(noteId: Long, color: NoteColor) {
        require(noteId > 0)
        capture(expectedStorage=true, scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=setOf(noteId))) {
            noteDao.checkNodusTextStorage()
            check(noteDao.patchEditorColor(noteId, color, Instant.now().epochSecond) == 1) { "editor_target_missing" }
        }
    }

    private suspend fun editorAction(noteId: Long, update: suspend () -> Int) {
        require(noteId > 0)
        checkNotNull(nodus) { "nodus_storage_unavailable" }.mutate(expectedStorage=true, scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=setOf(noteId))) {
            noteDao.checkNodusTextStorage()
            check(update() == 1) { "editor_target_missing" }
        }
    }

    override suspend fun removeEditorAttachment(noteId: Long, attachment: Attachment) = editorAction(noteId) {
        val current = DatabaseConverters.attachmentsFromJson(checkNotNull(noteDao.editorAttachmentJson(noteId)) { "editor_target_missing" })
        val index = current.indexOfFirst { it.sameReferenceAs(attachment) }
        val remaining = current.filterIndexed { position, _ -> position != index }
        noteDao.patchEditorAttachments(noteId, DatabaseConverters.jsonFromAttachments(remaining), Instant.now().epochSecond)
    }

    override suspend fun appendEditorAttachments(noteId: Long, attachments: List<Attachment>) {
        val additions = attachments.toList()
        editorAction(noteId) {
            val current = DatabaseConverters.attachmentsFromJson(checkNotNull(noteDao.editorAttachmentJson(noteId)) { "editor_target_missing" })
            noteDao.patchEditorAttachments(noteId, DatabaseConverters.jsonFromAttachments(current + additions), Instant.now().epochSecond)
        }
    }

    override suspend fun patchPrivateAttachmentDescription(noteId: Long, target: Attachment, description: String) = editorAction(noteId) {
        val localOnly = checkNotNull(noteDao.editorLocalOnly(noteId)) { "editor_target_missing" }
        check(localOnly) { "nodus_attachment_description_scope_changed" }
        val current = DatabaseConverters.attachmentsFromJson(checkNotNull(noteDao.editorAttachmentJson(noteId)) { "editor_target_missing" })
        val updated = current.map { if (it.sameReferenceAs(target)) it.copy(description=description) else it }
        noteDao.patchEditorAttachments(noteId, DatabaseConverters.jsonFromAttachments(updated), Instant.now().epochSecond)
    }

    override suspend fun patchPrivateAttachmentDescriptionTargets(noteId: Long, targets: List<Attachment>, description: String): List<Attachment> {
        require(noteId > 0 && targets.isNotEmpty())
        val observed=targets.map { it.copy() }
        var matched=emptyList<Int>()
        var written=emptyList<Attachment>()
        var committed=emptyList<Attachment>()
        checkNotNull(nodus) { "nodus_storage_unavailable" }.mutate(expectedStorage=true,readAfterMutation={
            val normalized=DatabaseConverters.attachmentsFromJson(checkNotNull(noteDao.editorAttachmentJson(noteId)) { "editor_target_missing" })
            // Positions are proof only while this exact transaction/order remains fixed.
            // Existing normalization changes keys, never list order or other ref fields.
            check(normalized.size==written.size && normalized.indices.all {
                normalized[it].copy(localKey=null)==written[it].copy(localKey=null)
            }) { "private_description_target_changed" }
            committed=matched.map { normalized[it].copy() }
            check(committed.all { it.localKey!=null } && committed.map { it.localKey }.distinct().size==committed.size) {
                "private_description_target_changed"
            }
        }, scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=setOf(noteId))) {
            noteDao.checkNodusTextStorage()
            val localOnly=checkNotNull(noteDao.editorLocalOnly(noteId)) { "editor_target_missing" }
            check(localOnly) { "nodus_attachment_description_scope_changed" }
            val current=DatabaseConverters.attachmentsFromJson(checkNotNull(noteDao.editorAttachmentJson(noteId)) { "editor_target_missing" })
            matched=current.indices.filter { i -> observed.any { current[i].sameReferenceAs(it) } }
            written=current.mapIndexed { i,ref -> if(i in matched) ref.copy(description=description) else ref }
            check(noteDao.patchEditorAttachments(noteId,DatabaseConverters.jsonFromAttachments(written),Instant.now().epochSecond)==1) { "editor_target_missing" }
        }
        return committed
    }

    override suspend fun replaceEditorTasks(noteId: Long, tasks: List<NoteTask>) {
        val json = DatabaseConverters.jsonFromTasks(tasks.toList())
        editorAction(noteId) { noteDao.patchEditorTasks(noteId, json, Instant.now().epochSecond) }
    }

    override suspend fun setEditorKind(noteId: Long, isList: Boolean) = editorAction(noteId) {
        noteDao.patchEditorKind(noteId, isList, Instant.now().epochSecond)
    }

    override suspend fun patchActivityPin(noteId: Long, pinned: Boolean) = editorAction(noteId) {
        noteDao.patchActivityPin(noteId, pinned, Instant.now().epochSecond)
    }

    override suspend fun patchActivityNotebook(noteId: Long, notebookId: Long?) = editorAction(noteId) {
        noteDao.patchActivityNotebook(noteId, notebookId, Instant.now().epochSecond)
    }

    override suspend fun patchActivityCompactPreview(noteId: Long, compact: Boolean) = editorAction(noteId) {
        noteDao.patchActivityCompactPreview(noteId, compact)
    }

    override suspend fun patchActivityArchive(noteId: Long, archived: Boolean) = editorAction(noteId) {
        noteDao.patchActivityArchive(noteId, archived, Instant.now().epochSecond)
    }

    override suspend fun patchActivityHidden(noteId: Long, hidden: Boolean) = editorAction(noteId) {
        noteDao.patchActivityHidden(noteId, hidden, Instant.now().epochSecond)
    }

    override suspend fun patchActivityMarkdown(noteId: Long, enabled: Boolean) = editorAction(noteId) {
        noteDao.patchActivityMarkdown(noteId, enabled, Instant.now().epochSecond)
    }

    override suspend fun patchActivityScreenAlwaysOn(noteId: Long, enabled: Boolean) = editorAction(noteId) {
        noteDao.patchActivityScreenAlwaysOn(noteId, enabled)
    }

    private suspend fun updateNote(note: Note, sync: Boolean, expectedStorage: Boolean? = null) {
        Log.d(tag, "updateNote: Updating note ID=${note.id}")
        val nodusStorage = nodus?.selectedForStorage() == true
        check(expectedStorage == null || expectedStorage == nodusStorage) { "nodus_storage_selection_changed" }
        capture(sync, expectedStorage=nodusStorage, scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=setOf(note.id))) { if(nodusStorage)noteDao.updateNodusPreservingText(note.toEntity()) else noteDao.update(note.toEntity()) }
        if (note.isLocalOnly.not() && backendProvider.isSyncing && sync) {
            processRemoteActions(note.id, Update(note))
        }
    }

    override suspend fun observeNodusNoteTarget(observed: Note): NodusNoteTarget =
        checkNotNull(nodus) { "nodus_storage_unavailable" }.observeNoteTarget(observed)

    override suspend fun setNodusNoteLocality(target: NodusNoteTarget, localOnly: Boolean) {
        check(localOnly || target.scope.validated) { "nodus_sync_scope_unavailable" }
        checkNotNull(nodus) { "nodus_storage_unavailable" }.mutateNoteTarget(target) {
            check(noteDao.patchNodusLocality(target.noteId,localOnly) == 1) { "editor_target_missing" }
        }
    }

    private suspend fun lifecycle(target: NodusNoteTarget, deleted: Boolean) {
        check(deleted || target.scope.roots.none { it.connectionId == target.scope.connectionId && it.purged }) { "nodus_note_purged" }
        check(target.scope.validated || (target.scope.connectionId == null && target.scope.roots.isEmpty())) { "nodus_sync_scope_unavailable" }
        checkNotNull(nodus) { "nodus_storage_unavailable" }.mutateNoteTarget(target) {
            check(noteDao.patchNodusLifecycle(target.noteId,deleted,if(deleted)Instant.now().epochSecond else null) == 1) { "editor_target_missing" }
            reminderDao.invalidateNoteAlarms(target.noteId)
        }
    }

    override suspend fun trashNodusNote(target: NodusNoteTarget) = lifecycle(target,true)
    override suspend fun restoreNodusNote(target: NodusNoteTarget) = lifecycle(target,false)

    override suspend fun observeNodusPurgeTarget(observed: Note): NodusPurgeTarget {
        val snapshot = observed.permanentDeleteSnapshot()
        check(snapshot.isDeleted) { "nodus_delete_target_changed" }
        return checkNotNull(nodus) { "nodus_storage_unavailable" }.observePurgeTarget(snapshot)
    }

    private suspend fun deleteCurrentNodusNote(target: NodusPurgeTarget, shared: Boolean = true) {
        val scope = target.identity.scope
        check(scope.validated || (scope.connectionId == null && scope.roots.isEmpty())) { "nodus_sync_scope_unavailable" }
        checkNotNull(nodus) { "nodus_storage_unavailable" }.mutatePurgeTarget(target, shared=shared) { current ->
            check(current.permanentDeleteSnapshot() == target.note) { "nodus_delete_target_changed" }
            reminderDao.retainAlarmCancellations(current.id)
            noteDao.delete(current.toEntity())
            // Keep applied alarm rows as the durable post-commit cancellation work for reconcile().
            // Root mappings, frozen requests, captures and attachment/draft bytes are not cleared.
        }
    }

    override suspend fun purgeNodusNote(target: NodusPurgeTarget) {
        check(target.note.isDeleted && target.identity.deleted) { "nodus_delete_target_changed" }
        deleteCurrentNodusNote(target)
    }

    override suspend fun deleteAutomaticNotes(vararg notes: Note) {
        if (nodus?.selectedForStorage() != true) return deleteNotes(*notes,expectedStorage=false)
        nodus.mutate(expectedStorage=true, scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=notes.map { it.id }.toSet())) {
            for (candidate in notes) {
                val current = noteDao.getById(candidate.id).first() ?: continue
                if (current.isDeleted && current.creationDate == candidate.creationDate && current.isLocalOnly == candidate.isLocalOnly &&
                    current.deletionDate == candidate.deletionDate && nodus.cleanupEligible(current.id)) noteDao.delete(current.toEntity())
            }
        }
    }

    override suspend fun moveNotesToBin(vararg notes: Note, sync: Boolean, expectedStorage: Boolean?) {
        Log.d(tag, "moveNotesToBin: Moving ${notes.size} notes to bin")
        val entities = notes.map { it.toEntity().copy(isDeleted = true, deletionDate = Instant.now().epochSecond) }
            .toTypedArray<NoteEntity>()

        val nodusStorage = nodus?.selectedForStorage() == true
        check(expectedStorage == null || expectedStorage == nodusStorage) { "nodus_storage_selection_changed" }
        capture(sync, expectedStorage=nodusStorage, scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=notes.map { it.id }.toSet())) {
            if(nodusStorage)noteDao.updateNodusPreservingText(*entities) else noteDao.update(*entities)
            reminderDao.deleteIfNoteIdIn(notes.map { it.id })
            cleanMappingsForLocalNotes(*notes)
        }
        notes.filterNot { it.isLocalOnly }.forEach {
            if (sync) processRemoteActions(it.id, Delete(it))
        }
    }

    override suspend fun restoreNotes(vararg notes: Note, expectedStorage: Boolean?) {
        Log.d(tag, "restoreNotes: Restoring ${notes.size} notes from bin")
        val array = notes
            .map { it.toEntity().copy(isDeleted = false, deletionDate = null) }
            .toTypedArray()
        val nodusStorage = nodus?.selectedForStorage() == true
        check(expectedStorage == null || expectedStorage == nodusStorage) { "nodus_storage_selection_changed" }
        capture(expectedStorage=nodusStorage, scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=notes.map { it.id }.toSet())) {
            if(nodusStorage)noteDao.updateNodusPreservingText(*array) else noteDao.update(*array)
            cleanMappingsForLocalNotes(*notes)
        }
        if (backendProvider.isSyncing) {
            backendProvider.syncProvider.value?.let { syncProvider ->
                syncingScope.launch {
                    val syncableNotes = notes.filterNot { it.isLocalOnly }
                    Log.d(tag, "restoreNotes: Re-syncing ${syncableNotes.size} restored notes to ${syncProvider.type}")
                    try {
                        syncableNotes
                            .associateWith { syncProvider.createNote(it) }
                            .forEach { (n, syncNote) ->
                                idMappingDao.insert(syncNote.getMapping(n.id, syncProvider.type))
                                noteDao.updateLastModified(n.id, syncNote.lastModified)
                            }
                    } catch (e: Exception) {
                        Log.e(tag, "restoreNotes: Error re-syncing restored notes", e)
                    }
                }
            }
        }
    }

    override suspend fun deleteNotes(vararg notes: Note, sync: Boolean, expectedStorage: Boolean?) {
        Log.d(tag, "deleteNotes: Permanently deleting ${notes.size} notes")
        val selected = nodus?.selectedForStorage() == true
        check(expectedStorage == null || expectedStorage == selected) { "nodus_storage_selection_changed" }
        if (selected) {
            for (observed in notes) {
                val snapshot = observed.permanentDeleteSnapshot()
                val target = checkNotNull(nodus).observePurgeTarget(snapshot)
                deleteCurrentNodusNote(target, shared=sync)
            }
        } else {
            val array = notes.map { it.toEntity() }.toTypedArray()
            if (nodus != null) nodus.mutateDestructive(expectedStorage=false,shared=sync,scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=notes.map { it.id }.toSet())) {
                notes.forEach { reminderDao.retainAlarmCancellations(it.id) }
                noteDao.delete(*array)
            } else capture(sync,expectedStorage=false) { noteDao.delete(*array) }
        }
        if (sync) notes.filterNot { it.isLocalOnly }.forEach {
            processRemoteActions(it.id, Delete(it))
        }
    }

    override suspend fun discardEmptyNotes(): Boolean {
        val notes = noteDao.getAllBlankTitleNotes().first().filter { it.isEmpty() && (nodus?.cleanupEligible(it.id) != false) }.toTypedArray()
        Log.d(tag, "discardEmptyNotes: Found ${notes.size} empty notes to discard")
        if (nodus?.selectedForStorage() == true) {
            var removed = false
            nodus.mutate(expectedStorage=true, scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=notes.map { it.id }.toSet())) {
                for (candidate in notes) {
                    val current = noteDao.getById(candidate.id).first() ?: continue
                    if (current.isEmpty() && nodus.cleanupEligible(current.id)) { noteDao.delete(current.toEntity()); removed=true }
                }
            }
            return removed
        }
        deleteNotes(*notes,expectedStorage=false)
        return notes.isNotEmpty()
    }

    override suspend fun permanentlyDeleteNotesInBin() {
        val notes = noteDao.getDeleted(defaultOf()).first().toTypedArray()
        if (nodus?.selectedForStorage() == true) {
            notes.forEach { purgeNodusNote(observeNodusPurgeTarget(it)) }
            return
        }
        val deletion: suspend () -> Unit = {
            if (nodus != null) notes.forEach { reminderDao.retainAlarmCancellations(it.id) }
            idMappingDao.deleteByLocalId(*notes.map { it.id }.toLongArray())
            noteDao.delete(*notes.map { it.toEntity() }.toTypedArray())
        }
        if (nodus != null) nodus.mutateDestructive(expectedStorage=false,scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=notes.map { it.id }.toSet()),block=deletion)
        else capture(expectedStorage=false,block=deletion)
    }

    override fun getById(noteId: Long): Flow<Note?> {
        return noteDao.getById(noteId)
    }

    override fun getDeleted(sortMethod: SortMethod): Flow<List<Note>> {
        return noteDao.getDeleted(sortMethod)
    }

    override fun getArchived(sortMethod: SortMethod): Flow<List<Note>> {
        return noteDao.getArchived(sortMethod)
    }

    override fun getNonDeleted(sortMethod: SortMethod): Flow<List<Note>> {
        return noteDao.getNonDeleted(sortMethod)
    }

    override fun getNonDeletedOrArchived(sortMethod: SortMethod): Flow<List<Note>> {
        return noteDao.getNonDeletedOrArchived(sortMethod)
    }

    override fun getAll(sortMethod: SortMethod): Flow<List<Note>> {
        return noteDao.getAll(sortMethod)
    }

    override fun getByNotebook(notebookId: Long, sortMethod: SortMethod): Flow<List<Note>> {
        return noteDao.getByNotebook(notebookId, sortMethod)
    }

    override fun getNonRemoteNotes(provider: CloudService, sortMethod: SortMethod): Flow<List<Note>> {
        return noteDao.getNonRemoteNotes(sortMethod, provider)
    }

    override fun getNotesWithoutNotebook(sortMethod: SortMethod): Flow<List<Note>> {
        return noteDao.getNotesWithoutNotebook(sortMethod)
    }

    override suspend fun getNotesByCloudService(provider: CloudService): Map<IdMapping, Note?> {
        val allNotes = getAll().first().associateBy { it.id }
        val mappings = idMappingDao.getAllByCloudService(provider)
        Log.d(tag, "getNotesByCloudService: Found ${mappings.size} mappings for $provider")
        return mappings.associateWith { allNotes[it.localNoteId] }
    }

    override suspend fun deleteIdMappingsForCloudService(cloudService: CloudService) =
        idMappingDao.deleteAllMappingsFor(cloudService)
}
