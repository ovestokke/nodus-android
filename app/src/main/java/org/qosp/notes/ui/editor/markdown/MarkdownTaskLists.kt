package org.qosp.notes.ui.editor.markdown

import android.annotation.SuppressLint
import android.text.Selection
import android.text.Spannable
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.ClickableSpan
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.ViewConfiguration
import android.widget.TextView
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.MarkwonVisitor
import io.noties.markwon.Prop
import io.noties.markwon.ext.tasklist.TaskListItem
import io.noties.markwon.ext.tasklist.TaskListProps
import org.commonmark.ext.footnotes.FootnotesExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Paragraph
import org.commonmark.node.Text
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import java.util.regex.Pattern
import kotlin.math.hypot

/** Marker span identifying a rendered Markdown task item's own content (excluding nested lists). */
internal class MarkdownTaskSpan(val taskIndex: Int, val isDone: Boolean)

/** Visual styling for checked Markdown task items without colliding with GFM StrikethroughSpan. */
internal class DoneTaskStyleSpan(private val textColor: Int) : CharacterStyle() {
    override fun updateDrawState(tp: TextPaint) {
        tp.color = textColor
        tp.isStrikeThruText = true
    }
}

/**
 * Enhances Markwon's TaskListPlugin with stable pre-order task indices (for interactive toggling)
 * and muted strikethrough styling on completed task items' own content.
 */
