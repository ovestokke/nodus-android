package org.qosp.notes.ui.sync

import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.LineBackgroundSpan
import android.view.ContextThemeWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NodusConflictDiffTest {

    @Test
    fun `computeConflictDiff highlights inline word change between server and client lines`() {
        val lines = computeConflictDiff("Buy milk today", "Buy oat milk today")

        assertEquals(2, lines.size)
        assertEquals(ConflictDiffKind.REMOVED, lines[0].kind)
        assertEquals("Buy milk today", lines[0].text)
        assertEquals(ConflictDiffKind.ADDED, lines[1].kind)
        assertEquals("Buy oat milk today", lines[1].text)
        assertEquals("oat ", lines[1].text.substring(lines[1].highlightStart, lines[1].highlightEnd))
    }

    @Test
    fun `computeConflictDiff collapses distant unchanged lines into hunk separator`() {
        val server = (1..10).joinToString("\n") { "Line $it" }
        val client = (1..10).joinToString("\n") {
            when (it) {
                1 -> "Line 1 changed"
                10 -> "Line 10 changed"
                else -> "Line $it"
            }
        }

        val lines = computeConflictDiff(server, client, contextLines = 1)

        assertTrue(lines.any { it.kind == ConflictDiffKind.SEPARATOR })
        assertTrue(lines.none { it.text == "Line 5" })
        assertTrue(lines.any { it.kind == ConflictDiffKind.REMOVED && it.text == "Line 1" })
        assertTrue(lines.any { it.kind == ConflictDiffKind.ADDED && it.text == "Line 1 changed" })
        assertTrue(lines.any { it.kind == ConflictDiffKind.REMOVED && it.text == "Line 10" })
        assertTrue(lines.any { it.kind == ConflictDiffKind.ADDED && it.text == "Line 10 changed" })
    }

    @Test
    fun `computeConflictDiff handles one-sided additions and identical text cleanly`() {
        val added = computeConflictDiff(null, "New text")
        assertEquals(listOf(ConflictDiffLine(ConflictDiffKind.ADDED, "New text")), added)

        val identical = computeConflictDiff("Same\nLines", "Same\nLines")
        assertEquals(
            listOf(
                ConflictDiffLine(ConflictDiffKind.CONTEXT, "Same"),
                ConflictDiffLine(ConflictDiffKind.CONTEXT, "Lines"),
            ),
            identical,
        )
    }

    @Test
    fun `renderConflictDiff applies line background and inline highlight spans and reports truncation`() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme).apply {
            theme.applyStyle(R.style.NodusAppearance, true)
            theme.applyStyle(R.style.NodusAppearanceCatppuccin, true)
        }
        val lines = computeConflictDiff(
            "Title A\nkeep\nOld line 1\nOld line 2",
            "Title B\nkeep\nNew line 1\nNew line 2",
        )

        val full = renderConflictDiff(context, lines)
        assertEquals(0, full.omittedLines)
        val spanned = full.text as Spanned
        assertTrue(spanned.getSpans(0, spanned.length, LineBackgroundSpan::class.java).isNotEmpty())
        assertTrue(spanned.getSpans(0, spanned.length, BackgroundColorSpan::class.java).isNotEmpty())
        assertTrue(full.text.toString().contains("- Title A"))
        assertTrue(full.text.toString().contains("+ Title B"))

        val truncated = renderConflictDiff(context, lines, maxLines = 2)
        assertEquals(lines.size - 2, truncated.omittedLines)
    }
}
