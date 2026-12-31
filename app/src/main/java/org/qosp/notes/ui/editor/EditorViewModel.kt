package org.qosp.notes.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.msoul.datastore.defaultOf
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.NoteColor
import org.qosp.notes.data.model.NoteTask
import org.qosp.notes.data.model.Notebook
import org.qosp.notes.data.repo.NoteRepository
import org.qosp.notes.data.repo.NotebookRepository
import org.qosp.notes.preferences.DateFormat
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.DefaultEditorMode
import org.qosp.notes.preferences.MoveCheckedItems
import org.qosp.notes.preferences.NewNotesSyncable
import org.qosp.notes.preferences.OpenMediaIn
import org.qosp.notes.preferences.PreferenceRepository
import org.qosp.notes.preferences.ShowDate
import org.qosp.notes.preferences.ShowFabChangeMode
import org.qosp.notes.preferences.TimeFormat
import java.time.Instant

class EditorViewModel(
    private val noteRepository: NoteRepository,
    private val notebookRepository: NotebookRepository,
    private val preferenceRepository: PreferenceRepository,
) : ViewModel() {

    var inEditMode: Boolean = false
    var isNotInitialized = true
    var moveCheckedItems: Boolean = true
    private val noteIdFlow: MutableStateFlow<Long?> = MutableStateFlow(null)
    private val newDraft = MutableStateFlow<Note?>(null)
    private var draftCreationStarted = false
    private var retainedDraftId: Long? = null
    private val pendingDraftEdits = mutableListOf<() -> Unit>()
    var selectedRange = 0 to 0

    val data = noteIdFlow
        .filterNotNull()
        .flatMapLatest { if (it == 0L) newDraft else noteRepository.getById(it) }
        .filterNotNull()
        .flatMapLatest { note ->
            getNotebookData(note.notebookId).flatMapLatest { notebook ->
                preferenceRepository.getAll().map { prefs ->
                    Data(
                        note = note,
                        notebook = notebook,
                        dateTimeFormats = prefs.dateFormat to prefs.timeFormat,
                        openMediaInternally = prefs.openMediaIn == OpenMediaIn.INTERNAL,
                        showDates = prefs.showDate == ShowDate.YES,
                        editorFontSize = prefs.editorFontSize.fontSize,
                        showFabChangeMode = prefs.showFabChangeMode == ShowFabChangeMode.FAB,
                        defaultEditorMode = prefs.defaultEditorMode,
                        isInitialized = true,
                        nodusSelected = prefs.cloudService == CloudService.NODUS,
                    )
                }
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = Data(),
        )

    private fun getNotebookData(notebookId: Long?): Flow<Notebook?> {
        return notebookId?.let { id -> notebookRepository.getById(id) } ?: flow { emit(null) }
    }

    fun initialize(
        noteId: Long,
        newNoteTitle: String,
        newNoteContent: String,
        newNoteAttachments: List<Attachment>,
        newNoteIsList: Boolean,
        newNoteNotebookId: Long?,
    ) {
        val initialization = viewModelScope.launch {
            var nodus = false
            try {
                nodus = preferenceRepository.get<CloudService>().first() == CloudService.NODUS
                val id = if (noteId > 0L) noteId else {
                    val input = Note(
                        title = newNoteTitle,
                        content = newNoteContent,
                        notebookId = newNoteNotebookId,
                        isList = newNoteIsList,
                        attachments = newNoteAttachments.map { it.copy() },
                        isLocalOnly = preferenceRepository.get<NewNotesSyncable>().first() == NewNotesSyncable.NO
                    )
                    if (hasDraftContent(input)) {
                        if (nodus) synchronized(localWriteLock) { hasNodusInitialization = true }
                        withContext(Dispatchers.IO) { insertRetainedNote(input, nodus) }
                    } else {
                        retainedDraftId = null
                        draftCreationStarted = false
                        pendingDraftEdits.clear()
                        newDraft.value = input
                        0L
                    }
                }

                noteIdFlow.emit(id)

                isNotInitialized = false
                moveCheckedItems = preferenceRepository.get<MoveCheckedItems>().first() == MoveCheckedItems.YES
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                synchronized(localWriteLock) { initializationFailure = error }
                _localExitError.value = true
            }
        }
        synchronized(localWriteLock) { initializations += initialization; inputVersion++ }
        publishLocalSaveState()
        initialization.invokeOnCompletion { publishLocalSaveState() }
    }

    private fun hasDraftContent(note: Note): Boolean = note.title.isNotBlank() || note.content.isNotBlank() ||
        note.taskList.any { it.content.isNotBlank() } || note.attachments.isNotEmpty()

    private suspend fun insertRetainedNote(input: Note, nodus: Boolean): Long {
        val inserted = noteRepository.insertNote(input)
        if (nodus) {
            val retained = checkNotNull(noteRepository.getById(inserted).first()) { "editor_target_missing" }
            // Local readback only; generated reference keys are not supplied source bytes.
            fun supplied(note: Note) = note.copy(taskList = note.taskList.map { it.copy(localKey = null) },
                attachments = note.attachments.map { it.copy(localKey = null) })
            check(supplied(retained) == supplied(input.copy(id = inserted))) { "editor_local_input_not_retained" }
        }
        return inserted
    }

    private fun currentNoteId(): Long? = noteIdFlow.value?.takeIf { it > 0L } ?: retainedDraftId

    private fun inputNoteId(noteId: Long): Long = if (noteId == 0L) currentNoteId() ?: 0L else noteId

    /** Only a never-saved editor is transient. No trimming or normalization of its payload. */
    private fun editDraft(transform: (Note) -> Note, replay: () -> Unit): Boolean {
        if (retainedDraftId != null) return false
        val before = newDraft.value?.takeIf { it.id == 0L } ?: return false
        val after = transform(before).copy(modifiedDate = Instant.now().epochSecond)
        newDraft.value = after
        synchronized(localWriteLock) { inputVersion++ }
        if (draftCreationStarted) {
            if (initializationFailure == null) pendingDraftEdits += replay
        } else if (hasDraftContent(after)) {
            draftCreationStarted = true
            val nodus = data.value.nodusSelected
            if (nodus) synchronized(localWriteLock) { hasNodusInitialization = true }
            val creation = viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val id = withContext(Dispatchers.IO) { insertRetainedNote(after, nodus) }
                    // Writers use the retained ID; UI waits for Room's generated reference keys.
                    retainedDraftId = id
                    val pending = pendingDraftEdits.toList()
                    pendingDraftEdits.clear()
                    pending.forEach { it() }
                    noteIdFlow.value = id
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) {
                    pendingDraftEdits.clear() // Latest input remains in newDraft; failed creation is not replayed.
                    synchronized(localWriteLock) { initializationFailure = error }
                    _localExitError.value = true
                }
            }
            synchronized(localWriteLock) { initializations += creation; inputVersion++ }
            publishLocalSaveState()
            creation.invokeOnCompletion { publishLocalSaveState() }
            creation.start()
        }
        return true
    }

    internal val isCreatingDraft: Boolean get() = noteIdFlow.value == 0L && draftCreationStarted
    internal val isTransientDraft: Boolean get() = noteIdFlow.value == 0L && retainedDraftId == null

    private enum class LocalField { TITLE, CONTENT, COLOR, TASKS, KIND }
    private sealed interface LocalInput {
        val fields: Set<LocalField>
        data class Text(val title: String?, val content: String?) : LocalInput {
            override val fields = buildSet { if (title != null) add(LocalField.TITLE); if (content != null) add(LocalField.CONTENT) }
        }
        class Source(val before: String, val output: CompletableDeferred<String>) : LocalInput {
            @Volatile var after: String? = null
            override val fields = setOf(LocalField.CONTENT)
        }
        data class Color(val value: NoteColor) : LocalInput { override val fields = setOf(LocalField.COLOR) }
        data class Tasks(val value: List<NoteTask>) : LocalInput { override val fields = setOf(LocalField.TASKS) }
        data class Kind(val value: Boolean) : LocalInput { override val fields = setOf(LocalField.KIND) }
        class LegacyKind(val before: Note, val source: LocalWrite?) : LocalInput {
            @Volatile var after: Note? = null
            override val fields = setOf(LocalField.KIND, LocalField.CONTENT, LocalField.TASKS)
        }
        data class Append(val value: List<Attachment>) : LocalInput { override val fields = emptySet<LocalField>() }
        data class Remove(val value: Attachment) : LocalInput { override val fields = emptySet<LocalField>() }
    }
    private class LocalWrite(val noteId: Long, val input: LocalInput, val result: Deferred<Throwable?>, val nodusWriter: Boolean) {
        @Volatile var error: Throwable? = null
    }
    private val localWriteLock = Any()
    private val latestWrites = linkedMapOf<Pair<Long, LocalField>, LocalWrite>()
    private val attachmentWrites = mutableListOf<LocalWrite>()
    private val initializations = mutableListOf<Job>()
    private var initializationFailure: Throwable? = null
    private var hasNodusInitialization = false
    private var inputVersion = 0L
    private var exitJob: Job? = null
    private var exitCommitted = false
    private val _localExitError = MutableStateFlow(false)
    val localExitError = _localExitError.asStateFlow()
    enum class LocalSaveState { SAVING, SAVED, FAILED }
    private val _localSaveState = MutableStateFlow(LocalSaveState.SAVING)
    val localSaveState = _localSaveState.asStateFlow()

    private fun publishLocalSaveState() = synchronized(localWriteLock) {
        val writes = (latestWrites.values + attachmentWrites).distinct()
        _localSaveState.value = when {
            initializationFailure != null || initializations.any { it.isCancelled } ||
                writes.any { it.error != null || it.result.isCancelled } -> LocalSaveState.FAILED
            initializations.any { !it.isCompleted } || writes.any { !it.result.isCompleted } -> LocalSaveState.SAVING
            else -> LocalSaveState.SAVED
        }
    }
    internal val hasNodusExitWork: Boolean get() = synchronized(localWriteLock) {
        hasNodusInitialization || (latestWrites.values + attachmentWrites).any { it.nodusWriter }
    }

    /** Completion records belong only to this VM; existing independent write lanes retain their order. */
    private fun localWrite(noteId: Long, input: LocalInput, previous: Job?, nodusWriter: Boolean = true, write: suspend () -> Unit): Job {
        lateinit var record: LocalWrite
        val result = viewModelScope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            previous?.join()
            try { write(); null }
            catch (cancel: CancellationException) { record.error = cancel; throw cancel }
            catch (error: Exception) { record.error = error; _localExitError.value = true; error }
        }
        record = LocalWrite(noteId, input, result, nodusWriter)
        synchronized(localWriteLock) {
            if (input.fields.isEmpty()) attachmentWrites += record
            else input.fields.forEach { latestWrites[noteId to it] = record }
            inputVersion++
        }
        publishLocalSaveState()
        result.invokeOnCompletion { publishLocalSaveState() }
        result.start()
        return result
    }

    internal fun localTitleInput(noteId: Long): String? = synchronized(localWriteLock) {
        (latestWrites[inputNoteId(noteId) to LocalField.TITLE]?.input as? LocalInput.Text)?.title
            ?: newDraft.value?.takeIf { noteId == 0L }?.title
    }

    private fun contentValue(input: LocalInput): String? = when (input) {
        is LocalInput.Text -> input.content
        is LocalInput.Source -> input.after ?: input.before
        is LocalInput.LegacyKind -> (input.after ?: input.before).content
        else -> null
    }

    private fun taskValue(input: LocalInput): List<NoteTask>? = when (input) {
        is LocalInput.Tasks -> input.value
        is LocalInput.LegacyKind -> (input.after ?: input.before).taskList
        else -> null
    }

    private fun visibleText(value: String, nodusWriter: Boolean = retainsNodusWriter()): String = if (nodusWriter) value else value.trim()

    internal fun localContentInput(noteId: Long): String? = synchronized(localWriteLock) {
        latestWrites[inputNoteId(noteId) to LocalField.CONTENT]?.input?.let(::contentValue)
            ?: newDraft.value?.takeIf { noteId == 0L }?.content
    }

    internal fun hasActiveTitleWrite(noteId: Long): Boolean = synchronized(localWriteLock) {
        latestWrites[inputNoteId(noteId) to LocalField.TITLE]?.result?.isActive == true
    }

    internal fun hasActiveContentWrite(noteId: Long): Boolean = synchronized(localWriteLock) {
        latestWrites[inputNoteId(noteId) to LocalField.CONTENT]?.result?.isActive == true
    }

    internal fun hasActiveTaskWrite(noteId: Long): Boolean = synchronized(localWriteLock) {
        latestWrites[inputNoteId(noteId) to LocalField.TASKS]?.result?.isActive == true
    }

    internal fun localTaskInput(noteId: Long): List<NoteTask>? = synchronized(localWriteLock) {
        latestWrites[inputNoteId(noteId) to LocalField.TASKS]?.input?.let(::taskValue)
            ?: newDraft.value?.takeIf { noteId == 0L }?.taskList
    }

    /** Flush only owned input, not an untouched widget whose old Room value may now be stale. */
    internal fun flushVisibleInput(noteId: Long, title: String, content: String?, tasks: List<NoteTask>?) {
        if (data.value.note?.id != noteId) return
        if (noteId == 0L && isTransientDraft) {
            val draft = checkNotNull(newDraft.value)
            if (draft.title != visibleText(title)) setNoteTitle(visibleText(title))
            if (content != null && draft.content != visibleText(content)) setNoteContent(visibleText(content))
            if (tasks != null && draft.taskList != tasks) updateTaskList(tasks)
            return
        }
        fun latest(field: LocalField) = synchronized(localWriteLock) { latestWrites[inputNoteId(noteId) to field] }
        fun retry(write: LocalWrite) = write.error != null || write.result.isCancelled
        latest(LocalField.TITLE)?.takeIf { it.nodusWriter == retainsNodusWriter() }?.let { old ->
            val value = visibleText(title)
            if ((old.input as LocalInput.Text).title != value || retry(old)) setNoteTitle(value)
        }
        if (content != null) latest(LocalField.CONTENT)?.takeIf { it.nodusWriter == retainsNodusWriter() }?.let { old ->
            // Source CAS and kind conversion are never retried as weaker text patches.
            val value = visibleText(content)
            if (old.input is LocalInput.Text && (old.input.content != value || retry(old))) setNoteContent(value)
        }
        if (tasks != null) latest(LocalField.TASKS)?.takeIf { it.nodusWriter == retainsNodusWriter() }?.let { old ->
            if (old.input is LocalInput.Tasks && (old.input.value != tasks || retry(old))) updateTaskList(tasks)
        }
    }

    internal fun visibleInputIsRegistered(noteId: Long, title: String, content: String?, tasks: List<NoteTask>?): Boolean = synchronized(localWriteLock) {
        newDraft.value?.takeIf { noteId == 0L && isTransientDraft }?.let { draft ->
            return@synchronized draft.title == visibleText(title) &&
                (content == null || draft.content == visibleText(content)) &&
                (tasks == null || draft.taskList == tasks)
        }
        val target = inputNoteId(noteId)
        val titleWrite = latestWrites[target to LocalField.TITLE]
        val titleInput = titleWrite?.input as? LocalInput.Text
        val bodyWrite = latestWrites[target to LocalField.CONTENT]
        val taskInput = latestWrites[target to LocalField.TASKS]?.input
        (titleWrite == null || titleInput == null || titleInput.title == visibleText(title, titleWrite.nodusWriter)) &&
            (content == null || bodyWrite == null || contentValue(bodyWrite.input) == visibleText(content, bodyWrite.nodusWriter)) &&
            (tasks == null || taskInput == null || taskValue(taskInput) == tasks)
    }

    /** Source CAS keeps its existing guards and shares the text lane; no later input is overwritten on completion. */
    internal fun submitLocalSource(noteId: Long, before: String, write: suspend () -> String): Deferred<String> {
        val output = CompletableDeferred<String>()
        val input = LocalInput.Source(before, output)
        synchronized(textWriteLock) {
            val job = localWrite(noteId, input, lastTextWrite) {
                try {
                    val after = write()
                    input.after = after
                    output.complete(after)
                } catch (error: Exception) { output.completeExceptionally(error); throw error }
            }
            lastTextWrite = job
            job.invokeOnCompletion { cause -> if (cause != null) output.completeExceptionally(cause) }
        }
        return output
    }

    internal fun isCurrentSource(noteId: Long, output: Deferred<String>): Boolean = synchronized(localWriteLock) {
        (latestWrites[noteId to LocalField.CONTENT]?.input as? LocalInput.Source)?.output === output
    }

    private suspend fun awaitLocalWrites(): Long? {
        while (true) {
            val snapshot = synchronized(localWriteLock) {
                Triple(inputVersion, initializations.toList(), (latestWrites.values + attachmentWrites).distinct())
            }
            snapshot.second.forEach { it.join(); if (it.isCancelled) return null }
            var failed = synchronized(localWriteLock) { initializationFailure != null }
            for (record in snapshot.third) {
                val error = try { record.result.await() }
                catch (cancel: CancellationException) { currentCoroutineContext().ensureActive(); cancel }
                if (error != null) failed = true
            }
            if (synchronized(localWriteLock) { inputVersion != snapshot.first }) continue
            return snapshot.first.takeUnless { failed }
        }
    }

    private suspend fun nodusSelectedForExit(): Boolean? = try {
        preferenceRepository.get<CloudService>().first() == CloudService.NODUS
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { null }

    private suspend fun prepareForExit(prepare: suspend (Boolean) -> Boolean, selected: Boolean): Boolean = try {
        prepare(selected)
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { false }

    /** Shared toolbar/system Back route: LOCAL completion, never a server receipt or network wait. */
    internal fun onBackRequested(
        prepareLocalInput: suspend (Boolean) -> Boolean = { true },
        onLocalFailure: () -> Unit = {},
        navigateUp: () -> Boolean,
    ): Job? {
        return synchronized(localWriteLock) {
            if (exitJob?.isActive == true || exitCommitted) return@synchronized exitJob
            exitJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
                var selected = nodusSelectedForExit()
                if (selected != null) while (true) {
                    if (!prepareForExit(prepareLocalInput, selected == true)) break
                    val completedVersion = awaitLocalWrites() ?: break
                    val afterWrites = nodusSelectedForExit() ?: break
                    if (!prepareForExit(prepareLocalInput, afterWrites)) break
                    val currentMode = nodusSelectedForExit() ?: break
                    if (currentMode != afterWrites || synchronized(localWriteLock) { inputVersion != completedVersion }) {
                        selected = currentMode
                        continue
                    }
                    _localExitError.value = false
                    exitCommitted = navigateUp()
                    return@launch
                }
                _localExitError.value = true
                onLocalFailure()
            }
            exitJob?.start()
            exitJob
        }
    }

    private val textWriteLock = Any()
    private var lastTextWrite: Job? = null

    private fun retainsNodusWriter(): Boolean = data.value.nodusSelected || hasNodusExitWork

    fun setNoteTitle(title: String) {
        if (editDraft({ it.copy(title = title) }, { setNoteTitle(title) })) return
        if (retainsNodusWriter()) patchEditorText(title = title)
        else update(LocalInput.Text(title, null)) { note -> note.copy(title = title, modifiedDate = Instant.now().epochSecond) }
    }

    fun setNoteContent(content: String) {
        if (editDraft({ it.copy(content = content) }, { setNoteContent(content) })) return
        if (retainsNodusWriter()) patchEditorText(content = content)
        else update(LocalInput.Text(null, content)) { note -> note.copy(content = content, modifiedDate = Instant.now().epochSecond) }
    }

    private fun patchEditorText(title: String? = null, content: String? = null) {
        val noteId = currentNoteId() ?: return
        // Register event order and immutable target/value before IO can reorder workers.
        synchronized(textWriteLock) {
            val previous = lastTextWrite
            lastTextWrite = localWrite(noteId, LocalInput.Text(title, content), previous) {
                noteRepository.patchEditorText(noteId, title, content)
            }
        }
    }

    private val colorWriteLock = Any()
    private var lastColorWrite: Job? = null

    fun setColor(color: NoteColor) {
        if (editDraft({ it.copy(color = color) }, { setColor(color) })) return
        if (!retainsNodusWriter()) {
            update(LocalInput.Color(color)) { note -> note.copy(color = color, modifiedDate = Instant.now().epochSecond) }
            return
        }
        val noteId = currentNoteId() ?: return
        // Only colors share this order; disjoint text patches may still finish first.
        synchronized(colorWriteLock) {
            val previous = lastColorWrite
            lastColorWrite = localWrite(noteId, LocalInput.Color(color), previous) {
                noteRepository.patchEditorColor(noteId, color)
            }
        }
    }

    private val actionWriteLock = Any()
    private var lastActionWrite: Job? = null

    private fun editorAction(input: LocalInput, action: suspend (Long) -> Unit) {
        val noteId = currentNoteId() ?: return
        synchronized(actionWriteLock) {
            val previous = lastActionWrite
            lastActionWrite = localWrite(noteId, input, previous) { action(noteId) }
        }
    }

    fun deleteAttachment(attachment: Attachment) {
        val observed = attachment.copy()
        if (editDraft({ note ->
            val index = note.attachments.indexOfFirst { it.sameReferenceAs(observed) }
            note.copy(attachments = note.attachments.filterIndexed { position, _ -> position != index })
        }, { deleteAttachment(observed) })) return
        if (retainsNodusWriter()) {
            editorAction(LocalInput.Remove(observed)) { noteId -> noteRepository.removeEditorAttachment(noteId, observed) }
            return
        }
        update(LocalInput.Remove(attachment.copy())) { note ->
            val index = note.attachments.indexOfFirst { it.sameReferenceAs(attachment) }
            note.copy(
                attachments = note.attachments.filterIndexed { position, _ -> position != index },
                modifiedDate = Instant.now().epochSecond,
            )
        }
    }

    fun insertAttachments(vararg attachments: Attachment) {
        val additions = attachments.map { it.copy() }
        if (editDraft({ it.copy(attachments = it.attachments + additions) }, { insertAttachments(*additions.toTypedArray()) })) return
        if (retainsNodusWriter()) {
            editorAction(LocalInput.Append(additions)) { noteId -> noteRepository.appendEditorAttachments(noteId, additions) }
            return
        }
        update(LocalInput.Append(additions)) { note ->
            note.copy(
                attachments = note.attachments + additions,
                modifiedDate = Instant.now().epochSecond,
            )
        }
    }

    fun updateTaskList(list: List<NoteTask>) {
        val tasks = list.map { it.copy() }
        if (editDraft({ it.copy(taskList = tasks) }, { updateTaskList(tasks) })) return
        if (retainsNodusWriter()) {
            editorAction(LocalInput.Tasks(tasks)) { noteId -> noteRepository.replaceEditorTasks(noteId, tasks) }
            return
        }
        update(LocalInput.Tasks(tasks)) { note ->
            note.copy(
                taskList = tasks,
                modifiedDate = Instant.now().epochSecond,
            )
        }
    }

    fun toList() {
        if (editDraft({ if (retainsNodusWriter()) it.copy(isList = true)
            else it.copy(content = "", isList = true, taskList = it.stringToTaskList()) }, { toList() })) return
        if (retainsNodusWriter()) {
            editorAction(LocalInput.Kind(true)) { noteId -> noteRepository.setEditorKind(noteId, true) }
            return
        }
        val input = legacyKindInput(LocalField.CONTENT) ?: return
        update(input) { note ->
            note.copy(
                content = "",
                isList = true,
                taskList = note.stringToTaskList(),
                modifiedDate = Instant.now().epochSecond,
            )
        }
    }

    fun toTextNote() {
        if (editDraft({ if (retainsNodusWriter()) it.copy(isList = false)
            else it.copy(content = it.taskListToString(), isList = false, taskList = emptyList()) }, { toTextNote() })) return
        if (retainsNodusWriter()) {
            editorAction(LocalInput.Kind(false)) { noteId -> noteRepository.setEditorKind(noteId, false) }
            return
        }
        val input = legacyKindInput(LocalField.TASKS) ?: return
        update(input) { note ->
            note.copy(
                content = note.taskListToString(),
                isList = false,
                taskList = listOf(),
                modifiedDate = Instant.now().epochSecond,
            )
        }
    }

    private fun legacyKindInput(source: LocalField): LocalInput.LegacyKind? {
        val note = (newDraft.value?.takeIf { noteIdFlow.value == 0L } ?: data.value.note)
            ?.copy(id = currentNoteId() ?: return null) ?: return null
        return synchronized(localWriteLock) {
            LocalInput.LegacyKind(note.copy(content = localContentInput(note.id) ?: note.content,
                taskList = localTaskInput(note.id) ?: note.taskList), latestWrites[note.id to source])
        }
    }

    private val legacyWriteLock = Any()
    private var lastLegacyWrite: Job? = null

    /** Legacy whole-note writes share one order and read the committed row, not a delayed UI emission. */
    private fun update(input: LocalInput, transform: suspend (Note) -> Note) {
        val noteId = currentNoteId() ?: return
        synchronized(legacyWriteLock) {
            lastLegacyWrite = localWrite(noteId, input, lastLegacyWrite, nodusWriter = false) {
                val conversion = input as? LocalInput.LegacyKind
                conversion?.source?.result?.await()?.let { throw it }
                val current = checkNotNull(noteRepository.getById(noteId).first()) { "editor_target_missing" }
                val changed = transform(current)
                conversion?.after = changed
                try { noteRepository.updateNotes(changed, expectedStorage = false) }
                catch (error: Exception) { conversion?.after = null; throw error }
            }
        }
    }

    data class Data(
        val note: Note? = null,
        val notebook: Notebook? = null,
        val dateTimeFormats: Pair<DateFormat, TimeFormat> = defaultOf<DateFormat>() to defaultOf<TimeFormat>(),
        val openMediaInternally: Boolean = true,
        val showDates: Boolean = true,
        val editorFontSize: Int = -1, // -1: not customised, default font size
        val showFabChangeMode: Boolean = true,
        val defaultEditorMode: DefaultEditorMode = defaultOf(),
        val isInitialized: Boolean = false,
        val moveCheckedItems: Boolean = true,
        val nodusSelected: Boolean = false,
    )
}

private const val TAG = "EditorViewModel"
