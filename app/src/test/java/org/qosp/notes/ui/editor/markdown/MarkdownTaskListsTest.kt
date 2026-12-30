package org.qosp.notes.ui.editor.markdown

import android.graphics.Color
import android.graphics.Paint
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.view.ContextThemeWrapper
import android.widget.TextView
import io.mockk.mockk
import io.noties.markwon.ext.tasklist.TaskListDrawable
import io.noties.markwon.ext.tasklist.TaskListSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.R
import org.qosp.notes.data.sync.nodus.integration.MemoryPreferences
import org.qosp.notes.di.MarkwonModule
import org.qosp.notes.preferences.PreferenceRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MarkdownTaskListsTest {

    private val dinnerShoppingNote = """
        Lørdag 2. januar 2027, 2 personer.
        Elg er allerede i fryseren (beregn 350–450 g benfritt kjøtt).

        ## Handle onsdag 30. desember
        - [ ] 600 g melne poteter (f.eks. mandelpotet)
        - [ ] 1 kartong kremfløte (3 dl)
        - [ ] 1 liten pakke smør (ca. 100 g til middagen)
        - [ ] Melk (ca. 1 dl til mosen)
        - [ ] 2 sjalottløk
        - [ ] 1 boks viltfond eller oksefond (ca. 2 dl ferdig kraft)
    """.trimIndent()

    @Test
    fun rendersAndTogglesNorwegianShoppingListWithoutCorruptingSurroundingMarkdown() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val markwon = MarkwonModule.getMarkwon(
            context = context,
            preferenceRepository = PreferenceRepository(MemoryPreferences(), mockk(relaxed = true)),
            interactiveTasks = true,
        )
        val textView = TextView(context)
        markwon.applyTo(textView, dinnerShoppingNote)

        val spanned = textView.text as Spanned
        val taskSpans = spanned.getSpans(0, spanned.length, TaskListSpan::class.java)
            .sortedBy { spanned.getSpanStart(it) }
        val markerSpans = spanned.getSpans(0, spanned.length, MarkdownTaskSpan::class.java)
            .sortedBy { spanned.getSpanStart(it) }

        assertEquals(6, taskSpans.size)
        assertEquals(listOf(0, 1, 2, 3, 4, 5), markerSpans.map { it.taskIndex })
        assertTrue(taskSpans.none { it.isDone })

        val afterFirstCheck = MarkdownTaskLists.toggleTask(dinnerShoppingNote, 0)!!
        assertTrue(afterFirstCheck.contains("- [x] 600 g melne poteter (f.eks. mandelpotet)"))
        assertTrue(afterFirstCheck.contains("- [ ] 1 kartong kremfløte (3 dl)"))
        assertTrue(afterFirstCheck.contains("beregn 350–450 g benfritt kjøtt"))

        val afterFifthCheck = MarkdownTaskLists.toggleTask(afterFirstCheck, 4)!!
        assertTrue(afterFifthCheck.contains("- [x] 2 sjalottløk"))

        val afterUncheckFirst = MarkdownTaskLists.toggleTask(afterFifthCheck, 0)!!
        assertTrue(afterUncheckFirst.contains("- [ ] 600 g melne poteter (f.eks. mandelpotet)"))
        assertTrue(afterUncheckFirst.contains("- [x] 2 sjalottløk"))
    }

    @Test
    fun skipsCodeBlocksPreservesCrlfAndMatchesNestedPreOrderIndices() {
        val source = "```md\r\n- [ ] inside code\r\n```\r\n\r\n- [x] Parent\r\n  - [ ] Child\r\n  - Plain bullet\r\n- [X] Duplicate\r\n- [ ] Duplicate\r\n"

        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val markwon = MarkwonModule.getMarkwon(
            context = context,
            preferenceRepository = PreferenceRepository(MemoryPreferences(), mockk(relaxed = true)),
            interactiveTasks = true,
        )
        val textView = TextView(context)
        markwon.applyTo(textView, source)
        val spanned = textView.text as Spanned

        val markers = spanned.getSpans(0, spanned.length, MarkdownTaskSpan::class.java)
            .sortedBy { spanned.getSpanStart(it) }
        assertEquals(listOf(0, 1, 2, 3), markers.map { it.taskIndex })
        assertEquals(listOf("Parent", "Child", "Duplicate", "Duplicate"), markers.map {
            spanned.subSequence(spanned.getSpanStart(it), spanned.getSpanEnd(it)).toString().trim()
        })

        // DoneTaskStyleSpan should strike through only checked items' own content, not unchecked children or GFM StrikethroughSpan.
        val doneSpans = spanned.getSpans(0, spanned.length, DoneTaskStyleSpan::class.java)
            .sortedBy { spanned.getSpanStart(it) }
        assertEquals(listOf("Parent", "Duplicate"), doneSpans.map {
            spanned.subSequence(spanned.getSpanStart(it), spanned.getSpanEnd(it)).toString().trim()
        })
        assertTrue(spanned.getSpans(0, spanned.length, StrikethroughSpan::class.java).isEmpty())

        // Toggle child (index 1) and uppercase [X] (index 2); code block and CRLF stay intact.
        val toggledChild = MarkdownTaskLists.toggleTask(source, 1)!!
        assertTrue(toggledChild.contains("```md\r\n- [ ] inside code\r\n```"))
        assertTrue(toggledChild.contains("  - [x] Child\r\n"))

        val toggledUpper = MarkdownTaskLists.toggleTask(toggledChild, 2)!!
        assertTrue(toggledUpper.contains("- [ ] Duplicate\r\n- [ ] Duplicate\r\n"))
        assertNull(MarkdownTaskLists.toggleTask(source, 99))
        assertNull(MarkdownTaskLists.toggleTask(source, -1))
    }

    @Test
    fun themedContextAppliesNodusDarkPaletteColorsToTaskCheckboxes() {
        val themed = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme).apply {
            theme.applyStyle(R.style.NodusAppearanceCatppuccin, true)
        }
        val markwon = MarkwonModule.getMarkwon(
            context = themed,
            preferenceRepository = PreferenceRepository(MemoryPreferences(), mockk(relaxed = true)),
            interactiveTasks = true,
        )
        val textView = TextView(themed)
        markwon.applyTo(textView, "- [ ] Pending\n- [x] Done")
        val spanned = textView.text as Spanned

        val span = spanned.getSpans(0, spanned.length, TaskListSpan::class.java).first()
        val drawableField = TaskListSpan::class.java.getDeclaredField("drawable").apply { isAccessible = true }
        val drawable = drawableField.get(span) as TaskListDrawable

        val fillField = TaskListDrawable::class.java.getDeclaredField("checkedFillColor").apply { isAccessible = true }
        val outlineField = TaskListDrawable::class.java.getDeclaredField("normalOutlineColor").apply { isAccessible = true }
        val checkPaintField = TaskListDrawable::class.java.getDeclaredField("checkMarkPaint").apply { isAccessible = true }

        assertEquals(Color.parseColor("#CBA6F7"), fillField.getInt(drawable))
        assertEquals(Color.parseColor("#A6ADC8"), outlineField.getInt(drawable))
        assertEquals(Color.parseColor("#181825"), (checkPaintField.get(drawable) as Paint).color)
    }

    @Test
    fun toggleMarkdownCheckLineHandlesUppercaseAndIndentation() {
        assertEquals("- [x] Buy milk ", toggleMarkdownCheckLine("- [ ] Buy milk"))
        assertEquals("- [ ] Buy milk ", toggleMarkdownCheckLine("- [x] Buy milk"))
        assertEquals("- [ ] Buy milk ", toggleMarkdownCheckLine("- [X] Buy milk"))
        assertEquals("  - [x] Sub item ", toggleMarkdownCheckLine("  - [ ] Sub item"))
        assertEquals("  * [ ] Sub item ", toggleMarkdownCheckLine("  * [X] Sub item"))
        assertEquals("- [ ] Plain line", toggleMarkdownCheckLine("Plain line"))
        assertFalse(toggleMarkdownCheckLine("  - [ ] Sub item").startsWith("- [ ]   -"))
    }
}