internal class MarkdownTaskPlugin(
    private val doneTextColor: Int?,
    private val interactive: Boolean,
) : AbstractMarkwonPlugin() {
    override fun configureVisitor(builder: MarkwonVisitor.Builder) {
        builder.on(TaskListItem::class.java) { visitor, taskListItem ->
            val props = visitor.renderProps()
            val index = TASK_COUNTER.get(props, 0)
            TASK_COUNTER.set(props, index + 1)

            val start = visitor.length()
            var child = taskListItem.firstChild
            while (child != null) {
                val next = child.next
                val childStart = visitor.length()
                child.accept(visitor)
                if (child !is ListBlock && visitor.length() > childStart) {
                    if (interactive) {
                        visitor.builder().setSpan(
                            MarkdownTaskSpan(index, taskListItem.isDone),
                            childStart,
                            visitor.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                    }
                    if (taskListItem.isDone && doneTextColor != null) {
                        visitor.builder().setSpan(
                            DoneTaskStyleSpan(doneTextColor),
                            childStart,
                            visitor.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                    }
                }
                child = next
            }

            TaskListProps.DONE.set(props, taskListItem.isDone)
            visitor.setSpansForNode(taskListItem, start)
            if (visitor.hasNext(taskListItem)) {
                visitor.ensureNewLine()
            }
        }
    }

    private companion object {
        val TASK_COUNTER: Prop<Int> = Prop.of("nodus-task-counter")
    }
}

internal object MarkdownTaskLists {
    // Matches Markwon 4.6.2 TaskListPostProcessor's exact task item pattern.
    private val taskItemPattern: Pattern = Pattern.compile("^\\[([xX\\s])]\\s+(.*)")

    private val sourceSpanParser: Parser by lazy {
        Parser.builder()
            .extensions(listOf(TablesExtension.create(), FootnotesExtension.create()))
            .includeSourceSpans(IncludeSourceSpans.BLOCKS)
            .build()
    }

    /**
     * Toggles the [taskIndex]-th GFM/Markwon task list item in [source] between `[ ]` and `[x]`,
     * preserving all surrounding Markdown, code blocks, line endings, and formatting.
     */
    fun toggleTask(source: String, taskIndex: Int): String? {
        if (taskIndex < 0 || source.isEmpty()) return null
        val bracketOffset = findTaskBracketOffset(source, taskIndex) ?: return null
        if (bracketOffset + 2 >= source.length) return null
        if (source[bracketOffset] != '[' || source[bracketOffset + 2] != ']') return null
        val currentState = source[bracketOffset + 1]
        val nextState = if (currentState == 'x' || currentState == 'X') ' ' else 'x'
        return buildString(source.length) {
            append(source, 0, bracketOffset + 1)
            append(nextState)
            append(source, bracketOffset + 2, source.length)
        }
    }

    private fun findTaskBracketOffset(source: String, targetIndex: Int): Int? {
        val lineStarts = computeLineStarts(source)
        val document = sourceSpanParser.parse(source)
        var currentIndex = 0
        var foundOffset: Int? = null

        document.accept(object : AbstractVisitor() {
            override fun visit(listItem: ListItem) {
                if (foundOffset != null) return
                val firstChild = listItem.firstChild
                if (firstChild is Paragraph) {
                    val firstInline = firstChild.firstChild
                    if (firstInline is Text && taskItemPattern.matcher(firstInline.literal).matches()) {
                        if (currentIndex == targetIndex) {
                            val span = firstChild.sourceSpans.firstOrNull()
                            if (span != null && span.lineIndex in lineStarts.indices) {
                                foundOffset = lineStarts[span.lineIndex] + span.columnIndex
                            }
                            return
                        }
                        currentIndex++
                    }
                }
                visitChildren(listItem)
            }
        })
        return foundOffset
    }

    private fun computeLineStarts(source: String): IntArray {
        val starts = ArrayList<Int>(16)
        starts.add(0)
        var i = 0
        while (i < source.length) {
            val ch = source[i]
            if (ch == '\r') {
                if (i + 1 < source.length && source[i + 1] == '\n') i++
                starts.add(i + 1)
            } else if (ch == '\n') {
                starts.add(i + 1)
            }
            i++
        }
        return starts.toIntArray()
    }

    /**
     * Resolves which Markdown task item (if any) was tapped at view-local coordinates ([rawX], [rawY]).
     * Returns null when tapping outside a task item or tapping a link/clickable span inside the text.
     */
    internal fun findTappedTaskIndex(textView: TextView, rawX: Float, rawY: Float): Int? {
        val spanned = textView.text as? Spanned ?: return null
        val layout = textView.layout ?: return null
        val contentWidth = textView.width - textView.totalPaddingLeft - textView.totalPaddingRight
        val x = rawX - textView.totalPaddingLeft + textView.scrollX
        val y = rawY - textView.totalPaddingTop + textView.scrollY
        if (x < 0f || (contentWidth > 0 && x > contentWidth) || y < 0f || y >= layout.height) return null

        val line = layout.getLineForVertical(y.toInt())
        val lineStart = layout.getLineStart(line)
        val lineEnd = layout.getLineEnd(line)
        val taskSpan = spanned.getSpans(lineStart, lineEnd, MarkdownTaskSpan::class.java)
            .filter { spanned.getSpanStart(it) < lineEnd && spanned.getSpanEnd(it) > lineStart }
            .maxByOrNull { spanned.getSpanStart(it) }
            ?: return null

        val lineLeft = layout.getLineLeft(line)
        val lineRight = layout.getLineRight(line)
        // Tapping in the leading checkbox margin always toggles, even if the item starts with a link.
        if (x < lineLeft) return taskSpan.taskIndex

        // If the tap lands directly on a link or footnote inside the task text, let the link handle it.
        if (x <= lineRight) {
            val offset = layout.getOffsetForHorizontal(line, x)
            if (offset in lineStart until lineEnd) {
                val clickables = spanned.getSpans(offset, offset, ClickableSpan::class.java)
                    .filter { spanned.getSpanStart(it) <= offset && spanned.getSpanEnd(it) > offset }
                if (clickables.isNotEmpty()) return null
            }
        }
        return taskSpan.taskIndex
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attachPreviewTouchListener(
        textView: TextView,
        onToggleTask: (Int) -> Unit,
        onDoubleTap: () -> Unit,
    ) {
        val touchSlop = ViewConfiguration.get(textView.context).scaledTouchSlop.toFloat()
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        var downX = 0f
        var downY = 0f
        var downTime = 0L
        var moved = false
        var doubleTapTriggered = false

        val gestureDetector = GestureDetector(
            textView.context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (findTappedTaskIndex(textView, e.x, e.y) != null) return false
                    doubleTapTriggered = true
                    (textView.text as? Spannable)?.let(Selection::removeSelection)
                    onDoubleTap()
                    return true
                }
            },
        )

        textView.setOnTouchListener { view, event ->
            val tv = view as TextView
            gestureDetector.onTouchEvent(event)
            if (doubleTapTriggered) {
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    doubleTapTriggered = false
                }
                return@setOnTouchListener true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTime = event.eventTime
                    moved = false
                    false
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!moved && hypot(event.x - downX, event.y - downY) > touchSlop) {
                        moved = true
                    }
                    false
                }

                MotionEvent.ACTION_UP -> {
                    val isQuickTap = !moved && (event.eventTime - downTime) < longPressTimeout
                    if (!isQuickTap || tv.hasSelection()) return@setOnTouchListener false
                    val taskIndex = findTappedTaskIndex(tv, event.x, event.y) ?: return@setOnTouchListener false
                    tv.playSoundEffect(SoundEffectConstants.CLICK)
                    onToggleTask(taskIndex)
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    moved = true
                    false
                }

                else -> false
            }
        }
    }
}
