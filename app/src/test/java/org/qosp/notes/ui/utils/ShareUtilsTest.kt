package org.qosp.notes.ui.utils

import android.content.Intent
import android.net.Uri
import android.widget.PopupMenu
import androidx.core.content.IntentCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.R
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.NoteTask
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ShareUtilsTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `formatNoteForShare formats text note with title and markdown body`() {
        val note = Note(
            title = "  Meeting Notes  ",
            content = "\n## Agenda\n- Review roadmap\n- Ship update\n",
            isList = false,
            taskList = listOf(NoteTask(1, "Ignored task", false)),
        )

        assertEquals(
            "Meeting Notes\n\n## Agenda\n- Review roadmap\n- Ship update",
            formatNoteForShare(note),
        )
    }

    @Test
    fun `formatNoteForShare handles title-only and body-only text notes`() {
        assertEquals("Quick title", formatNoteForShare(Note(title = "Quick title", content = "   ")))
        assertEquals("Body only", formatNoteForShare(Note(title = "  ", content = "Body only")))
    }

    @Test
    fun `formatNoteForShare orders checklist unchecked before checked and omits blank items`() {
        val note = Note(
            title = "Groceries",
            content = "Ignored text body",
            isList = true,
            taskList = listOf(
                NoteTask(1, "Bread", isDone = true),
                NoteTask(2, "  Milk  ", isDone = false),
                NoteTask(3, "   ", isDone = false),
                NoteTask(4, "Butter", isDone = true),
                NoteTask(5, "Eggs", isDone = false),
                NoteTask(6, "", isDone = true),
            ),
        )

        assertEquals(
            "Groceries\n\n- [ ] Milk\n- [ ] Eggs\n- [x] Bread\n- [x] Butter",
            formatNoteForShare(note),
        )
    }

    @Test
    fun `formatNoteForShare handles untitled and title-only checklists`() {
        val untitled = Note(
            title = "",
            isList = true,
            taskList = listOf(
                NoteTask(1, "Done item", isDone = true),
                NoteTask(2, "Open item", isDone = false),
            ),
        )
        val titleOnly = Note(
            title = "Empty Checklist",
            isList = true,
            taskList = listOf(NoteTask(1, "  ", isDone = false)),
        )

        assertEquals("- [ ] Open item\n- [x] Done item", formatNoteForShare(untitled))
        assertEquals("Empty Checklist", formatNoteForShare(titleOnly))
    }

    @Test
    fun `formatNoteForShare returns null for empty text notes and checklists`() {
        assertNull(formatNoteForShare(Note(title = "", content = "")))
        assertNull(formatNoteForShare(Note(title = "  \n ", content = "\t  ")))
        assertNull(formatNoteForShare(Note(title = "", isList = true, taskList = emptyList())))
        assertNull(
            formatNoteForShare(
                Note(
                    title = " ",
                    isList = true,
                    taskList = listOf(NoteTask(0, "", false), NoteTask(1, "   ", true)),
                )
            )
        )
    }

    @Test
    fun `createShareNoteIntent builds plain text share intent with title extras`() {
        val note = Note(title = "Trip Plan", content = "Pack jacket")

        val intent = createShareNoteIntent(context, note)

        assertNotNull(intent)
        assertEquals(Intent.ACTION_SEND, intent!!.action)
        assertEquals("text/plain", intent.type)
        assertEquals("Trip Plan", intent.getStringExtra(Intent.EXTRA_SUBJECT))
        assertEquals("Trip Plan", intent.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals("Trip Plan\n\nPack jacket", intent.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test
    fun `createShareNoteIntent omits title extras for untitled notes`() {
        val note = Note(
            title = "   ",
            isList = true,
            taskList = listOf(NoteTask(1, "Buy coffee", isDone = false)),
        )

        val intent = createShareNoteIntent(context, note)

        assertNotNull(intent)
        assertEquals(Intent.ACTION_SEND, intent!!.action)
        assertEquals("text/plain", intent.type)
        assertFalse(intent.hasExtra(Intent.EXTRA_SUBJECT))
        assertFalse(intent.hasExtra(Intent.EXTRA_TITLE))
        assertEquals("- [ ] Buy coffee", intent.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test
    fun `createShareNoteIntent omits private file uris to avoid FileUriExposedException`() {
        val privateAttachment = Attachment(
            type = Attachment.Type.IMAGE,
            path = "file:///private/nodus-bytes/00000000-0000-0000-0000-000000000000.bin",
            description = "photo.jpg",
        )
        val noteWithText = Note(title = "Receipt", content = "Total: 42", attachments = listOf(privateAttachment))
        val noteWithoutText = Note(title = "", content = "", attachments = listOf(privateAttachment))

        val textIntent = createShareNoteIntent(context, noteWithText)
        assertNotNull(textIntent)
        assertEquals(Intent.ACTION_SEND, textIntent!!.action)
        assertEquals("text/plain", textIntent.type)
        assertNull(IntentCompat.getParcelableExtra(textIntent, Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals("Receipt\n\nTotal: 42", textIntent.getStringExtra(Intent.EXTRA_TEXT))

        assertNull(createShareNoteIntent(context, noteWithoutText))
    }

    @Test
    fun `createShareNoteIntent preserves shareable content uris for single and multiple attachments`() {
        val first = Attachment(Attachment.Type.IMAGE, path = "content://com.vstokke.nodus.provider/media_files/a.jpg")
        val second = Attachment(Attachment.Type.IMAGE, path = "content://com.vstokke.nodus.provider/media_files/b.jpg")

        val singleIntent = createShareNoteIntent(context, Note(title = "One", attachments = listOf(first)))
        assertNotNull(singleIntent)
        assertEquals(Intent.ACTION_SEND, singleIntent!!.action)
        assertEquals("*/*", singleIntent.type)
        assertEquals(Uri.parse(first.path), IntentCompat.getParcelableExtra(singleIntent, Intent.EXTRA_STREAM, Uri::class.java))
        assertTrue(singleIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(1, singleIntent.clipData?.itemCount)

        val multiIntent = createShareNoteIntent(context, Note(title = "Two", attachments = listOf(first, second)))
        assertNotNull(multiIntent)
        assertEquals(Intent.ACTION_SEND_MULTIPLE, multiIntent!!.action)
        assertEquals("*/*", multiIntent.type)
        assertEquals(
            listOf(Uri.parse(first.path), Uri.parse(second.path)),
            IntentCompat.getParcelableArrayListExtra(multiIntent, Intent.EXTRA_STREAM, Uri::class.java),
        )
        assertTrue(multiIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(2, multiIntent.clipData?.itemCount)
    }

    @Test
    fun `shareNote launches Android chooser for non-empty note`() {
        val note = Note(title = "Hello", content = "World")

        val launched = shareNote(context, note)

        assertTrue(launched)
        val started = shadowOf(context).nextStartedActivity
        assertNotNull(started)
        assertEquals(Intent.ACTION_CHOOSER, started.action)
        assertEquals(context.getString(R.string.action_share), started.getCharSequenceExtra(Intent.EXTRA_TITLE))
        val target = IntentCompat.getParcelableExtra(started, Intent.EXTRA_INTENT, Intent::class.java)
        assertNotNull(target)
        assertEquals(Intent.ACTION_SEND, target!!.action)
        assertEquals("text/plain", target.type)
        assertEquals("Hello\n\nWorld", target.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test
    fun `shareNote shows feedback toast and does not launch chooser for empty note`() {
        val launched = shareNote(context, Note(title = "   ", content = ""))

        assertFalse(launched)
        assertNull(shadowOf(context).nextStartedActivity)
        assertEquals(context.getString(R.string.nodus_share_empty_note), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `editor and selection menus expose share actions`() {
        val popup = PopupMenu(context, android.view.View(context))

        popup.menuInflater.inflate(R.menu.editor_top, popup.menu)
        val editorShare = popup.menu.findItem(R.id.action_share)
        assertNotNull(editorShare)
        assertNotNull(editorShare.icon)
        assertEquals(context.getString(R.string.action_share), editorShare.title)

        for (menuRes in listOf(
            R.menu.main_selected_notes,
            R.menu.archive_selected_notes,
            R.menu.deleted_selected_notes,
        )) {
            popup.menu.clear()
            popup.menuInflater.inflate(menuRes, popup.menu)
            val selectionShare = popup.menu.findItem(R.id.action_share_selected)
            assertNotNull(selectionShare)
            assertNotNull(selectionShare.icon)
            assertFalse(selectionShare.isVisible)
        }
    }
}
