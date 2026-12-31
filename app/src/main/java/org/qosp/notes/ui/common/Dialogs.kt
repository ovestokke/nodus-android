package org.qosp.notes.ui.common

import android.widget.Toast
import android.content.res.Resources
import android.view.View
import androidx.lifecycle.LifecycleOwner
import androidx.navigation.NavBackStackEntry
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import androidx.navigation.fragment.findNavController
import kotlinx.coroutines.launch
import org.qosp.notes.R
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.repo.permanentDeleteSnapshot
import org.qosp.notes.ui.utils.navigateSafely
import org.qosp.notes.ui.ActivityViewModel

internal fun isNoteLifecycleOriginCurrent(originView: View, originOwner: LifecycleOwner, originEntry: NavBackStackEntry?,
    currentView: View?, currentOwner: LifecycleOwner?, currentEntry: NavBackStackEntry?): Boolean =
    originEntry != null && originView === currentView && originOwner === currentOwner && originEntry === currentEntry

internal fun noteLifecycleResultMessage(resources: Resources, result: ActivityViewModel.NoteLifecycleResult, deleted: Boolean, requestedCount: Int): String {
    val committed = result.committedIds.size
    if (committed == 0) return resources.getQuantityString(if (deleted) R.plurals.nodus_trash_failed else R.plurals.nodus_restore_failed,requestedCount)
    val success = if (result.nodus) resources.getQuantityString(
        if (deleted) R.plurals.nodus_notes_trashed else R.plurals.nodus_notes_restored,committed,committed)
    else resources.getString(when {
        !deleted -> if (committed == 1) R.string.indicator_restored_note else R.string.indicator_restored_notes
        result.permanent -> if (committed == 1) R.string.indicator_deleted_note_permanently else R.string.indicator_deleted_notes_permanently
        else -> if (committed == 1) R.string.indicator_moved_note_to_bin else R.string.indicator_moved_notes_to_bin
    })
    return buildString {
        append(success)
        if (result.failures.isNotEmpty()) append(" ").append(resources.getQuantityString(R.plurals.nodus_lifecycle_notes_kept,result.failures.size,result.failures.size))
        if (result.reminderFailures.isNotEmpty()) append(" ").append(resources.getString(R.string.nodus_lifecycle_reminders_pending))
    }
}

internal fun noteArchiveResultMessage(resources: Resources, result: ActivityViewModel.NoteLifecycleResult, archived: Boolean, requestedCount: Int): String {
    val committed = result.committedIds.size
    if (committed == 0) return resources.getQuantityString(if (archived) R.plurals.nodus_archive_failed else R.plurals.nodus_unarchive_failed,requestedCount)
    return buildString {
        append(resources.getQuantityString(if (archived) R.plurals.nodus_notes_archived else R.plurals.nodus_notes_unarchived,committed,committed))
        if (result.failures.isNotEmpty()) append(" ").append(resources.getQuantityString(R.plurals.nodus_lifecycle_notes_kept,result.failures.size,result.failures.size))
    }
}

/** Await only local lifecycle completion. The command remains Activity-VM-owned if this view goes away. */
internal fun BaseFragment.requestNoteLifecycleAction(notes: List<Note>, deleted: Boolean, expectedNodus: Boolean? = null,
    onCommitted: (ActivityViewModel.NoteLifecycleResult) -> Unit = {}): Job? =
    awaitNoteAction(notes,if (deleted) "trash" else "restore",
        { activityModel.requestNoteLifecycle(notes,deleted,expectedNodus=expectedNodus).await() },
        { noteLifecycleResultMessage(resources,it,deleted,notes.size) },onCommitted)

internal fun BaseFragment.requestNoteArchiveAction(notes: List<Note>, archived: Boolean, expectedNodus: Boolean? = null,
    onCommitted: (ActivityViewModel.NoteLifecycleResult) -> Unit = {}): Job? =
    awaitNoteAction(notes,if (archived) "archive" else "unarchive",
        { activityModel.requestNoteArchive(notes,archived,expectedNodus=expectedNodus).await() },
        { noteArchiveResultMessage(resources,it,archived,notes.size) },onCommitted)

