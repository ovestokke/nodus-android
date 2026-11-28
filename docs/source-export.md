# Exact source snapshot export

Export source snapshot exports one Nodus text note, not a rendered document,
attachment package, backup or synchronization receipt. Checklists are excluded.

## Snapshot

Capture immutable strings at the action, before confirmation or the document picker:

- Edit mode: current raw title/body fields, potentially newer than Room or server state.
- Preview: the latest Room-backed title/body shown by the editor.

The confirmation identifies that provenance. Export does not save, sync, convert or
resolve the note. `SourceExports` retains a versioned private snapshot before
`CreateDocument("text/markdown")`: request ID, note ID, original title/source,
provenance, UTF-8 byte count and SHA-256. It stores no credentials or destination URI.
The directory is mode 0700, completed records mode 0400; files and directory are
synced. Encoded JSON is limited to 8 MiB and fails visibly rather than truncating.

Strict UTF-8 rejects unpaired surrogates and adds no BOM or newline. Existing BOM,
CRLF, NUL, combining characters and whitespace remain source content. Only the
suggested destination basename is sanitized. Export preserves the captured snapshot,
not text already lost before capture. [Nodus storage](note-persistence.md) guards new
writes; it does not repair old degraded rows.

## Picker and failure handling

The callback uses only the retained request ID and provider result, never the current
note/buffer. Later edits or note switches cannot replace the snapshot. Missing,
unsupported, corrupt or pending/backup records fail before opening a destination.

A non-cancelled result must be a content document URI. Write the validated snapshot
once through the resolver and close the stream. Success establishes that local stream
operation, not remote durability. Cancellation retains the snapshot. Open/write/close
failure retains it and warns that a partial destination may remain. Do not delete,
reopen, truncate or automatically retry a provider document as cleanup.

Only the pending request ID enters fragment saved state. Restored state/result reloads
that snapshot; missing state never falls back to another note. Consume the binding
before writing. Interrupted output is not automatically replayed or reported complete.
A kill before snapshot persistence does not make unwritten editor input durable.

Native picker/permissions, provider durability and process-kill behavior need separate
acceptance. Private snapshots have no recovery-browser or automatic cleanup UI.
