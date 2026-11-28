/*
 * Native Android adaptation of the first-reference/BFS graph semantics documented in
 * commonmark-parent-0.23.0 FootnoteHtmlNodeRenderer.java (not an HTML rendering bridge).
 * Copyright (c) 2015, Atlassian Pty Ltd. All rights reserved. BSD-2-Clause.
 * Changes: per-visitor graph, native spans/opaque anchors, TextView navigation and TTS labels.
 * Full notice and source provenance: assets/licenses/markdown/NOTICE.txt.
 */
package org.qosp.notes.ui.editor.markdown

import android.content.Context
import android.graphics.Typeface
import android.text.Spanned
import android.text.style.StyleSpan
import android.text.style.TtsSpan
import android.widget.TextView
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.MarkwonVisitor
import io.noties.markwon.Prop
import io.noties.markwon.core.CoreProps
import io.noties.markwon.ext.tables.TableAwareMovementMethod
import org.commonmark.ext.footnotes.FootnoteDefinition
import org.commonmark.ext.footnotes.FootnoteReference
import org.commonmark.ext.footnotes.FootnotesExtension
import org.commonmark.node.DefinitionMap
import org.commonmark.node.Document
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.parser.Parser
import org.qosp.notes.R
import java.util.ArrayDeque
import java.util.IdentityHashMap

/** The parser owns syntax. This plugin owns only this render's native presentation/navigation. */
internal class NativeFootnotesPlugin(private val context: Context) : AbstractMarkwonPlugin() {
    override fun configureParser(builder: Parser.Builder) {
        builder.extensions(listOf(FootnotesExtension.create())) // Upstream inline footnotes remain off.
    }

    override fun configureVisitor(builder: MarkwonVisitor.Builder) {
        builder.on(Document::class.java) { visitor,root ->
            val graph = FootnoteGraph(root)
            GRAPH.set(visitor.renderProps(),graph)
            try {
                visitor.visitChildren(root)
                if (graph.definitions.isNotEmpty()) {
                    visitor.ensureNewLine(); visitor.forceNewLine()
                    val heading = visitor.length()
                    visitor.builder().append(context.getString(R.string.markdown_footnotes))
                        .setSpan(StyleSpan(Typeface.BOLD),heading)
                    graph.definitions.forEach { renderDefinition(visitor,it) }
                    visitor.builder().setSpan(FootnoteDocumentSpan(graph.document),0,visitor.length())
                }
            } finally { GRAPH.clear(visitor.renderProps()) }
        }
        builder.on(FootnoteDefinition::class.java) { _,_ -> /* Render reachable bodies once, at the end. */ }
        builder.on(FootnoteReference::class.java) { visitor,node ->
            val reference = GRAPH.get(visitor.renderProps())?.references?.get(node)
            if (reference == null) {
                visitor.builder().append("[^${node.label}]")
            } else {
                val definition = reference.definition
                val start = visitor.length()
                visitor.builder().append("[${definition.number}]")
                val label = context.getString(R.string.markdown_footnote_reference,definition.number)
                visitor.builder().setSpan(FootnoteAnchorSpan(reference.anchor),start)
                link(visitor,start,FootnoteReferenceSpan(definition.anchor,reference.anchor,
                    definition.number,reference.occurrence,label))
            }
        }
    }

    override fun afterSetText(textView: TextView) {
        val text = textView.text as? Spanned ?: return
        if (text.getSpans(0,text.length,FootnoteDocumentSpan::class.java).isNotEmpty()) {
            // Reuse the upstream public table hit testing, retaining the existing movement method.
            val movement = textView.movementMethod
            if (movement != null && movement !is TableAwareMovementMethod)
                textView.movementMethod = TableAwareMovementMethod.wrap(movement)
        }
    }

