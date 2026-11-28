# Android conflict handling

The settings review lists pending conflicts only and publishes refreshed connection
status with the list. Missing details are not presented as no conflicts. Comparisons
include submitted content fields and corresponding snapshot values, not request IDs.

Users explicitly apply the proposal or keep the current version. The controller saves
the choice, attempts sync and refreshes review; a queued choice is not a server receipt.
Paused connections and unavailable actions need an explanation. Applying to deleted
targets is rejected; discard remains available. There is no automatic merge editor.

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