/** Only view-bound awaiting/feedback is shared; commands and owned-field mutations stay in the VM. */
private fun BaseFragment.awaitNoteAction(notes: List<Note>, action: String,
    command: suspend () -> ActivityViewModel.NoteLifecycleResult, message: (ActivityViewModel.NoteLifecycleResult) -> String,
    onCommitted: (ActivityViewModel.NoteLifecycleResult) -> Unit): Job? {
    val originView = view ?: return null
    val owner = viewLifecycleOwner
    val controller = findNavController()
    val entry = controller.currentBackStackEntry
    fun current() = isAdded && isNoteLifecycleOriginCurrent(originView,owner,entry,view,
        if (view != null && isAdded) viewLifecycleOwner else null,controller.currentBackStackEntry) &&
        owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    val key = Triple(originView,notes.map { it.id }.sorted(),action)
    val pending = pendingNoteLifecycleRequests
    lateinit var job: Job
    synchronized(pending) {
        pending[key]?.takeIf { it.isActive }?.let { return it }
        job = owner.lifecycleScope.launch(start=CoroutineStart.LAZY) {
            try {
                if (current()) showNoteActionPending(action)
                val result = command()
                if (!current()) return@launch
                showNoteActionResult(message(result), action, result)
                if (result.committedIds.isNotEmpty()) onCommitted(result)
            } catch (cancel: CancellationException) {
                currentCoroutineContext().ensureActive() // A destroyed requesting view cannot inherit result UI.
                if (current()) Toast.makeText(requireContext(),R.string.nodus_lifecycle_interrupted,Toast.LENGTH_LONG).show()
            }
        }
        pending[key] = job
    }
    job.invokeOnCompletion { synchronized(pending) { if (pending[key] === job) pending.remove(key) } }
    job.start()
    return job
}

internal fun noteVisibilityResultMessage(resources: Resources, result: ActivityViewModel.NoteLifecycleResult, hidden: Boolean, requestedCount: Int): String {
    val committed = result.committedIds.size
    if (committed == 0) return resources.getQuantityString(if (hidden) R.plurals.nodus_hide_failed else R.plurals.nodus_show_failed,requestedCount)
    return buildString {
        append(resources.getQuantityString(if (hidden) R.plurals.nodus_notes_hidden else R.plurals.nodus_notes_shown,committed,committed))
        if (result.failures.isNotEmpty()) append(" ").append(resources.getQuantityString(R.plurals.nodus_lifecycle_notes_kept,result.failures.size,result.failures.size))
    }
}

internal fun BaseFragment.requestNoteVisibilityAction(notes: List<Note>, hidden: Boolean, expectedNodus: Boolean? = null,
    onCommitted: (ActivityViewModel.NoteLifecycleResult) -> Unit = {}): Job? =
    awaitNoteAction(notes,if (hidden) "hide" else "show",
        { activityModel.requestNoteVisibility(notes,hidden,expectedNodus).await() },
        { noteVisibilityResultMessage(resources,it,hidden,notes.size) },onCommitted)

internal fun noteMarkdownResultMessage(resources: Resources, result: ActivityViewModel.NoteLifecycleResult, enabled: Boolean, requestedCount: Int): String {
    if (result.committedIds.isEmpty()) return resources.getQuantityString(R.plurals.nodus_markdown_failed,requestedCount)
    return buildString {
        append(resources.getQuantityString(if (enabled) R.plurals.nodus_markdown_enabled else R.plurals.nodus_markdown_disabled,result.committedIds.size,result.committedIds.size))
        if (result.failures.isNotEmpty()) append(" ").append(resources.getQuantityString(R.plurals.nodus_lifecycle_notes_kept,result.failures.size,result.failures.size))
    }
}

internal fun BaseFragment.requestNoteMarkdownAction(notes: List<Note>, enabled: Boolean, expectedNodus: Boolean? = null,
    onCommitted: (ActivityViewModel.NoteLifecycleResult) -> Unit = {}): Job? =
    awaitNoteAction(notes,"markdown:$enabled",
        { activityModel.requestNoteMarkdown(notes,enabled,expectedNodus).await() },
        { noteMarkdownResultMessage(resources,it,enabled,notes.size) },onCommitted)

internal fun noteScreenAlwaysOnResultMessage(resources: Resources, result: ActivityViewModel.NoteLifecycleResult, enabled: Boolean, requestedCount: Int): String {
    if (result.committedIds.isEmpty()) return resources.getQuantityString(R.plurals.nodus_screen_flag_failed,requestedCount)
    return buildString {
        append(resources.getQuantityString(if (enabled) R.plurals.nodus_screen_flag_enabled else R.plurals.nodus_screen_flag_disabled,result.committedIds.size,result.committedIds.size))
        if (result.failures.isNotEmpty()) append(" ").append(resources.getQuantityString(R.plurals.nodus_lifecycle_notes_kept,result.failures.size,result.failures.size))
    }
}

