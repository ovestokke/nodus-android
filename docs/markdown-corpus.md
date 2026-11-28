# Shared Markdown corpus

`app/src/test/resources/markdown/` contains the pinned shared corpus used by Android's
Markwon/CommonMark tests. Keep the shared inputs separate from supplemental Android
fixtures; do not rewrite expected source to make a renderer pass.

`MarkdownCorpus` validates the schema and observations. `MarkdownCorpusTest` checks
actual native rendered structure, corroborated by parsed AST, rather than accepting
plain text that happens to contain the expected words. Source-export checks compare
exact UTF-8, including syntax that a renderer does not support.

The corpus includes tables, tasks, strikethrough, escaping, code, HTML handling, assets
and footnotes. [Native footnotes](native-footnotes.md) documents the parser train,
source-editor separation and upstream dialect limits. Render normalization must not
remove user NBSP or alter Unicode composition; generated code padding is separate.

These are host-JVM rendering and source-preservation checks, not browser parity,
TalkBack, physical-device interaction or installed-release acceptance. Historical
pass/skip counts are not a reason to rerun the entire app suite after unrelated edits.
