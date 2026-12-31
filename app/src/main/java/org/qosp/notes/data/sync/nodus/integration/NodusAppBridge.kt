package org.qosp.notes.data.sync.nodus.integration

import androidx.room.withTransaction
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import me.msoul.datastore.defaultOf
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.*
import org.qosp.notes.data.repo.NodusLocalRoot
import org.qosp.notes.data.repo.NodusLocalScope
import org.qosp.notes.data.repo.NodusNoteTarget
import org.qosp.notes.data.repo.NodusPurgeTarget
import org.qosp.notes.data.repo.permanentDeleteSnapshot
import org.qosp.notes.data.sync.nodus.NodusConfiguration
import org.qosp.notes.data.sync.nodus.engine.newNodusId
import org.qosp.notes.data.sync.nodus.storage.*

/** Explicit scope for local mutations; avoids full-DB reads for known single/multi-entity edits. */
sealed class NodusMutationScope {
    data object Full : NodusMutationScope()
    data class Entities(
        val noteIds: Set<Long> = emptySet(),
        val tagIds: Set<Long> = emptySet(),
        val notebookIds: Set<Long> = emptySet(),
        val expandTagNotes: Boolean = false,
        val expandNotebookNotes: Boolean = false,
        val reminderId: Long? = null,
    ) : NodusMutationScope()
    data object CreatedNote : NodusMutationScope()
    data object CreatedTag : NodusMutationScope()
    data object CreatedNotebook : NodusMutationScope()
}

