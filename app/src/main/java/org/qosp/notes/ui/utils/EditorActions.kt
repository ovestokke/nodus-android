package org.qosp.notes.ui.utils

import android.text.Spannable
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.TextView

/** Next/Enter advances a field; composition and Shift+Enter keep their editing behavior. */
internal fun handleEditorNextAction(field: TextView, actionId: Int, event: KeyEvent?, next: () -> Unit): Boolean {
    val editable = field.text as? Spannable
    if (editable != null && BaseInputConnection.getComposingSpanStart(editable) >= 0) return false
    val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && !event.isShiftPressed
    if (actionId != EditorInfo.IME_ACTION_NEXT && !enter) return false
    if (event == null || event.action == KeyEvent.ACTION_DOWN) next()
    return true
}