internal fun BaseFragment.requestNoteScreenAlwaysOnAction(notes: List<Note>, enabled: Boolean, expectedNodus: Boolean? = null,
    onCommitted: (ActivityViewModel.NoteLifecycleResult) -> Unit = {}): Job? =
    awaitNoteAction(notes,"screen-always-on:$enabled",
        { activityModel.requestNoteScreenAlwaysOn(notes,enabled,expectedNodus).await() },
        { noteScreenAlwaysOnResultMessage(resources,it,enabled,notes.size) },onCommitted)

internal fun notePreviewResultMessage(resources: Resources, result: ActivityViewModel.NoteLifecycleResult, compact: Boolean, requestedCount: Int): String {
    val committed = result.committedIds.size
    if (committed == 0) return resources.getQuantityString(if (compact) R.plurals.nodus_compact_preview_failed else R.plurals.nodus_full_preview_failed,requestedCount)
    return buildString {
        append(resources.getQuantityString(if (compact) R.plurals.nodus_notes_compact_preview else R.plurals.nodus_notes_full_preview,committed,committed))
        if (result.failures.isNotEmpty()) append(" ").append(resources.getQuantityString(R.plurals.nodus_lifecycle_notes_kept,result.failures.size,result.failures.size))
    }
}

internal fun BaseFragment.requestNotePreviewAction(notes: List<Note>, compact: Boolean, expectedNodus: Boolean? = null,
    onCommitted: (ActivityViewModel.NoteLifecycleResult) -> Unit = {}): Job? =
    awaitNoteAction(notes,if (compact) "compact-preview" else "full-preview",
        { activityModel.requestNotePreview(notes,compact,expectedNodus).await() },
        { notePreviewResultMessage(resources,it,compact,notes.size) },onCommitted)

internal fun notePinResultMessage(resources: Resources, result: ActivityViewModel.NoteLifecycleResult, targets: Map<Long,Boolean>, requestedCount: Int): String {
    if (result.committedIds.isEmpty()) return resources.getQuantityString(R.plurals.nodus_pin_failed,requestedCount)
    val pinned = result.committedIds.count { targets[it] == true }
    val unpinned = result.committedIds.count { targets[it] == false }
    return buildList {
        if (pinned > 0) add(resources.getQuantityString(R.plurals.nodus_notes_pinned,pinned,pinned))
        if (unpinned > 0) add(resources.getQuantityString(R.plurals.nodus_notes_unpinned,unpinned,unpinned))
        if (result.failures.isNotEmpty()) add(resources.getQuantityString(R.plurals.nodus_lifecycle_notes_kept,result.failures.size,result.failures.size))
    }.joinToString(" ")
}

internal fun BaseFragment.requestNotePinAction(notes: List<Note>, expectedNodus: Boolean? = null,
    onCommitted: (ActivityViewModel.NoteLifecycleResult) -> Unit = {}): Job? {
    val application = context?.applicationContext ?: return null
    val targets = notes.associate { it.id to !it.isPinned }
    return awaitNoteAction(notes,"pin:${targets.toSortedMap().values.joinToString()}",
        { activityModel.requestNotePin(notes,expectedNodus,
            afterCommit={ org.qosp.notes.ui.widget.WidgetUpdateHelper.updateAllWidgets(application) }).await() },
        { notePinResultMessage(resources,it,targets,notes.size) },onCommitted)
}

internal fun permanentDeleteResultMessage(resources: Resources, result: ActivityViewModel.PermanentDeleteResult): String {
    val message = when {
        result.kept > 0 -> R.string.nodus_delete_some_kept
        result.reminderCleanupPending -> R.string.nodus_delete_reminders_pending
        result.deleted == 1 -> R.string.indicator_deleted_note_permanently
        else -> R.string.indicator_deleted_notes_permanently
    }
    return buildString {
        append(resources.getString(message))
        if (result.kept > 0 && result.reminderCleanupPending) append(" ").append(resources.getString(R.string.nodus_delete_reminders_pending))
    }
}

