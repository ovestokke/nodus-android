# Note persistence and editor completion

## Text storage

Nodus preserves raw title/source, including leading U+FEFF, CRLF, NUL, Unicode
composition and trailing whitespace. `NodusNoteText` encodes strict UTF-8; malformed
surrogates fail before writing. Existing damaged rows are not automatically repaired.

Generated Room whole-row String bindings can remove leading BOM characters. Nodus
wrappers validate the database, perform the generated write, then immediately rebind
the original bytes through CAST-to-text SQL in the same transaction. Graph/capture
reads and observers see the restored text. Batch inputs are checked before writing.
Nodus inserts use ABORT; missing updates do not upsert. Canonical graph writes retain
Upsert and their existing IDs, relations and timestamps.

The two-write path requires UTF-8 and supported schema/trigger shapes. Guards inspect
the actual writer connection inside the transaction. Only the pinned Room 2.7.2
invalidation triggers and tracking-table DDL are allowed; names alone are not trusted.
Content-dependent, forged or unknown triggers fail closed. Production code does not
disable triggers. Recheck this compatibility boundary when upgrading Room.

Repository and Bridge storage-mode assertions must agree before SQL, including paused
and local-only Nodus notes. A changed provider never falls back to a legacy whole-note
write. Non-Nodus String-binding and replacement policies remain unchanged.

## Owned-field mutations

A new empty editor is transient: no Room note, capture or sync request is created.
Whitespace-only title/body and blank checklist rows do not count as content; a title,
body text, real checklist item or attachment triggers the first local save. The
predicate does not trim the stored Nodus payload. Color, kind and originating notebook
can accompany that save; row-dependent commands wait for a retained note ID.
Input accepted during creation is replayed through the existing owned writers and
Back drains both creation and those writes. Creation failure retains input without
allocating another identity. Once saved, the note is kept even if later cleared;
returning to the board no longer runs a global empty-note deletion sweep.

Nodus editor title/body writes use ordered field patches and immutable note targets,
not stale whole-note snapshots. Color, kind, checklist, attachment, Activity metadata
and local description actions preserve current unrelated fields. Attachment mutations
read the current graph; stable reference keys distinguish aliases of the same bytes.
Source insertion retains its source/range/reference/scope CAS checks.

Legacy editor writes, including Disabled mode, still use whole-note replacements,
but share one submission order per editor. Each transform reads the latest committed
row instead of a delayed UI emission. Note IDs and collection inputs are frozen at
submission; `expectedStorage=false` prevents rerouting a queued legacy write into
Nodus after a provider change. The existing completion records retain failed input
and make Back wait for these writes too. Legacy kind conversion owns its resulting
source/checklist values and rejects a failed source prerequisite. This does not make
legacy writes atomic against unrelated repository writers or change their SQLite
String-binding behavior.

Nodus kind changes preserve raw source and the inactive checklist. Markdown tasks are
not implicitly imported as checklist items. Tag deletion and membership changes omit
the redundant legacy whole-note update that could overwrite newer text. Legacy
provider conversion and follow-up behavior remain separate.

Private attachment-description edits reject a current shared row. After normalizing
keyless references, the transaction returns committed stable keys for a later explicit
Save. Equal-path aliases do not become new targets. Where the legacy writer cannot
prove identity for a keyless repeat, the dialog keeps input and reports the mismatch.

## Local durability, capture and remote acceptance

A completed Room transaction establishes local persistence. A captured graph, prepared
request or outbox entry does not establish server acceptance. PREPARED, SENT, UNKNOWN
and CONFLICT are not successful receipts. Exact request identity/bytes survive uncertain
responses; later input must not rewrite a prepared request.

Capture-time root/lifetime provenance is retained so delayed compilation cannot enroll
an old private/withdrawn graph under a newer note lifetime. Unknown/predecessor evidence
is not cleared to unblock work. `NodusCaptureCompiler` and the existing root lookup
must keep this distinction without a whole-database scan for each capture.

## Editor feedback

The editor keeps a visible local saving/saved/failure line in both Nodus and legacy
modes. When Nodus is selected, connection-wide journal changes update pending,
unknown-outcome, paused and review feedback without network polling. No queued sync changes is not presented as a per-note server receipt.
A prior receipt cannot clear newer owned input or dismiss the editor. Nodus per-input
writes retain their existing lanes; the legacy order reuses their completion tracker.
No debounce or remote-save queue is added.
Initial text is populated before requesting keyboard focus, not in a delayed resumed
callback that could replace early input. Title Next/Enter moves into body/checklist
input, except during active IME composition.

## Editor exit

Toolbar Up and Back wait for registered local work in both Nodus and legacy modes,
not the network. The barrier
covers text, color, checklist, attachment, kind and pending creation, including source
result handling. It finishes visible composition and flushes owned raw input, not an
untouched widget's stale Room value. A dry Back does not rewrite unchanged fields.
Later accepted input advances the drain version; duplicate Back cannot navigate twice.

A local failure keeps the editor open with its input. A newer explicit replacement
can supersede an older failed value of the same field; success in another field does
not hide that failure. Idempotent owned input can retry its exact local value. Source
CAS, non-idempotent attachment actions and new-note creation are not replayed merely
to force closure. Failed creation does not allocate a replacement identity.

Provider changes do not bypass pending/failed Nodus work or replace retained input
with old Room emissions. Already completed local work need not trap Back. Navigation
and error UI belong to the original view, lifecycle owner and back-stack entry; a
recreated view cannot inherit an old completion. Legacy text keeps its existing
normalization rules; only registered input is flushed, not untouched stale widgets.

This is local completion, not a new Save button, durable keystroke journal, generic
recovery editor or receipt-confirmed note close. See [source export](source-export.md)
for exporting an explicit captured text snapshot.
