package org.qosp.notes.ui.editor.markdown

import org.qosp.notes.ui.utils.views.ExtendedEditText

enum class MarkdownSpan(val value: String) {
    BOLD("**"),
    ITALICS("_"),
    STRIKETHROUGH("~~"),
    CODE("`"),
    QUOTE(">"),
    HEADING("#"),
    HIGHLIGHT("=="),
}

fun ExtendedEditText.insertMarkdown(markdownSpan: MarkdownSpan) {
    val start = selectionStart
    val end = selectionEnd

    if (start < 0) return

    var line = text?.lines()?.get(currentLineIndex) ?: return
    val lineStart = currentLineStartPos
    val oldLength = line.length
    val s = markdownSpan.value

    when (markdownSpan) {
        MarkdownSpan.HEADING -> {
            line = when {
                line.matches(Regex("""($s)\1{5,} [^$s]*""")) -> {
                    line.replaceFirst(Regex("""($s)\1{5,} """), "")
                }
                line.matches(Regex("$s+ [^$s]*")) -> "$s$line"
                else -> "$s $line"
            }

            text?.replace(lineStart, lineStart + oldLength, line)
            setSelection(lineStart + line.length)
        }
        MarkdownSpan.QUOTE -> {
            line = when {
                line.matches(Regex("$s .*")) -> "$s$line"
                else -> "$s $line"
            }

            text?.replace(lineStart, lineStart + oldLength, line)
            setSelection(lineStart + line.length)
        }
        else -> {
            text?.insert(start, s)
            text?.insert(end + s.length, s)
            setSelection(start + s.length)
        }
    }
}

private val CHECK_LINE_REGEX = Regex("^(\\s*[-+*]\\s+)\\[([ xX])](\\s.*|$)")

internal fun toggleMarkdownCheckLine(line: String): String {
    val match = CHECK_LINE_REGEX.matchEntire(line)
    if (match != null) {
        val prefix = match.groupValues[1]
        val marker = match.groupValues[2]
        val rest = match.groupValues[3]
        val toggled = if (marker.equals("x", ignoreCase = true)) " " else "x"
        val normalizedRest = if (rest.isEmpty()) " " else rest.trimEnd() + " "
        return "$prefix[$toggled]$normalizedRest"
    }
    return "- [ ] $line"
}

fun ExtendedEditText.toggleCheckmarkCurrentLine() {
    val line = text?.lines()?.get(currentLineIndex) ?: return
    val lineStart = currentLineStartPos
    val oldLength = line.length
    val updated = toggleMarkdownCheckLine(line)

    text?.replace(lineStart, lineStart + oldLength, updated)
    setSelection(lineStart + updated.length)
}

fun hyperlinkMarkdown(url: String, content: String): String {
    return "[$content]($url)"
}

fun imageMarkdown(url: String, description: String): String {
    return "![alt text]($url \"$description\")"
}

fun tableMarkdown(rows: Int, columns: Int): String {
    var markdown = ""

    for (r in 0..rows) {
        val space = if (r != 1) "    " else "----"
        for (c in 0 until columns) {
            markdown += "|$space"
        }
        markdown += "|\n"
    }
    return markdown
}
