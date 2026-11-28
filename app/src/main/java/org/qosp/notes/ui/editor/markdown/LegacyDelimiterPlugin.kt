/*
 * Native CommonMark 0.23 adapter for the existing Markwon 4.6.2 two-character syntax.
 * Adapted from Markwon v4.6.2 SimpleExtDelimiterProcessor (Apache-2.0), and
 * commonmark-parent-0.13.0 StrikethroughDelimiterProcessor:
 * Copyright (c) 2015, Atlassian Pty Ltd. All rights reserved. BSD-2-Clause.
 * Changes: new DelimiterRun.process contract, app-owned highlight node, shared wrapping.
 * Exact upstream paths and full notices: assets/licenses/markdown/NOTICE.txt.
 */
package org.qosp.notes.ui.editor.markdown

import io.noties.markwon.MarkwonSpansFactory
import io.noties.markwon.MarkwonVisitor
import io.noties.markwon.SpanFactory
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.node.CustomNode
import org.commonmark.node.Node
import org.commonmark.parser.Parser
import org.commonmark.parser.delimiter.DelimiterProcessor
import org.commonmark.parser.delimiter.DelimiterRun

internal class LegacyHighlightNode : CustomNode()

/** Keep the old independent >=2 opener/closer rule, including unequal/long delimiter runs. */
internal class LegacyDelimiterPlugin(private val highlight: SpanFactory) : StrikethroughPlugin() {
    override fun configureParser(builder: Parser.Builder) {
        builder.customDelimiterProcessor(TwoCharacterProcessor('=') { LegacyHighlightNode() })
        builder.customDelimiterProcessor(TwoCharacterProcessor('~') { Strikethrough("~~") })
    }

    override fun configureVisitor(builder: MarkwonVisitor.Builder) {
        super.configureVisitor(builder)
        builder.on(LegacyHighlightNode::class.java) { visitor,node ->
            val start = visitor.length()
            visitor.visitChildren(node)
            visitor.setSpansForNodeOptional(node,start)
        }
    }

    override fun configureSpansFactory(builder: MarkwonSpansFactory.Builder) {
        super.configureSpansFactory(builder)
        builder.setFactory(LegacyHighlightNode::class.java,highlight)
    }
}

private class TwoCharacterProcessor(private val marker: Char, private val create: () -> Node) : DelimiterProcessor {
    override fun getOpeningCharacter() = marker
    override fun getClosingCharacter() = marker
    override fun getMinLength() = 2
    override fun process(openingRun: DelimiterRun, closingRun: DelimiterRun): Int {
        if (openingRun.length() < 2 || closingRun.length() < 2) return 0
        val opening = openingRun.opener
        val closing = closingRun.closer
        val node = create()
        var child = opening.next
        while (child != null && child !== closing) {
            val next = child.next
            node.appendChild(child)
            child = next
        }
        opening.insertAfter(node)
        return 2 // CommonMark, not this processor, removes the consumed delimiter characters.
    }
}
