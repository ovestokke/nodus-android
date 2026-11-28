# Android conflict handling

The settings review lists pending conflicts only and publishes refreshed connection
status with the list. Missing details are not presented as no conflicts. Comparisons
include submitted content fields and corresponding snapshot values, not request IDs.

For different values, choose the client version or keep the server version. Keeping
the server version queues a discard on the device without a network preflight.
The worker sends the choice and the list updates from local receipts. A queued
choice is not a server receipt. Applying a client version requires a fresh target
read; it must not repeat a move to Trash or a restore if the note is already there.
Sync can close a redundant note edit, trash or restore proposal when the recorded
snapshot and fresh note both match. Other proposals remain available for review.

## Queue and projection

Discard releases the proposal without deleting its operation, captured text or conflict
evidence. A durable projection marker permits canonical restoration even when the
server revision is unchanged. Successful resolution receipts close local review;
an older pending page cannot reopen a terminal record.

Own apply receipts supply proven revisions to dependent work. After discard or
resolution elsewhere, later frozen drafts retain their original expectations and may
conflict again rather than overwrite unseen remote changes. Remote apply discovery
reads the target and retains its canonical revision as proof, not a fabricated local
receipt. Projection waits for that revision.

Completed bounded conflict-discovery sweeps restart from zero because resolution does
not change discovery position. Unfinished sweeps retain continuation/watermark; domain
cursors are not reset. Incomplete discovery remains pending work.

Foreign-client proposals can retain stable mappings without inventing a local note or
matching by title. Existing identities cannot create replacement resources or resurrect
deleted checklist items. Unknown requests retain original IDs and bytes. Credential,
realm, private-note and historical-operation restrictions remain in force.

Migration 6 → 7 adds a projection marker and nullable canonical resolution revision,
and queues previously discarded local drafts for projection. It preserves canonical
bases, local content, mappings, exact outbox bytes and conflict evidence.

Existing controller/Room/queue/projection regressions use synthetic HTTP. They do not
establish live-server or installed-device behavior. No release is implied by this
working-tree implementation.