/** Explicit configuration-bound activation; selecting a provider alone never activates. */
class NodusAppBridge internal constructor(
    private val db: AppDatabase,
    private val selected: suspend () -> Boolean = { true },
    private val onCaptureRecorded: () -> Unit = {},
    private val configuration: () -> NodusConfiguration?,
) {
    // Shared with the controller's existing credential/provider lifecycle operations, not a command queue.
    internal val lifecycle = Mutex()
    @Volatile private var purgeScopeRevision = 0L
    internal fun invalidatePurgeScope() { purgeScopeRevision = Math.addExact(purgeScopeRevision,1L) }
    private val confirmationRevisions = java.util.WeakHashMap<NodusPurgeTarget,Long>()
    private val confirmationLock = Any()
    internal suspend fun selectedForStorage(): Boolean = selected()
    internal suspend fun active(): NodusIntegrationState? {
        if (!selected()) return null
        val state = db.nodusDao.integration() ?: return null
        val id = state.activeConnectionId ?: return null
        val config = runCatching { configuration() }.getOrNull() ?: return null
        val connection = db.nodusDao.connection(id) ?: return null
        return state.takeIf { it.installationDeviceId == config.deviceId && it.credentialEpoch == config.credentialEpoch &&
            connection.realmId!=null && it.origin == config.origin.toString() && connection.deviceId == config.deviceId && connection.credentialEpoch == config.credentialEpoch && connection.origin == it.origin }
    }
    internal suspend fun activate(connectionId: String) = db.withTransaction {
        require(selected())
        val config = requireNotNull(configuration())
        val connection = requireNotNull(db.nodusDao.connection(connectionId))
        require(connection.realmId!=null)
        require(connection.deviceId == config.deviceId && connection.credentialEpoch == config.credentialEpoch && connection.origin == config.origin.toString())
        val previous=db.nodusDao.integration()
        if (previous?.activeConnectionId==connectionId && previous.installationDeviceId==config.deviceId && previous.credentialEpoch==config.credentialEpoch && previous.origin==config.origin.toString()) return@withTransaction
        var generation=previous?.generation ?: 0
        connection.inactiveGraph?.let { checkpoint ->
            require(connection.checkpointDeviceId==config.deviceId && connection.checkpointEpoch!=null)
            val before=localJson.decodeFromString<LocalGraph>(checkpoint)
            require(before.version == 2) { "legacy_capture_scope_unknown" }
            normalizeKeys(before)
            val after=graph(connectionId)
            detachPrivateMappings(after)
            val removed=connection.checkpointRemovedReminders ?: "[]"
            if(before!=after || removed!="[]") {
                generation++
                db.nodusDao.addCapture(NodusLocalCapture(connectionId=connectionId,deviceId=config.deviceId,credentialEpoch=config.credentialEpoch,generation=generation,
                    beforeBody=checkpoint,afterBody=localJson.encodeToString(after),removedReminders=removed))
            }
            db.nodusDao.checkpoint(connectionId,null,null,null,null)
        }
        db.nodusDao.putIntegration(NodusIntegrationState(activeConnectionId=connectionId, configuredConnectionId=connectionId, installationDeviceId=config.deviceId, credentialEpoch=config.credentialEpoch, origin=config.origin.toString(), generation=generation))
    }
    internal suspend fun seedFreshConnection() = db.withTransaction {
        val state=requireNotNull(active())
        val connectionId=requireNotNull(state.activeConnectionId)
        require(!db.nodusDao.hasCaptures(connectionId) && !db.nodusDao.hasMappings(connectionId))
        val seeded=graph().notes.map{note->note.copy(taskList=note.taskList.map { it.copy(localKey=newNodusId()) },attachments=note.attachments.map { it.copy(localKey=newNodusId()) }).toEntity()}
        db.noteDao.updateNodusPreservingText(*seeded.toTypedArray())
        reserveLifetimes(LocalGraph(emptyList(),emptyList(),emptyList(),version=2),configuration(),all=true)
        db.nodusDao.addCapture(NodusLocalCapture(connectionId=connectionId,deviceId=requireNotNull(state.installationDeviceId),credentialEpoch=requireNotNull(state.credentialEpoch),generation=state.generation+1,
            beforeBody=localJson.encodeToString(LocalGraph(emptyList(),emptyList(),emptyList(),version=2)),afterBody=localJson.encodeToString(graph(connectionId)),removedReminders="[]"))
        db.nodusDao.putIntegration(state.copy(generation=state.generation+1))
    }

    internal suspend fun deactivate() = db.withTransaction {
        val state=db.nodusDao.integration() ?: return@withTransaction
        val id=state.activeConnectionId ?: return@withTransaction
        val connection=requireNotNull(db.nodusDao.connection(id))
        db.nodusDao.checkpoint(id,localJson.encodeToString(graph()),connection.deviceId,connection.credentialEpoch,"[]")
        db.nodusDao.putIntegration(state.copy(activeConnectionId=null))
    }
    private suspend fun localTarget(note: Note, config: NodusConfiguration?): NodusNoteTarget {
        val state = db.nodusDao.integration()
        val id = state?.configuredConnectionId ?: state?.activeConnectionId
        val connection = id?.let { db.nodusDao.connection(it) }
        val validated = state != null && connection != null && connection.realmId != null && config != null &&
            connection.origin == config.origin.toString() && connection.deviceId == config.deviceId && connection.credentialEpoch == config.credentialEpoch &&
            state.installationDeviceId == config.deviceId && state.credentialEpoch == config.credentialEpoch && state.origin == config.origin.toString()
        val roots = db.nodusDao.noteMappings(note.id).map { NodusLocalRoot(it.connectionId,it.mappingId,it.wireId,db.nodusDao.snapshot(it.connectionId,NodusResourceType.NOTE,it.wireId)?.tombstone==true) }.sortedWith(compareBy({it.connectionId},{it.mappingId}))
        return NodusNoteTarget(note.id,note.creationDate,note.isLocalOnly,note.isDeleted,
            NodusLocalScope(id,connection?.origin,connection?.realmId,connection?.deviceId,connection?.credentialEpoch,
                config?.origin?.toString(),config?.deviceId,config?.credentialEpoch,state?.origin,state?.installationDeviceId,state?.credentialEpoch,validated,state?.activeConnectionId,roots))
    }

    private suspend fun readNoteTarget(observed: Note, config: NodusConfiguration?, exact: Boolean): NodusNoteTarget {
        val current = checkNotNull(db.noteDao.getById(observed.id).first()) { "editor_target_missing" }
        check(current.creationDate == observed.creationDate && current.isLocalOnly == observed.isLocalOnly && current.isDeleted == observed.isDeleted) { "nodus_note_scope_changed" }
        check(!exact || current.permanentDeleteSnapshot() == observed.permanentDeleteSnapshot()) { "nodus_delete_target_changed" }
        return localTarget(current,config)
    }

    suspend fun observeNoteTarget(observed: Note, exact: Boolean = false): NodusNoteTarget {
        check(selected()) { "nodus_storage_selection_changed" }
        val config = configuration() // Resolve protected configuration outside Room.
        return db.withTransaction { readNoteTarget(observed,config,exact) }
    }

    private suspend fun canonicalRevisions(target: NodusNoteTarget) = target.scope.roots.associate {
        (it.connectionId to it.mappingId) to db.nodusDao.snapshot(it.connectionId,NodusResourceType.NOTE,it.wireId)?.revision
    }

    suspend fun observePurgeTarget(observed: Note): NodusPurgeTarget {
        check(selected()) { "nodus_storage_selection_changed" }
        val config = configuration()
        return db.withTransaction {
            val identity = readNoteTarget(observed,config,true)
            val target = NodusPurgeTarget(identity,observed.permanentDeleteSnapshot(),this,0L,purgeScopeRevision,canonicalRevisions(identity))
            synchronized(confirmationLock) { confirmationRevisions[target] = 0L }
            target
        }
    }

    private suspend fun <T> mutateTarget(target: NodusNoteTarget, shared: Boolean, config: NodusConfiguration?, block: suspend (Note) -> T): T =
        mutate(shared=shared, expectedStorage=true, scope=NodusMutationScope.Entities(noteIds=setOf(target.noteId))) {
            val current = checkNotNull(db.noteDao.getById(target.noteId).first()) { "editor_target_missing" }
            check(localTarget(current,config) == target) { "nodus_note_scope_changed" }
            db.noteDao.checkNodusTextStorage()
            block(current)
        }

    suspend fun <T> mutateNoteTarget(target: NodusNoteTarget, shared: Boolean = true, block: suspend (Note) -> T): T =
        mutateTarget(target,shared,configuration(),block)

    /** Preflight may suspend; authority is re-read under the shared lifecycle guard, outside Room. */
    internal suspend fun <T> mutateDestructive(expectedStorage: Boolean, shared: Boolean = true, scope: NodusMutationScope = NodusMutationScope.Full, block: suspend () -> T): T {
        check(selected() == expectedStorage) { "nodus_storage_selection_changed" }
        return lifecycle.withLock { mutate(shared=shared,expectedStorage=expectedStorage,scope=scope,block=block) }
    }

    suspend fun <T> mutatePurgeTarget(target: NodusPurgeTarget, shared: Boolean = true, block: suspend (Note) -> T): T {
        check(selected()) { "nodus_storage_selection_changed" }
        return lifecycle.withLock {
            val config = configuration()
            mutateTarget(target.identity,shared,config) { current ->
                check(target.owner === this && target.scopeRevision == purgeScopeRevision && synchronized(confirmationLock) { confirmationRevisions[target] } == target.mutationRevision &&
                    canonicalRevisions(target.identity) == target.canonicalRevisions) { "nodus_delete_target_changed" }
                block(current)
            }
        }
    }

    /** Only memory-resident confirmations are tracked; a new Bridge/process cannot inherit their consent.
     * Compare per note, even when paused/private/device-only. A later SQL rollback may invalidate consent
     * conservatively; it never makes an old confirmation current again. No wall-clock or wire identity. */
    private suspend fun <T> trackConfirmationMutations(block: suspend () -> T): T {
        val targets = synchronized(confirmationLock) { confirmationRevisions.keys.toList() }
        val ids = targets.map { it.identity.noteId }.distinct()
        val before = ids.associateWith { db.noteDao.getById(it).first()?.permanentDeleteSnapshot() }
        val result = block()
        val after = ids.associateWith { db.noteDao.getById(it).first()?.permanentDeleteSnapshot() }
        synchronized(confirmationLock) {
            for (target in targets) if (before[target.identity.noteId] != after[target.identity.noteId]) {
                if (after[target.identity.noteId] == null) confirmationRevisions.remove(target)
                else confirmationRevisions[target]?.let { confirmationRevisions[target] = Math.addExact(it,1L) }
            }
        }
        return result
    }

    private suspend fun normalizeKeys(before:LocalGraph, nodusStorage:Boolean = true) {
        val beforeNotes = before.notes.associateBy { it.id }
        normalizeNotes(beforeNotes, db.noteDao.getAll(defaultOf()).first().sortedBy { it.id }, nodusStorage)
    }
    private suspend fun normalizeNotes(beforeNotes: Map<Long, Note>, currentNotes: List<Note>, nodusStorage: Boolean = true): List<Note> =
        currentNotes.map { note ->
            val previous = beforeNotes[note.id]
            val seen = mutableSetOf<String>()
            val normalized = note.attachments.map { ref ->
                val old = previous?.attachments?.firstOrNull { it.localKey == ref.localKey }
                if (ref.localKey == null || old == null || old.path != ref.path || !seen.add(ref.localKey)) ref.copy(localKey = newNodusId()) else ref
            }
            val tasks = normalizeTasks(previous, note)
            if (normalized != note.attachments || tasks != note.taskList) {
                val updated = note.copy(attachments = normalized, taskList = tasks)
                val entity = updated.toEntity()
                if (nodusStorage) db.noteDao.updateNodusPreservingText(entity) else db.noteDao.update(entity)
                updated
            } else note
        }
    private fun normalizeTasks(previous:Note?,note:Note):List<NoteTask> {
        val seen=mutableSetOf<String>()
        return note.taskList.map { task ->
            val old=previous?.taskList?.firstOrNull { it.id==task.id }
            val key=if(old!=null && (task.localKey==null || task.localKey==old.localKey)) old.localKey else null
            task.copy(localKey=key?.takeIf { seen.add(it) } ?: newNodusId())
        }
    }
    private suspend fun detachPrivateMappings(graph:LocalGraph) {
        for(note in graph.notes.filter { it.isLocalOnly }) for(mapping in db.nodusDao.noteMappings(note.id))
            db.nodusDao.releaseLocalRow(mapping.connectionId,mapping.mappingId,note.id)
    }
    private suspend fun recordInactiveRemovals(removed:Set<Long>) {
        if(removed.isEmpty()) return
        for(connection in db.nodusDao.connections().filter { it.inactiveGraph!=null }) {
            val old=localJson.decodeFromString<List<Long>>(connection.checkpointRemovedReminders ?: "[]")
            db.nodusDao.checkpoint(connection.connectionId,connection.inactiveGraph,connection.checkpointDeviceId,connection.checkpointEpoch,localJson.encodeToString((old+removed).distinct()))
        }
    }
    private suspend fun activeNoteRoots(connectionId: String?): Map<Long, NodusMapping> =
        if (connectionId == null) emptyMap() else db.nodusDao.activeNoteRootMappings(connectionId).associateBy { requireNotNull(it.localRowId) }
    private fun lifetimeFor(note: Note, root: NodusMapping?): LocalNoteLifetime {
        val activeRoot = if (note.isLocalOnly) null else root
        return LocalNoteLifetime(note.id, activeRoot?.mappingId, activeRoot?.wireId, activeRoot?.localKey, activeRoot?.localKey?.takeIf { it.startsWith("enrollment:") })
    }
    private suspend fun graph(connectionId: String? = null): LocalGraph {
        val state = db.nodusDao.integration()
        val id = connectionId ?: state?.configuredConnectionId ?: state?.activeConnectionId
        val notes = db.noteDao.getAll(defaultOf()).first().sortedBy { it.id }
        val roots = activeNoteRoots(id)
        val lifetimes = notes.map { note -> lifetimeFor(note, roots[note.id]) }
        return LocalGraph(notes,db.tagDao.getAll().first().sortedBy { it.id },db.notebookDao.getAll().first().sortedBy { it.id },version=2,lifetimes=lifetimes)
    }

    /** Reserve identity only for an explicit birth/enrollment, never from absence alone. */
    private suspend fun reserveLifetimes(before: LocalGraph, config: NodusConfiguration?, all: Boolean = false) {
        reserveLifetimesFor(before.notes.associateBy { it.id }, db.noteDao.getAll(defaultOf()).first(), config, all)
    }

    private suspend fun reserveLifetimesFor(
        beforeNotes: Map<Long, Note>,
        afterNotes: List<Note>,
        config: NodusConfiguration?,
        all: Boolean = false,
        roots: MutableMap<Long, NodusMapping>? = null
    ) {
        val state = db.nodusDao.integration() ?: return
        val id = state.configuredConnectionId ?: state.activeConnectionId ?: return
        val connection = db.nodusDao.connection(id) ?: return
        if (config == null || connection.realmId == null || connection.origin != config.origin.toString() ||
            connection.deviceId != config.deviceId || connection.credentialEpoch != config.credentialEpoch ||
            state.installationDeviceId != config.deviceId || state.credentialEpoch != config.credentialEpoch || state.origin != config.origin.toString()) return
        for (note in afterNotes) {
            if (note.isLocalOnly) continue
            val old = beforeNotes[note.id]
            if ((all || old == null || old.isLocalOnly) && db.nodusDao.mappingByLocalRow(id,NodusResourceType.NOTE,note.id) == null) {
                val reserved = NodusMapping(id,newNodusId(),NodusResourceType.NOTE,"",newNodusId(),"enrollment:${newNodusId()}",note.id)
                db.nodusDao.addMappings(id,listOf(reserved))
                roots?.put(note.id, reserved)
            }
        }
    }

    private suspend fun scopedNotes(ids: Collection<Long>): List<Note> =
        ids.distinct().sorted().mapNotNull { db.noteDao.getById(it).first() }
    private suspend fun scopedRoots(connectionId: String, ids: Collection<Long>): MutableMap<Long, NodusMapping> =
        ids.distinct().mapNotNull { id ->
            db.nodusDao.mappingByLocalRow(connectionId, NodusResourceType.NOTE, id)?.takeUnless { it.localRowDetached }?.let { id to it }
        }.toMap(mutableMapOf())

    /** Only local SQL and serialization. No file access, compilation or network in this block.
     * Optional readAfterMutation observes the existing normalized result inside this same transaction;
     * it must only read. No result is returned to the caller unless the transaction commits. */
    suspend fun <T> mutate(shared: Boolean = true, userReminderRemoval: Boolean = false, expectedStorage: Boolean? = null,
        readAfterMutation: (suspend () -> Unit)? = null, scope: NodusMutationScope = NodusMutationScope.Full, block: suspend () -> T): T {
        // Resolve encrypted configuration before acquiring Room's write transaction.
        val nodusStorage = selected() // Explicit provider decision before acquiring SQL; paused Nodus is still selected.
        // A caller's writer choice is an assertion, never capture authorization.
        check(expectedStorage == null || expectedStorage == nodusStorage) { "nodus_storage_selection_changed" }
        val authorized = if (shared && nodusStorage) active() else null
        val enrollmentConfiguration = if (shared && nodusStorage) runCatching { configuration() }.getOrNull() else null
        var recordedCapture = false
        val value = db.withTransaction {
            val current = db.nodusDao.integration()
            if (authorized == null || current == null || current.activeConnectionId != authorized.activeConnectionId ||
                current.installationDeviceId != authorized.installationDeviceId || current.credentialEpoch != authorized.credentialEpoch || current.origin != authorized.origin) {
                if(!shared) {
                    val result=trackConfirmationMutations(block)
                    readAfterMutation?.invoke()
                    return@withTransaction result
                }
                when (scope) {
                    NodusMutationScope.Full -> {
                        val previousNotes=db.noteDao.getAll(defaultOf()).first().associateBy { it.id }
                        val before=if(userReminderRemoval) db.reminderDao.getAll().first().map { it.id }.toSet() else emptySet()
                        val result=trackConfirmationMutations(block)
                        val afterNotes=normalizeNotes(previousNotes, db.noteDao.getAll(defaultOf()).first().sortedBy { it.id }, nodusStorage)
                        if(nodusStorage) reserveLifetimesFor(previousNotes, afterNotes, enrollmentConfiguration)
                        for(note in afterNotes) if(note.isLocalOnly) for(mapping in db.nodusDao.noteMappings(note.id))
                            db.nodusDao.releaseLocalRow(mapping.connectionId,mapping.mappingId,note.id)
                        if(userReminderRemoval) recordInactiveRemovals(before-db.reminderDao.getAll().first().map { it.id }.toSet())
                        readAfterMutation?.invoke()
                        return@withTransaction result
                    }
                    is NodusMutationScope.Entities -> {
                        val targetNoteIds = scope.noteIds.toMutableSet()
                        scope.reminderId?.let { remId -> db.reminderDao.getById(remId).first()?.noteId?.let { targetNoteIds += it } }
                        if (scope.expandTagNotes && scope.tagIds.isNotEmpty()) targetNoteIds += db.nodusDao.noteIdsForTags(scope.tagIds.toList())
                        if (scope.expandNotebookNotes && scope.notebookIds.isNotEmpty()) targetNoteIds += db.nodusDao.noteIdsForNotebooks(scope.notebookIds.toList())
                        val previousNotes = if (targetNoteIds.isEmpty()) emptyMap() else scopedNotes(targetNoteIds).associateBy { it.id }
                        val before = if (userReminderRemoval) previousNotes.values.flatMap { it.reminders }.map { it.id }.toSet() else emptySet()
                        val result = trackConfirmationMutations(block)
                        val afterNotes = if (targetNoteIds.isEmpty()) emptyList() else normalizeNotes(previousNotes, scopedNotes(targetNoteIds), nodusStorage)
                        if (nodusStorage && afterNotes.isNotEmpty()) reserveLifetimesFor(previousNotes, afterNotes, enrollmentConfiguration)
                        for (note in afterNotes) if (note.isLocalOnly) for (mapping in db.nodusDao.noteMappings(note.id))
                            db.nodusDao.releaseLocalRow(mapping.connectionId, mapping.mappingId, note.id)
                        if (userReminderRemoval) recordInactiveRemovals(before - afterNotes.flatMap { it.reminders }.map { it.id }.toSet())
                        readAfterMutation?.invoke()
                        return@withTransaction result
                    }
                    NodusMutationScope.CreatedNote -> {
                        val result = trackConfirmationMutations(block)
                        val createdId = (result as? Long)?.takeIf { it > 0 }
                        val afterNotes = if (createdId == null) emptyList() else normalizeNotes(emptyMap(), scopedNotes(listOf(createdId)), nodusStorage)
                        if (nodusStorage && afterNotes.isNotEmpty()) reserveLifetimesFor(emptyMap(), afterNotes, enrollmentConfiguration)
                        for (note in afterNotes) if (note.isLocalOnly) for (mapping in db.nodusDao.noteMappings(note.id))
                            db.nodusDao.releaseLocalRow(mapping.connectionId, mapping.mappingId, note.id)
                        readAfterMutation?.invoke()
                        return@withTransaction result
                    }
                    NodusMutationScope.CreatedTag, NodusMutationScope.CreatedNotebook -> {
                        val result = trackConfirmationMutations(block)
                        readAfterMutation?.invoke()
                        return@withTransaction result
                    }
                }
            }
            val connectionId = requireNotNull(authorized.activeConnectionId)
            val beforeNotes: List<Note>
            val beforeNotesById: Map<Long, Note>
            val beforeTagsById: MutableMap<Long, Tag>
            val beforeNotebooksById: MutableMap<Long, Notebook>
            val beforeRoots: Map<Long, NodusMapping>
            val targetNoteIds: Set<Long>
            val targetTagIds: Set<Long>
            val targetNotebookIds: Set<Long>

            when (scope) {
                NodusMutationScope.Full -> {
                    beforeNotes = db.noteDao.getAll(defaultOf()).first().sortedBy { it.id }
                    beforeNotesById = beforeNotes.associateBy { it.id }
                    beforeTagsById = db.tagDao.getAll().first().associateByTo(mutableMapOf()) { it.id }
                    beforeNotebooksById = db.notebookDao.getAll().first().associateByTo(mutableMapOf()) { it.id }
                    beforeRoots = activeNoteRoots(connectionId)
                    targetNoteIds = emptySet()
                    targetTagIds = emptySet()
                    targetNotebookIds = emptySet()
                }
                is NodusMutationScope.Entities -> {
                    val resolvedNoteIds = scope.noteIds.toMutableSet()
                    scope.reminderId?.let { remId -> db.reminderDao.getById(remId).first()?.noteId?.let { resolvedNoteIds += it } }
                    if (scope.expandTagNotes && scope.tagIds.isNotEmpty()) resolvedNoteIds += db.nodusDao.noteIdsForTags(scope.tagIds.toList())
                    if (scope.expandNotebookNotes && scope.notebookIds.isNotEmpty()) resolvedNoteIds += db.nodusDao.noteIdsForNotebooks(scope.notebookIds.toList())
                    targetNoteIds = resolvedNoteIds
                    targetTagIds = scope.tagIds
                    targetNotebookIds = scope.notebookIds
                    beforeNotes = if (targetNoteIds.isEmpty()) emptyList() else scopedNotes(targetNoteIds)
                    beforeNotesById = beforeNotes.associateBy { it.id }
                    beforeTagsById = targetTagIds.mapNotNull { db.tagDao.getById(it).first() }.associateByTo(mutableMapOf()) { it.id }
                    beforeNotebooksById = targetNotebookIds.mapNotNull { db.notebookDao.getById(it).first() }.associateByTo(mutableMapOf()) { it.id }
                    beforeRoots = if (beforeNotesById.isEmpty()) emptyMap() else scopedRoots(connectionId, beforeNotesById.keys)
                }
                NodusMutationScope.CreatedNote, NodusMutationScope.CreatedTag, NodusMutationScope.CreatedNotebook -> {
                    beforeNotes = emptyList()
                    beforeNotesById = emptyMap()
                    beforeTagsById = mutableMapOf()
                    beforeNotebooksById = mutableMapOf()
                    beforeRoots = emptyMap()
                    targetNoteIds = emptySet()
                    targetTagIds = emptySet()
                    targetNotebookIds = emptySet()
                }
            }
            val beforeLifetimesById = beforeNotes.associate { note -> note.id to lifetimeFor(note, beforeRoots[note.id]) }

            val result = trackConfirmationMutations(block)

            val rawAfterNotes: List<Note>
            val afterTagsById: MutableMap<Long, Tag>
            val afterNotebooksById: MutableMap<Long, Notebook>
            when (scope) {
                NodusMutationScope.Full -> {
                    rawAfterNotes = db.noteDao.getAll(defaultOf()).first().sortedBy { it.id }
                    afterTagsById = db.tagDao.getAll().first().associateByTo(mutableMapOf()) { it.id }
                    afterNotebooksById = db.notebookDao.getAll().first().associateByTo(mutableMapOf()) { it.id }
                }
                is NodusMutationScope.Entities -> {
                    rawAfterNotes = if (targetNoteIds.isEmpty()) emptyList() else scopedNotes(targetNoteIds)
                    afterTagsById = targetTagIds.mapNotNull { db.tagDao.getById(it).first() }.associateByTo(mutableMapOf()) { it.id }
                    afterNotebooksById = targetNotebookIds.mapNotNull { db.notebookDao.getById(it).first() }.associateByTo(mutableMapOf()) { it.id }
                }
                NodusMutationScope.CreatedNote -> {
                    val createdId = (result as? Long)?.takeIf { it > 0 }
                    rawAfterNotes = if (createdId == null) emptyList() else scopedNotes(listOf(createdId))
                    afterTagsById = mutableMapOf()
                    afterNotebooksById = mutableMapOf()
                }
                NodusMutationScope.CreatedTag -> {
                    val createdId = (result as? Long)?.takeIf { it > 0 }
                    rawAfterNotes = emptyList()
                    afterTagsById = listOfNotNull(createdId?.let { db.tagDao.getById(it).first() }).associateByTo(mutableMapOf()) { it.id }
                    afterNotebooksById = mutableMapOf()
                }
                NodusMutationScope.CreatedNotebook -> {
                    val createdId = (result as? Long)?.takeIf { it > 0 }
                    rawAfterNotes = emptyList()
                    afterTagsById = mutableMapOf()
                    afterNotebooksById = listOfNotNull(createdId?.let { db.notebookDao.getById(it).first() }).associateByTo(mutableMapOf()) { it.id }
                }
            }

            val afterNotes = rawAfterNotes.map { note ->
                val previous = beforeNotesById[note.id]
                if (previous?.copy(isCompactPreview=note.isCompactPreview,screenAlwaysOn=note.screenAlwaysOn) == note) note
                else {
                    val allowed = previous?.attachments?.mapNotNull { it.localKey }?.toSet() ?: emptySet()
                    val seen = mutableSetOf<String>()
                    val attachments = note.attachments.map { ref ->
                        if (ref.localKey == null || ref.localKey !in allowed || previous?.attachments?.firstOrNull { it.localKey==ref.localKey }?.path != ref.path || !seen.add(ref.localKey)) ref.copy(localKey=newNodusId()) else ref
                    }
                    val tasks=normalizeTasks(previous,note)
                    if (attachments != note.attachments || tasks!=note.taskList) {
                        note.copy(attachments=attachments,taskList=tasks).also { db.noteDao.updateNodusPreservingText(it.toEntity()) }
                    } else note
                }
            }
            val afterNotesById = afterNotes.associateBy { it.id }

            val afterRoots = when (scope) {
                NodusMutationScope.Full -> activeNoteRoots(connectionId).toMutableMap()
                else -> if (afterNotesById.isEmpty()) mutableMapOf() else scopedRoots(connectionId, afterNotesById.keys)
            }
            reserveLifetimesFor(beforeNotesById, afterNotes, enrollmentConfiguration, roots = afterRoots)
            for (note in afterNotes) {
                if (note.isLocalOnly && (beforeNotesById[note.id] != note || afterRoots.containsKey(note.id))) {
                    for (mapping in db.nodusDao.noteMappings(note.id)) {
                        db.nodusDao.releaseLocalRow(mapping.connectionId, mapping.mappingId, note.id)
                    }
                    afterRoots.remove(note.id)
                }
            }
            val afterLifetimesById = afterNotes.associate { note -> note.id to lifetimeFor(note, afterRoots[note.id]) }

            fun sameShared(a: Note, b: Note): Boolean =
                a.copy(isCompactPreview = false, screenAlwaysOn = false) == b.copy(isCompactPreview = false, screenAlwaysOn = false)

            val changedNoteIds = (beforeNotesById.keys + afterNotesById.keys).filter { id ->
                val b = beforeNotesById[id]
                val a = afterNotesById[id]
                b == null || a == null || !sameShared(b, a) || beforeLifetimesById[id] != afterLifetimesById[id]
            }.sorted()
            val directlyChangedTagIds = (beforeTagsById.keys + afterTagsById.keys).filter { id -> beforeTagsById[id] != afterTagsById[id] }
            val directlyChangedNotebookIds = (beforeNotebooksById.keys + afterNotebooksById.keys).filter { id -> beforeNotebooksById[id] != afterNotebooksById[id] }

            if (changedNoteIds.isEmpty() && directlyChangedTagIds.isEmpty() && directlyChangedNotebookIds.isEmpty()) {
                readAfterMutation?.invoke()
                return@withTransaction result
            }

            if (scope != NodusMutationScope.Full) {
                for (noteId in changedNoteIds) {
                    val note = afterNotesById[noteId] ?: continue
                    for (tag in note.tags) {
                        if (tag.id !in targetTagIds) {
                            beforeTagsById.putIfAbsent(tag.id, tag)
                            afterTagsById.putIfAbsent(tag.id, tag)
                        }
                    }
                    val nbId = note.notebookId
                    if (nbId != null && nbId !in targetNotebookIds && !afterNotebooksById.containsKey(nbId)) {
                        db.notebookDao.getById(nbId).first()?.let { nb ->
                            beforeNotebooksById[nbId] = nb
                            afterNotebooksById[nbId] = nb
                        }
                    }
                }
            }

            val referencedTagIds = changedNoteIds.flatMap { id -> afterNotesById[id]?.tags.orEmpty().map { it.id } }
            val referencedNotebookIds = changedNoteIds.mapNotNull { id -> afterNotesById[id]?.notebookId }
            val includedTagIds = (directlyChangedTagIds + referencedTagIds).distinct().sorted()
            val includedNotebookIds = (directlyChangedNotebookIds + referencedNotebookIds).distinct().sorted()

            val deltaBeforeNotes = changedNoteIds.mapNotNull { beforeNotesById[it] }
            val deltaBefore = LocalGraph(
                notes = deltaBeforeNotes,
                tags = includedTagIds.mapNotNull { beforeTagsById[it] },
                notebooks = includedNotebookIds.mapNotNull { beforeNotebooksById[it] },
                version = 2,
                lifetimes = deltaBeforeNotes.map { requireNotNull(beforeLifetimesById[it.id]) }
            )
            val deltaAfterNotes = changedNoteIds.mapNotNull { afterNotesById[it] }
            val deltaAfter = LocalGraph(
                notes = deltaAfterNotes,
                tags = includedTagIds.mapNotNull { afterTagsById[it] },
                notebooks = includedNotebookIds.mapNotNull { afterNotebooksById[it] },
                version = 2,
                lifetimes = deltaAfterNotes.map { requireNotNull(afterLifetimesById[it.id]) }
            )

            val generation = current.generation + 1
            val removed = if (userReminderRemoval) deltaBefore.notes.flatMap { it.reminders }.map { it.id }.toSet() - deltaAfter.notes.flatMap { it.reminders }.map { it.id }.toSet() else emptySet()
            recordInactiveRemovals(removed)
            val latest = db.nodusDao.latestPendingCapture(connectionId)
            fun sameTaskShape(old: List<NoteTask>, new: List<NoteTask>): Boolean =
                old.size == new.size && old.zip(new).all { (a, b) -> a.id == b.id && a.localKey == b.localKey && a.isDone == b.isDone }
            fun editableTextOnly(a: LocalGraph, b: LocalGraph): Boolean =
                a.version == 2 && b.version == 2 && a.lifetimes == b.lifetimes && a.tags == b.tags && a.notebooks == b.notebooks &&
                a.notes.size == b.notes.size && a.notes.zip(b.notes).all { (old, new) ->
                    old.copy(title = new.title, content = new.content, taskList = new.taskList, modifiedDate = new.modifiedDate) == new &&
                        (old.taskList == new.taskList || sameTaskShape(old.taskList, new.taskList))
                }
            val coalesce = latest?.takeIf { it.state == "PENDING" && it.deviceId == authorized.installationDeviceId && it.credentialEpoch == authorized.credentialEpoch && !userReminderRemoval && editableTextOnly(deltaBefore,deltaAfter) && localJson.decodeFromString<LocalGraph>(it.afterBody)==deltaBefore }
            val capture = NodusLocalCapture(connectionId=connectionId, deviceId=requireNotNull(authorized.installationDeviceId), credentialEpoch=requireNotNull(authorized.credentialEpoch), generation=generation,
                beforeBody=coalesce?.beforeBody ?: localJson.encodeToString(deltaBefore), afterBody=localJson.encodeToString(deltaAfter),
                removedReminders=localJson.encodeToString((coalesce?.let { localJson.decodeFromString<List<Long>>(it.removedReminders) } ?: emptyList()) + removed))
            if (coalesce == null) db.nodusDao.addCapture(capture) else db.nodusDao.updateCapture(capture.copy(id=coalesce.id))
            db.nodusDao.putIntegration(current.copy(generation=generation))
            recordedCapture = true
            readAfterMutation?.invoke()
            result
        }
        if (recordedCapture) onCaptureRecorded()
        return value
    }

    suspend fun retainedAttachmentPaths(): Set<String> = buildSet {
        for(capture in db.nodusDao.allUncompiledCaptures()) {
            for(body in listOf(capture.beforeBody,capture.afterBody)) addAll(localJson.decodeFromString<LocalGraph>(body).notes.flatMap { it.attachments }.map { it.path })
        }
        addAll(db.nodusDao.allAttachmentTransfers().mapNotNull { it.sourceUri })
        for(connection in db.nodusDao.connections()) connection.inactiveGraph?.let { addAll(localJson.decodeFromString<LocalGraph>(it).notes.flatMap { note -> note.attachments }.map { it.path }) }
    }

    /** Automatic empty/bin cleanup cannot erase retained shared or uncompiled graphs. */
    suspend fun cleanupEligible(noteId: Long): Boolean {
        if (db.nodusDao.hasRetainedMapping(noteId) || db.nodusDao.integration()?.activeConnectionId != null) return false
        if(db.nodusDao.connections().any { it.inactiveGraph?.let { body -> localJson.decodeFromString<LocalGraph>(body).notes.any { note -> note.id==noteId } }==true }) return false
        return db.nodusDao.allUncompiledCaptures().none { capture ->
            listOf(capture.beforeBody,capture.afterBody).any { body -> localJson.decodeFromString<LocalGraph>(body).notes.any { it.id==noteId } }
        }
    }
}
