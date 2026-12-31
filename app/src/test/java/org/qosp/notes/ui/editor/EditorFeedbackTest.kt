package org.qosp.notes.ui.editor

import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.BaseInputConnection
import android.widget.EditText
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.R
import org.qosp.notes.data.sync.nodus.integration.NodusStatus
import org.qosp.notes.ui.utils.handleEditorNextAction
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class EditorFeedbackTest {
    @Test fun editorSaveStatusStaysHiddenWhenHealthyAndShowsOnlyProblems() {
        val idle = NodusStatus(active = true)
        assertNull(editorSaveStatus(EditorViewModel.LocalSaveState.SAVING, false, idle))
        assertNull(editorSaveStatus(EditorViewModel.LocalSaveState.SAVED, false, idle))
        assertNull(editorSaveStatus(EditorViewModel.LocalSaveState.SAVED, false, idle.copy(pending = 2)))
        assertNull(editorSaveStatus(EditorViewModel.LocalSaveState.SAVED, true, idle))
        assertEquals(R.string.nodus_editor_save_failed, editorSaveStatus(EditorViewModel.LocalSaveState.FAILED, false, idle))
        assertEquals(R.string.nodus_editor_waiting, editorSaveStatus(EditorViewModel.LocalSaveState.SAVED, false, idle.copy(unknown = 1)))
        assertEquals(R.string.nodus_editor_review, editorSaveStatus(EditorViewModel.LocalSaveState.SAVED, false, idle.copy(conflicted = 1)))
        assertEquals(R.string.nodus_editor_sync_paused, editorSaveStatus(EditorViewModel.LocalSaveState.SAVED, false, idle.copy(active = false)))
    }

    @Test fun titleNextAndEnterMoveFocusWithoutEditingRawText() {
        val field = EditText(RuntimeEnvironment.getApplication()).apply { setText("\uFEFFTitle  ") }
        var moves = 0
        assertTrue(handleEditorNextAction(field, EditorInfo.IME_ACTION_NEXT, null) { moves++ })
        assertTrue(handleEditorNextAction(field, EditorInfo.IME_NULL, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)) { moves++ })
        assertEquals(2, moves)
        assertEquals("\uFEFFTitle  ", field.text.toString())
    }

    @Test fun composingTitleDoesNotMoveIntoBody() {
        val field = EditText(RuntimeEnvironment.getApplication())
        field.setText("composing")
        BaseInputConnection.setComposingSpans(field.text)
        assertFalse(handleEditorNextAction(field, EditorInfo.IME_ACTION_NEXT, null) { fail("Composition must retain focus") })
    }
}
