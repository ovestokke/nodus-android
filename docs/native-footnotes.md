# Native Markdown footnotes

Preview renders `[^label]` and definitions with native TextView spans. Rendered numbers,
the footnote section and backlinks never replace stored/exported source.

References display as [1], [2], etc. Tap a reference to reach its definition; tap ↩ or
↩2 to return to that occurrence. Definitions follow first-reference order. Reachable
nested references are discovered breadth-first; cycles do not repeat bodies and unused
definitions stay hidden. Upstream normalized-label and first-definition-wins rules apply.

Each render owns opaque document/anchor objects, not URLs or global label IDs. Stale
spans cannot jump in replacement documents. Internal jumps do not invoke HTTP/file
resolution or replace selection/focus. Table references use Markwon cell layouts and
the movement wrapper; return targets land on the containing visible row.

## Parser compatibility

All configurations use CommonMark 0.23.0 core, GFM tables, GFM strikethrough and
footnotes. Exclude the overlapping old `com.atlassian.commonmark` group. Markwon
remains 4.6.2. Its old simple-ext delimiter processor lacks the new abstract process
contract; `LegacyDelimiterPlugin` supplies the compatible processor and replaces the
default strike processor. It retains independent at-least-two opening/closing runs,
including unequal/long runs, with existing strike/highlight spans.

The display-footnote plugin is absent from the source editor. Its parser/handlers keep
raw source order for offset mapping instead of appending/reordering definitions.
Preserve the existing blockEnd paragraph separator when changing rendering visitors.

The upstream extension has inline `^[notes]` disabled. Definition labels do not accept
spaces/tabs. An unindented blank line ends a definition; multi-block continuation
blank lines must be indented. Android does not rewrite source to hide these limits.

## Checks and provenance

The [shared corpus](markdown-corpus.md) checks rendered structure and exact source
export. `NativeFootnotesTest` covers graphs/cycles, duplicate labels, block spacing,
list counters, assets, scrolling, stale spans and synthetic TextView/table gestures.
Host shadows and TTS metadata do not prove native API24 or TalkBack behavior. Parser
updates also require attention to Android desugaring compatibility.

`app/src/main/assets/licenses/markdown/` retains full upstream Apache-2.0 and
BSD-2-Clause notices and tagged source attribution. The adapter uses native AST
visitors, not the upstream HTML renderer. GPL/Quillpad provenance remains unchanged.