    private fun renderDefinition(visitor: MarkwonVisitor, definition: ReferencedFootnote) {
        visitor.ensureNewLine(); visitor.forceNewLine()
        val start = visitor.length()
        visitor.builder().append("[${definition.number}] ")
        val headerEnd = visitor.length()
        // The only special block handling is keeping the first paragraph beside its native label.
        // All its inline content and subsequent blocks use the existing Markwon visitors/factories.
        val counters = mutableListOf<Pair<OrderedList,Int?>>()
        descendants(definition.node) { if (it is OrderedList) counters += it to it.markerStartNumber }
        try {
            var child = definition.node.firstChild
            if (child is Paragraph) {
                visitor.visitChildren(child)
                CoreProps.PARAGRAPH_IS_IN_TIGHT_LIST.set(visitor.renderProps(),false)
                visitor.setSpansForNodeOptional(child,headerEnd)
                visitor.blockEnd(child)
                child = child.next
            }
            while (child != null) {
                val next = child.next
                child.accept(visitor)
                child = next
            }
        } finally {
            // Core4.6.2 advances counters during rendering. Newly rendered footnote bodies must
            // not persist that mutation; this does not alter the historical main-body behavior.
            counters.forEach { (node,number) -> node.markerStartNumber = number }
        }
        visitor.builder().setSpan(FootnoteDefinitionSpan(definition.anchor,definition.node.label,
            definition.number,headerEnd-start),start,visitor.length())
        if (visitor.length() > headerEnd && visitor.builder()[visitor.length()-1] != '\n')
            visitor.builder().append(' ')
        definition.references.forEachIndexed { index,reference ->
            if (index > 0) visitor.builder().append(' ')
            val backStart = visitor.length()
            visitor.builder().append(if (reference.occurrence == 1) "↩" else "↩${reference.occurrence}")
            val label = context.getString(R.string.markdown_footnote_backlink,
                definition.number,reference.occurrence)
            link(visitor,backStart,FootnoteBacklinkSpan(reference.anchor,definition.number,reference.occurrence,label))
        }
    }

    private fun link(visitor: MarkwonVisitor, start: Int, span: FootnoteLinkSpan) {
        // A nested ordinary URL must not win over a footnote at the exact reference marker.
        visitor.builder().setSpan(span,start,visitor.length(),
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE or (1 shl Spanned.SPAN_PRIORITY_SHIFT))
        visitor.builder().setSpan(TtsSpan.TextBuilder(span.accessibilityLabel).build(),start,visitor.length())
    }

    companion object {
        private val GRAPH = Prop.of<FootnoteGraph>("nodus.native.footnotes.render")
    }
}

private class ReferencedFootnote(val node: FootnoteDefinition, val number: Int, document: FootnoteDocument) {
    val anchor = FootnoteAnchor(document)
    val references = mutableListOf<RenderedFootnoteReference>()
}
private class RenderedFootnoteReference(val definition: ReferencedFootnote, val occurrence: Int, document: FootnoteDocument) {
    val anchor = FootnoteAnchor(document)
}

/** Each definition is queued once. Repeated edges/cycles add backlinks, not repeated traversal. */
private class FootnoteGraph(root: Node) {
    val document = FootnoteDocument()
    val definitions = mutableListOf<ReferencedFootnote>()
    val references = IdentityHashMap<FootnoteReference,RenderedFootnoteReference>()
    init {
        val available = DefinitionMap(FootnoteDefinition::class.java)
        descendants(root) { if (it is FootnoteDefinition) available.putIfAbsent(it.label,it) }
        val registered = IdentityHashMap<FootnoteDefinition,ReferencedFootnote>()
        fun register(node: Node) {
            if (node !is FootnoteReference) return
            val definition = available.get(node.label) ?: return
            val entry = registered[definition] ?: ReferencedFootnote(definition,definitions.size+1,document).also {
                registered[definition] = it; definitions += it
            }
            val reference = RenderedFootnoteReference(entry,entry.references.size+1,document)
            entry.references += reference; references[node] = reference
        }
        descendants(root,::register)
        var index = 0
        while (index < definitions.size) descendants(definitions[index++].node,::register)
    }
}

/** Iterative source-order traversal, deliberately not descending into definition bodies. */
private fun descendants(parent: Node, visit: (Node) -> Unit) {
    val pending = ArrayDeque<Node>()
    fun children(node: Node) {
        var child = node.lastChild
        while (child != null) { pending.addLast(child); child = child.previous }
    }
    children(parent)
    while (pending.isNotEmpty()) {
        val node = pending.removeLast()
        visit(node)
        if (node !is FootnoteDefinition) children(node)
    }
}
