package org.qosp.notes.ui.editor

import androidx.annotation.StringRes
import org.qosp.notes.R
import org.qosp.notes.data.sync.nodus.integration.NodusStatus

/** Local completion is independent of the connection-wide sync queue, never a per-note receipt. */
@StringRes
internal fun editorSaveStatus(local: EditorViewModel.LocalSaveState, localOnly: Boolean, sync: NodusStatus?): Int = when {
    local == EditorViewModel.LocalSaveState.FAILED -> R.string.nodus_editor_save_failed
    local == EditorViewModel.LocalSaveState.SAVING -> R.string.nodus_editor_saving
    localOnly || sync == null -> R.string.nodus_editor_local_saved
    sync.conflicted > 0 || sync.blocked > 0 -> R.string.nodus_editor_review
    sync.unknown > 0 -> R.string.nodus_editor_waiting
    !sync.active -> R.string.nodus_editor_sync_paused
    sync.pending > 0 -> R.string.nodus_editor_sync_pending
    else -> R.string.nodus_editor_sync_idle
}
