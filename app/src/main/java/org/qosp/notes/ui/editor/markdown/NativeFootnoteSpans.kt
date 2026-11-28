package org.qosp.notes.ui.editor.markdown

import android.graphics.Rect
import android.text.Spanned
import android.text.style.ClickableSpan
import android.view.View
import android.widget.TextView
import io.noties.markwon.ext.tables.TableRowSpan

/** Opaque identities belong to one rendered document, never to URLs, note IDs or wire requests. */
internal class FootnoteDocument
internal class FootnoteAnchor(val document: FootnoteDocument)
internal class FootnoteDocumentSpan(val document: FootnoteDocument)
internal open class FootnoteAnchorSpan(val anchor: FootnoteAnchor)
internal class FootnoteDefinitionSpan(
    anchor: FootnoteAnchor, val label: String, val number: Int, val bodyOffset: Int
) : FootnoteAnchorSpan(anchor)

internal abstract class FootnoteLinkSpan(
    val destination: FootnoteAnchor, val accessibilityLabel: String
) : ClickableSpan() {
    final override fun onClick(widget: View) {
        if (widget is TextView) navigate(widget)
    }

    /** A stale span cannot navigate a replacement document, even when its labels/text are equal. */
    internal fun navigate(view: TextView): Boolean {
        val text = view.text as? Spanned ?: return false
        if (text.getSpans(0,text.length,FootnoteDocumentSpan::class.java)
                .none { it.document === destination.document }) return false
        val layout = view.layout ?: return false
        if (layout.text.toString() != text.toString()) return false
        if (position(view,text) { it === this } == null) return false
        val offset = position(view,text) {
            it is FootnoteAnchorSpan && it.anchor === destination
        } ?: return false
        val line = layout.getLineForOffset(offset)
        val rectangle = Rect(0,layout.getLineTop(line) + view.totalPaddingTop,
            view.width.coerceAtLeast(1),layout.getLineBottom(line) + view.totalPaddingTop)
        // Scroll both an independently scrolling TextView and its normal enclosing scroll view.
        // Do not replace the user's selection or focus to implement a jump.
        view.bringPointIntoView(offset)
        if (view.text !== text) return false
        view.requestRectangleOnScreen(rectangle,true)
        if (view.text !== text) return false
        view.announceForAccessibility(accessibilityLabel)
        return true
    }

    private fun position(view: TextView, text: Spanned, matches: (Any) -> Boolean): Int? {
        text.getSpans(0,text.length,Any::class.java).firstOrNull(matches)?.let {
            return text.getSpanStart(it).takeIf { start -> start >= 0 && text.getSpanEnd(it) > start }
        }
        // Markwon tables retain cell spans in native Layouts rather than the outer TextView text.
        // Use their public layout API; a backlink lands on the containing visible row. No reflection
        // or replacement of Markwon's table renderer/cell styles is involved.
        for (row in text.getSpans(0,text.length,TableRowSpan::class.java)) {
            val width = row.cellWidth()
            if (width <= 0) continue // Layouts are not available before the first table draw.
            var x = 0L
            val maximum = view.layout?.width?.toLong() ?: 0L
            while (x <= maximum) {
                val cell = row.findLayoutForHorizontalOffset(x.toInt()) ?: break
                val cellText = cell.text as? Spanned
                if (cellText != null && cellText.getSpans(0,cellText.length,Any::class.java).any(matches))
                    return text.getSpanStart(row).takeIf { it >= 0 }
                x += width
            }
        }
        return null
    }
}

internal class FootnoteReferenceSpan(
    destination: FootnoteAnchor, val reference: FootnoteAnchor,
    val number: Int, val occurrence: Int, accessibilityLabel: String
) : FootnoteLinkSpan(destination,accessibilityLabel)

internal class FootnoteBacklinkSpan(
    destination: FootnoteAnchor, val number: Int, val occurrence: Int, accessibilityLabel: String
) : FootnoteLinkSpan(destination,accessibilityLabel)
