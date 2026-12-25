package org.qosp.notes.ui.utils

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.ContextCompat
import org.qosp.notes.R
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.NoteTask
import org.qosp.notes.ui.attachments.uri

internal fun formatChecklistForShare(tasks: List<NoteTask>): String {
    val active = tasks.mapNotNull { task ->
        task.content.trim().takeIf { it.isNotEmpty() }?.let { text -> task.isDone to text }
    }
    val ordered = active.filterNot { it.first } + active.filter { it.first }
    return ordered.joinToString("\n") { (isDone, text) ->
        if (isDone) "- [x] $text" else "- [ ] $text"
    }
}

internal fun formatNoteForShare(note: Note): String? {
    val title = note.title.trim()
    val body = if (note.isList) formatChecklistForShare(note.taskList) else note.content.trim()
    return when {
        title.isNotEmpty() && body.isNotEmpty() -> "$title\n\n$body"
        title.isNotEmpty() -> title
        body.isNotEmpty() -> body
        else -> null
    }
}

internal fun createShareNoteIntent(context: Context, note: Note): Intent? {
    val title = note.title.trim().takeIf { it.isNotEmpty() }
    val textContent = formatNoteForShare(note)
    val attachmentUris = note.attachments
        .mapNotNull { it.uri(context) }
        .filter { it.scheme.equals("content", ignoreCase = true) }

    if (textContent == null && attachmentUris.isEmpty()) return null

    return Intent().apply {
        title?.let {
            putExtra(Intent.EXTRA_SUBJECT, it)
            putExtra(Intent.EXTRA_TITLE, it)
        }
        textContent?.let { putExtra(Intent.EXTRA_TEXT, it) }

        when (attachmentUris.size) {
            0 -> {
                action = Intent.ACTION_SEND
                type = "text/plain"
            }
            1 -> {
                val uri = attachmentUris.first()
                action = Intent.ACTION_SEND
                type = "*/*"
                clipData = ClipData(title.orEmpty(), arrayOf("*/*"), ClipData.Item(uri))
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            else -> {
                action = Intent.ACTION_SEND_MULTIPLE
                type = "*/*"
                clipData = ClipData(title.orEmpty(), arrayOf("*/*"), ClipData.Item(attachmentUris.first())).apply {
                    attachmentUris.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(attachmentUris))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }
}

fun shareNote(context: Context, note: Note): Boolean {
    val sendIntent = createShareNoteIntent(context, note)
    if (sendIntent == null) {
        Toast.makeText(context, R.string.nodus_share_empty_note, Toast.LENGTH_SHORT).show()
        return false
    }

    val chooser = Intent.createChooser(sendIntent, context.getString(R.string.action_share)).apply {
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    return try {
        context.startActivity(chooser)
        true
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, R.string.nodus_share_unavailable, Toast.LENGTH_SHORT).show()
        false
    }
}

fun shareAttachment(context: Context, attachment: Attachment) {
    val sendIntent: Intent = Intent().apply {
        val uri = attachment.uri(context) ?: return

        action = Intent.ACTION_SEND
        data = uri
        type = "*/*"

        clipData = ClipData(
            attachment.description,
            arrayOf("*/*"),
            ClipData.Item(uri)
        )

        putExtra(Intent.EXTRA_TEXT, attachment.description)
        putExtra(Intent.EXTRA_STREAM, uri)

        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    val chooser = Intent.createChooser(sendIntent, context.getString(R.string.action_share))
    ContextCompat.startActivity(context, chooser, null)
}
