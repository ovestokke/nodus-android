package org.qosp.notes.ui.sync

import android.content.Context
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.qosp.notes.R
import org.qosp.notes.data.sync.nodus.integration.NodusConflictView

internal fun buildNodusConflictDialog(
    context: Context, conflict: NodusConflictView, active: Boolean, resolve: (Boolean) -> Unit
): AlertDialog {
    val details = buildString {
        append(conflict.description)
        conflict.proposed?.let { append("\n\n"); append(context.getString(R.string.nodus_conflict_proposed)); append("\n"); append(it) }
        conflict.current?.let { append("\n\n"); append(context.getString(R.string.nodus_conflict_current)); append("\n"); append(it) }
        if (conflict.resolutionPending || !active) {
            append("\n\n")
            append(context.getString(if (conflict.resolutionPending) R.string.nodus_conflict_waiting else R.string.nodus_conflict_paused))
        }
    }
    val dialog = MaterialAlertDialogBuilder(context).setTitle(conflict.title).setMessage(details)
        .setNeutralButton(android.R.string.cancel, null)
    if (conflict.state == "pending" && active && !conflict.resolutionPending) {
        if (!conflict.historical && !conflict.clientUnavailable) dialog.setPositiveButton(R.string.nodus_apply) { _, _ -> resolve(true) }
        dialog.setNegativeButton(R.string.nodus_discard) { _, _ -> resolve(false) }
    }
    return dialog.create()
}
