package org.qosp.notes.ui.sync

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LineBackgroundSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import androidx.core.graphics.ColorUtils
import org.qosp.notes.R
import org.qosp.notes.ui.utils.resolveAttribute

internal enum class ConflictDiffKind { CONTEXT, REMOVED, ADDED, SEPARATOR }

internal data class ConflictDiffLine(
    val kind: ConflictDiffKind,
    val text: String,
    val highlightStart: Int = -1,
    val highlightEnd: Int = -1,
)

internal fun computeConflictDiff(
    serverText: String?,
    clientText: String?,
    contextLines: Int = 1,
): List<ConflictDiffLine> {
    if (serverText == null && clientText == null) return emptyList()
    val oldLines = serverText?.replace("\r\n", "\n")?.split('\n') ?: emptyList()
    val newLines = clientText?.replace("\r\n", "\n")?.split('\n') ?: emptyList()
    if (oldLines == newLines) {
        return oldLines.map { ConflictDiffLine(ConflictDiffKind.CONTEXT, it) }
    }

    val raw = rawLineDiff(oldLines, newLines)
    val highlighted = addInlineHighlights(raw)
    return collapseContext(highlighted, contextLines)
}

private fun rawLineDiff(oldLines: List<String>, newLines: List<String>): List<ConflictDiffLine> {
    var prefix = 0
    val minSize = minOf(oldLines.size, newLines.size)
    while (prefix < minSize && oldLines[prefix] == newLines[prefix]) prefix++

    var suffix = 0
    while (suffix < minSize - prefix &&
        oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
    ) suffix++

    val out = mutableListOf<ConflictDiffLine>()
    for (i in 0 until prefix) out += ConflictDiffLine(ConflictDiffKind.CONTEXT, oldLines[i])

    val midOld = oldLines.subList(prefix, oldLines.size - suffix)
    val midNew = newLines.subList(prefix, newLines.size - suffix)

    if (midOld.isEmpty()) {
        midNew.forEach { out += ConflictDiffLine(ConflictDiffKind.ADDED, it) }
    } else if (midNew.isEmpty()) {
        midOld.forEach { out += ConflictDiffLine(ConflictDiffKind.REMOVED, it) }
    } else if (midOld.size.toLong() * midNew.size.toLong() <= 40_000L) {
        out += lcsDiff(midOld, midNew)
    } else {
        // Bounded fallback for very large divergent notes so UI rendering stays instant.
        midOld.forEach { out += ConflictDiffLine(ConflictDiffKind.REMOVED, it) }
        midNew.forEach { out += ConflictDiffLine(ConflictDiffKind.ADDED, it) }
    }

    for (i in oldLines.size - suffix until oldLines.size) {
        out += ConflictDiffLine(ConflictDiffKind.CONTEXT, oldLines[i])
    }
    return out
}