/** A null list means the entire bin; its membership is frozen before the dialog appears. */
internal fun BaseFragment.showPermanentDeleteDialog(notes: List<Note>? = null, expectedNodus: Boolean? = null,
    beforeDelete: (() -> Unit) -> Unit = { it() }, onDeleted: () -> Unit = {}) {
    val originView = view ?: return
    val owner = viewLifecycleOwner
    val controller = findNavController()
    val entry = controller.currentBackStackEntry
    fun current() = entry != null && isAdded && view === originView && viewLifecycleOwner === owner &&
        controller.currentBackStackEntry === entry && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    owner.lifecycleScope.launch {
        try {
            val request = activityModel.preparePermanentDelete(notes,expectedNodus)
            if (!current()) return@launch
            if (request.count == 0) {
                Toast.makeText(requireContext(),R.string.nodus_delete_bin_empty,Toast.LENGTH_LONG).show()
                return@launch
            }
            val legacyBin = request.targets == null && request.wholeBin
            BaseDialog.build(requireContext()) {
                setTitle(if (legacyBin) getString(R.string.empty_bin_warning_title) else resources.getQuantityString(R.plurals.nodus_delete_forever_title,request.count,request.count))
                setMessage(when {
                    legacyBin -> R.string.empty_bin_warning_text
                    request.targets != null -> R.string.nodus_delete_forever_message
                    else -> R.string.nodus_delete_forever_local_message
                })
                setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.dismiss() }
                setPositiveButton(R.string.nodus_delete_forever_action) { _, _ ->
                    if (current()) beforeDelete { owner.lifecycleScope.launch {
                        val result = activityModel.permanentlyDeleteConfirmed(request).await()
                        if (current()) {
                            Toast.makeText(requireContext(),permanentDeleteResultMessage(resources,result),Toast.LENGTH_LONG).show()
                            if (result.deleted > 0) onDeleted()
                        }
                    } }
                }
            }.show()
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            if (current()) Toast.makeText(requireContext(),R.string.nodus_delete_some_kept,Toast.LENGTH_LONG).show()
        }
    }
}

/** Account into the same surviving dialog even while paused; presentation is a separate state step. */
internal fun kotlinx.coroutines.CoroutineScope.awaitNotebookMove(
    command: kotlinx.coroutines.Deferred<ActivityViewModel.NoteLifecycleResult>, alive: () -> Boolean,
    result: (ActivityViewModel.NoteLifecycleResult) -> Unit, interrupted: () -> Unit, finished: () -> Unit,
): Job = launch {
    try {
        val value = command.await()
        if (alive()) result(value)
    } catch (cancel: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (alive()) interrupted()
    } finally { finished() }
}

/** Per-dialog staged choice and retry membership, not a persisted command or upload authority. */
internal class NotebookMoveDialogState(
    notes: List<Note>, targets: List<Long?>, initialSelection: Int?,
    private val submit: (List<Note>,Long?,(ActivityViewModel.NoteLifecycleResult) -> Unit,() -> Unit) -> Unit,
    private val close: () -> Unit, private val moved: (ActivityViewModel.NoteLifecycleResult) -> Unit = {},
    private val changed: () -> Unit = {},
    private val canPresent: () -> Boolean = { true },
    private val presented: (ActivityViewModel.NoteLifecycleResult,Int) -> Unit = { _, _ -> },
    private val interruptedPresentation: () -> Unit = {},
) {
    private val notes = notes.map { it.permanentDeleteSnapshot() }
    private val targets = targets.toList()
    private var remaining = this.notes
    private var revision = 0L
    private var explicitChoice = false
    private data class Completion(val revision: Long, val result: ActivityViewModel.NoteLifecycleResult, val count: Int)
    private var completion: Completion? = null
    private var interrupted = false
    var pending = false
        private set
    var selectedIndex: Int? = initialSelection?.takeIf { it in targets.indices }
        private set
    val canConfirm get() = selectedIndex != null && !pending && completion == null
    fun choose(index: Int) {
        require(index in targets.indices)
        if (selectedIndex == index) return
        selectedIndex = index
        revision++
        explicitChoice = true
        completion = null
        interrupted = false
        remaining = notes
        changed()
    }
    private fun present() {
        if (!canPresent()) return
        if (interrupted) { interrupted = false; interruptedPresentation() }
        val completed = completion ?: return
        completion = null
        if (completed.revision != revision) return
        presented(completed.result,completed.count)
        if (completed.result.committedIds.isNotEmpty()) moved(completed.result)
        if (remaining.isEmpty() && completed.result.failures.isEmpty()) close()
    }
    fun onResume() { present(); changed() }
    fun onInterrupted() { interrupted = true; present() }
    fun done() {
        if (!canConfirm) return
        if (!explicitChoice) { close(); return } // Merely closing cannot revert a newer notebook field.
        val submittedRevision = revision
        val target = targets[checkNotNull(selectedIndex)]
        val membership = remaining.toList()
        pending = true
        changed()
        submit(membership,target,{ result ->
            if (revision == submittedRevision) {
                remaining = remaining.filterNot { it.id in result.committedIds }
                completion = Completion(submittedRevision,result,membership.size)
                present()
            }
        },{ pending = false; changed() })
    }
}

