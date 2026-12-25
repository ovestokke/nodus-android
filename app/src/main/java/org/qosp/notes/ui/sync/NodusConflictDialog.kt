package org.qosp.notes.ui.sync

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.qosp.notes.R
import org.qosp.notes.data.sync.nodus.integration.NodusConflictView

internal fun buildNodusConflictDialog(
    context: Context, conflict: NodusConflictView, active: Boolean, resolve: (Boolean) -> Unit
): AlertDialog {
    val palette = conflictDiffPalette(context)
    val details = SpannableStringBuilder().apply {
        append(conflict.description)
        val diffLines = computeConflictDiff(conflict.current, conflict.proposed, contextLines = 2)
        if (diffLines.isNotEmpty()) {
            append("\n\n")
            val serverLabelStart = length
            append("- ${context.getString(R.string.nodus_conflict_label_server)}")
            setSpan(ForegroundColorSpan(palette.removedMarker), serverLabelStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(StyleSpan(Typeface.BOLD), serverLabelStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append("   ")
            val clientLabelStart = length
            append("+ ${context.getString(R.string.nodus_conflict_label_client)}")
            setSpan(ForegroundColorSpan(palette.addedMarker), clientLabelStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(StyleSpan(Typeface.BOLD), clientLabelStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append("\n\n")
            append(renderConflictDiff(context, diffLines).text)
        }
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