private fun lcsDiff(oldLines: List<String>, newLines: List<String>): List<ConflictDiffLine> {
    val n = oldLines.size
    val m = newLines.size
    val dp = Array(n + 1) { IntArray(m + 1) }
    for (i in n - 1 downTo 0) {
        for (j in m - 1 downTo 0) {
            dp[i][j] = if (oldLines[i] == newLines[j]) {
                dp[i + 1][j + 1] + 1
            } else {
                maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
    }
    val out = mutableListOf<ConflictDiffLine>()
    var i = 0
    var j = 0
    while (i < n && j < m) {
        when {
            oldLines[i] == newLines[j] -> {
                out += ConflictDiffLine(ConflictDiffKind.CONTEXT, oldLines[i])
                i++
                j++
            }
            dp[i + 1][j] >= dp[i][j + 1] -> {
                out += ConflictDiffLine(ConflictDiffKind.REMOVED, oldLines[i])
                i++
            }
            else -> {
                out += ConflictDiffLine(ConflictDiffKind.ADDED, newLines[j])
                j++
            }
        }
    }
    while (i < n) out += ConflictDiffLine(ConflictDiffKind.REMOVED, oldLines[i++])
    while (j < m) out += ConflictDiffLine(ConflictDiffKind.ADDED, newLines[j++])
    return out
}

private fun addInlineHighlights(lines: List<ConflictDiffLine>): List<ConflictDiffLine> {
    val result = lines.toMutableList()
    var index = 0
    while (index < result.size) {
        if (result[index].kind != ConflictDiffKind.REMOVED) {
            index++
            continue
        }
        val removedStart = index
        while (index < result.size && result[index].kind == ConflictDiffKind.REMOVED) index++
        val addedStart = index
        while (index < result.size && result[index].kind == ConflictDiffKind.ADDED) index++

        val removedCount = addedStart - removedStart
        val addedCount = index - addedStart
        if (removedCount > 0 && removedCount == addedCount) {
            for (offset in 0 until removedCount) {
                val oldLine = result[removedStart + offset]
                val newLine = result[addedStart + offset]
                val (oldRange, newRange) = changedCharRange(oldLine.text, newLine.text)
                if (oldRange != null) {
                    result[removedStart + offset] = oldLine.copy(highlightStart = oldRange.first, highlightEnd = oldRange.second)
                }
                if (newRange != null) {
                    result[addedStart + offset] = newLine.copy(highlightStart = newRange.first, highlightEnd = newRange.second)
                }
            }
        }
    }
    return result
}

private fun changedCharRange(oldText: String, newText: String): Pair<Pair<Int, Int>?, Pair<Int, Int>?> {
    if (oldText.isEmpty() && newText.isEmpty()) return null to null
    var prefix = 0
    val minLen = minOf(oldText.length, newText.length)
    while (prefix < minLen && oldText[prefix] == newText[prefix]) prefix++

    var suffix = 0
    while (suffix < minLen - prefix &&
        oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]
    ) suffix++

    // Only highlight when lines actually share meaningful unchanged text.
    if (prefix == 0 && suffix == 0) return null to null

    val oldEnd = oldText.length - suffix
    val newEnd = newText.length - suffix
    val oldRange = if (oldEnd > prefix) prefix to oldEnd else null
    val newRange = if (newEnd > prefix) prefix to newEnd else null
    return oldRange to newRange
}

private fun collapseContext(lines: List<ConflictDiffLine>, contextLines: Int): List<ConflictDiffLine> {
    if (lines.none { it.kind == ConflictDiffKind.REMOVED || it.kind == ConflictDiffKind.ADDED }) return lines
    val keep = BooleanArray(lines.size)
    for (i in lines.indices) {
        if (lines[i].kind == ConflictDiffKind.REMOVED || lines[i].kind == ConflictDiffKind.ADDED) {
            val from = (i - contextLines).coerceAtLeast(0)
            val to = (i + contextLines).coerceAtMost(lines.lastIndex)
            for (k in from..to) keep[k] = true
        }
    }
    val collapsed = mutableListOf<ConflictDiffLine>()
    var skipping = false
    for (i in lines.indices) {
        if (keep[i]) {
            if (skipping && collapsed.isNotEmpty()) {
                collapsed += ConflictDiffLine(ConflictDiffKind.SEPARATOR, "⋯")
            }
            skipping = false
            collapsed += lines[i]
        } else {
            skipping = true
        }
    }
    return collapsed
}

internal data class DiffPalette(
    val removedLineBg: Int,
    val removedInlineBg: Int,
    val removedMarker: Int,
    val addedLineBg: Int,
    val addedInlineBg: Int,
    val addedMarker: Int,
    val muted: Int,
)

internal fun conflictDiffPalette(context: Context): DiffPalette {
    val surface = context.resolveAttribute(R.attr.colorSurface) ?: Color.WHITE
    val muted = context.resolveAttribute(android.R.attr.textColorSecondary) ?: Color.GRAY
    val isDark = ColorUtils.calculateLuminance(surface) < 0.45
    return if (isDark) {
        DiffPalette(
            removedLineBg = Color.parseColor("#29F38BA8"),
            removedInlineBg = Color.parseColor("#59F38BA8"),
            removedMarker = Color.parseColor("#F38BA8"),
            addedLineBg = Color.parseColor("#29A6E3A1"),
            addedInlineBg = Color.parseColor("#59A6E3A1"),
            addedMarker = Color.parseColor("#A6E3A1"),
            muted = muted,
        )
    } else {
        DiffPalette(
            removedLineBg = Color.parseColor("#1FD93025"),
            removedInlineBg = Color.parseColor("#47D93025"),
            removedMarker = Color.parseColor("#C5221F"),
            addedLineBg = Color.parseColor("#1F1E8E3E"),
            addedInlineBg = Color.parseColor("#471E8E3E"),
            addedMarker = Color.parseColor("#137333"),
            muted = muted,
        )
    }
}

internal data class RenderedConflictDiff(
    val text: CharSequence,
    val omittedLines: Int,
)

internal fun renderConflictDiff(
    context: Context,
    lines: List<ConflictDiffLine>,
    maxLines: Int = Int.MAX_VALUE,
): RenderedConflictDiff {
    val palette = conflictDiffPalette(context)
    val visible = if (lines.size > maxLines) lines.take(maxLines) else lines
    val omitted = (lines.size - visible.size).coerceAtLeast(0)
    val builder = SpannableStringBuilder()

    visible.forEachIndexed { index, line ->
        if (index > 0) builder.append('\n')
        val lineStart = builder.length
        when (line.kind) {
            ConflictDiffKind.SEPARATOR -> {
                builder.append("  ⋯")
                builder.setSpan(ForegroundColorSpan(palette.muted), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            ConflictDiffKind.CONTEXT -> {
                builder.append("  ")
                builder.setSpan(TypefaceSpan("monospace"), lineStart, lineStart + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.append(line.text)
                builder.setSpan(ForegroundColorSpan(palette.muted), lineStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            ConflictDiffKind.REMOVED -> {
                builder.append("- ")
                val textStart = builder.length
                builder.append(line.text)
                val lineEnd = builder.length
                builder.setSpan(LineBackgroundSpan.Standard(palette.removedLineBg), lineStart, lineEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(TypefaceSpan("monospace"), lineStart, textStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(StyleSpan(Typeface.BOLD), lineStart, textStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(ForegroundColorSpan(palette.removedMarker), lineStart, textStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (line.highlightStart in 0 until line.highlightEnd && line.highlightEnd <= line.text.length) {
                    builder.setSpan(
                        BackgroundColorSpan(palette.removedInlineBg),
                        textStart + line.highlightStart,
                        textStart + line.highlightEnd,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
            ConflictDiffKind.ADDED -> {
                builder.append("+ ")
                val textStart = builder.length
                builder.append(line.text)
                val lineEnd = builder.length
                builder.setSpan(LineBackgroundSpan.Standard(palette.addedLineBg), lineStart, lineEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(TypefaceSpan("monospace"), lineStart, textStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(StyleSpan(Typeface.BOLD), lineStart, textStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(ForegroundColorSpan(palette.addedMarker), lineStart, textStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (line.highlightStart in 0 until line.highlightEnd && line.highlightEnd <= line.text.length) {
                    builder.setSpan(
                        BackgroundColorSpan(palette.addedInlineBg),
                        textStart + line.highlightStart,
                        textStart + line.highlightEnd,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
        }
    }

    return RenderedConflictDiff(builder, omitted)
}
