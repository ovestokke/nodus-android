package org.qosp.notes.ui.editor

import androidx.annotation.StringRes
import org.qosp.notes.R
import org.qosp.notes.data.sync.nodus.integration.NodusStatus

/** Only surface editor status when saving fails or sync needs attention. */
@StringRes
internal fun editorSaveStatus(local: EditorViewModel.LocalSaveState, localOnly: Boolean, sync: NodusStatus?): Int? = when {
    local == EditorViewModel.LocalSaveState.FAILED -> R.string.nodus_editor_save_failed
    localOnly || sync == null -> null
    sync.conflicted > 0 || sync.blocked > 0 -> R.string.nodus_editor_review
    sync.unknown > 0 -> R.string.nodus_editor_waiting
    !sync.active -> R.string.nodus_editor_sync_paused
    else -> null
}
