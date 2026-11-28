# Note actions and local completion

`ActivityViewModel` commands report committed IDs and failures after local repository
work. Launching a coroutine is not completion. Selection, feedback, widget refresh and
navigation must use the result and stay bound to the originating view. These results
are not server receipts.

Board actions show local pending/completion feedback in a Snackbar. Successful archive
and non-permanent deletion offer Open Archive/Open Trash; restore uses the existing
command. These are navigation shortcuts, not snapshot-based Undo or server confirmation.
Snackbar replacement must not let an older dismissal clear the newer message/action.

On the main board, long press starts selection. Archive and Trash have direct toolbar
buttons; other batch actions use overflow. With one note selected, More note actions
opens the existing single-note sheet after clearing selection. Editor Archive/Unarchive
and Preview/Edit remain directly accessible; pinning and other properties stay in overflow.

## Ordinary actions

Trash/Restore, Archive/Unarchive, Hide/Show, Pin/Unpin, notebook moves, preview and editor
flags keep their existing field semantics. Nodus patches preserve current unrelated
fields and assert storage mode. Legacy batches retain ordered committed-prefix/stop
behavior. Cancellation is not success; a failure does not silently retry another mode.

Editor routes first drain registered local input. Result handlers must not close a
replacement editor or clear a newer selection. Pin refresh follows commit and uses
application-owned work, not a stale view. Keep-screen-on follows the stored Room value
through the existing lifecycle observer; an optimistic window change must not outlive
a failed write. The flag is device-only; Markdown retains its shared/date semantics.

The notebook chooser stages a selection until confirmation. Pending work, a later
choice and paused/recreated views must not turn an earlier completion into approval
of a newer choice. Private attachment-description Save similarly waits for local work,
keeps newer input visible and does not claim synchronization. Shared attachment forms
have their separate [receipt gate](attachment-editing.md).

## Locality and reminders

Current-note locality/Trash/Restore operations use the fresh graph under command-start
scope guards. Ordinary Nodus deletion uses Trash even when the legacy preference is
Immediately. Trash retains reminder identity and intent. Alarms reconcile after commit;
future reminders can be rearmed, while overdue rows do not trigger catch-up popups.

Alarm cancellation is recorded durably in the existing ledger before reminder rows are
removed. SQL rollback leaves intent, ledger and OS alarms intact. A later OS reconciliation
failure is distinct from a failed database write and can be retried by reconciliation.
Do not remove UNKNOWN requests or allocate fresh roots to bypass lifecycle conflicts.

## Permanent deletion

All visible Nodus permanent-delete routes require explicit Cancel/Delete forever
confirmation; candidates must already be in the bin. Freeze the candidate membership,
exact graphs and root/scope assertions before opening the dialog. Empty bin never adds
notes trashed after that point.

Recheck the graph, provider, connection/realm/device/epoch and root lifetime inside the
guarded deletion transaction. Per-note mutation/lifecycle revisions reject edit/revert,
restore/retrash and provider round trips even if values become equal again. Process
recreation requires fresh consent. After preflight suspension, read credentials fresh
under the controller lifecycle guard, outside Room. No network call belongs in this
local transaction boundary.

Changed candidates are kept; unchanged confirmed rows can still complete independently.
Report actual deletions and kept rows, plus pending alarm cleanup when both warnings
apply. The editor drains local input before confirmation and again after confirmation;
the second drain does not refresh old destructive consent.

Deletion retains mappings, captures, frozen/UNKNOWN requests, attachment drafts and
binary bytes. It records reminder cancellation atomically and reconciles alarms after
commit. Later canonical purge uses the existing original-root ordering and receipts.
Local deletion is not remote confirmation, secure erasure or permission for byte GC.