internal fun noteNotebookMoveResultMessage(resources: Resources, result: ActivityViewModel.NoteLifecycleResult, requestedCount: Int): String {
    val committed = result.committedIds.size
    if (committed == 0) return resources.getQuantityString(R.plurals.nodus_notebook_move_failed,requestedCount)
    return buildString {
        append(resources.getQuantityString(R.plurals.nodus_notes_moved_notebook,committed,committed))
        if (result.failures.isNotEmpty()) append(" ").append(resources.getQuantityString(R.plurals.nodus_lifecycle_notes_kept,result.failures.size,result.failures.size))
    }
}

internal fun BaseFragment.showMoveToNotebookDialog(vararg notes: Note, onMoved: (ActivityViewModel.NoteLifecycleResult) -> Unit = {}) {
    if (notes.isEmpty()) return
    val originView = view ?: return
    val owner = viewLifecycleOwner
    val controller = findNavController()
    val entry = controller.currentBackStackEntry
    fun sameOrigin() = isAdded && isNoteLifecycleOriginCurrent(originView,owner,entry,view,
        if (view != null && isAdded) viewLifecycleOwner else null,controller.currentBackStackEntry)
    fun current() = sameOrigin() && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    val membership = notes.map { it.permanentDeleteSnapshot() }
    owner.lifecycleScope.launch {
        val prepared = try { activityModel.isNodusSelected() to activityModel.notebookMoveChoices() }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            if (current()) Toast.makeText(requireContext(),R.string.nodus_notebook_choices_failed,Toast.LENGTH_LONG).show()
            return@launch
        }
        val (expectedNodus,notebooks) = prepared
        if (!current()) return@launch
        val targets = listOf<Long?>(null) + notebooks.map { it.id }
        val names = arrayOf(getString(R.string.notebooks_unassigned)) + notebooks.map { it.name }
        val sameNotebook = membership.all { it.notebookId == membership.first().notebookId }
        val initial = if (sameNotebook) targets.indexOf(membership.first().notebookId).takeIf { it >= 0 } else null
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        lateinit var state: NotebookMoveDialogState
        state = NotebookMoveDialogState(membership,targets,initial,{ submitted,target,result,finished ->
            owner.lifecycleScope.awaitNotebookMove(activityModel.requestNoteNotebookMove(submitted,target,expectedNodus),
                { sameOrigin() && dialog.isShowing },result,{ state.onInterrupted() },finished)
        },{ if (current()) dialog.dismiss() },
            { if (current() && dialog.isShowing) onMoved(it) },
            { if (current() && dialog.isShowing) dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).isEnabled = state.canConfirm },
            canPresent = { current() && dialog.isShowing },
            presented = { result,count ->
                if (result.committedIds.isEmpty() || result.failures.isNotEmpty()) {
                    Toast.makeText(requireContext(),noteNotebookMoveResultMessage(resources,result,count),Toast.LENGTH_LONG).show()
                }
            },
            interruptedPresentation = { Toast.makeText(requireContext(),R.string.nodus_lifecycle_interrupted,Toast.LENGTH_LONG).show() })
        dialog = BaseDialog.build(requireContext()) {
            setSingleChoiceItems(names,initial ?: -1) { _, which -> state.choose(which) }
            setTitle(R.string.action_move_to)
            setNegativeButton(android.R.string.cancel) { _, _ -> }
            setNeutralButton(R.string.nav_your_notebooks) { _, _ ->
                if (current()) controller.navigateSafely(R.id.fragment_manage_notebooks)
            }
            setPositiveButton(R.string.action_done) { _, _ -> }
        }
        dialog.show()
        // Override the automatic positive-button dismissal: failure must keep the staged choice.
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).apply {
            isEnabled = state.canConfirm
            setOnClickListener { if (current()) state.done() }
        }
        val observer = object: androidx.lifecycle.DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) { if (sameOrigin() && dialog.isShowing) state.onResume() }
            override fun onDestroy(owner: LifecycleOwner) { dialog.dismiss() }
        }
        owner.lifecycle.addObserver(observer)
        dialog.setOnDismissListener { owner.lifecycle.removeObserver(observer) }
    }
}
