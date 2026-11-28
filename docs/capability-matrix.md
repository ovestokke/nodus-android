# Android implementation map

This describes the working tree, not a published or installed app. Nodus Server owns
the API. Native/device acceptance and release delivery must be verified separately.

| Area | Implementation | Notes |
| --- | --- | --- |
| Pairing | `NodusController`, `NodusConfigurationStore`, `NodusPairingTransport` | Short-lived pairing, scoped credentials, realm/epoch checks. |
| Sync | `engine/`, `NodusAppBridge`, `NodusSyncService` | Durable captures, immutable requests, receipts and same-ID retries. Local persistence is not server acceptance. |
| Storage and editor | `NoteDao`, `NoteRepositoryImpl`, `EditorViewModel` | [Text preservation and local completion](note-persistence.md). Legacy-provider behavior remains separate. |
| Keep board and appearance | `MainFragment`, `BaseActivity`, `SettingsFragment`, `AppearanceDialog` | Native search shell, bottom note/checklist/media composer, direct selection actions and flat outlined cards. System/Light/Dark and Catppuccin Mocha/Nord/Dracula use web palette roles with visual swatches. Appearance is device-local and does not rewrite note colors. New defaults use Edit, top-bar Preview/Edit and the Nodus accent; stored choices remain intact. |
| Destinations | `MainActivity`, `MainFragment`, `TagsFragment` | All notes includes standalone notes. Reminders filters existing intent; Labels filters exact tag IDs, not names. Archive, Trash and direct Nodus Conflicts retain their existing data paths. |
| Note actions | `ActivityViewModel`, `Dialogs`, `AbstractNotesFragment` | [Local completion, reminders and confirmed deletion](note-actions.md). |
| Attachments | `NodusAttachments`, `NodusAttachmentDrafts`, `NodusAttachmentEdits` | [Metadata, ordering, private drafts and source insertion](attachment-editing.md). |
| Local assets | `NodusLocalAssets`, `NodusAssetFetcher`, `NoteMarkdownRenderer` | Note/reference/scope-bound verified bytes; no Nodus credential passed to Coil. Canonical file links use Create document. |
| Markdown | Markwon and CommonMark | [Shared corpus](markdown-corpus.md), [native footnotes and parser compatibility](native-footnotes.md). |
| Conflicts | `NodusConflictResolution`, `NodusConflictsFragment`, `NodusConflictDialog` | [Explicit version choice and retained evidence](conflict-review.md), available directly from the drawer when Nodus is selected. No automatic merge. |
| Source export | `SourceExports` | [Exact UTF-8 text snapshots](source-export.md), not a portable attachment package. |

## Native UI

The phone keeps its native drawer and editor rather than the desktop workspace.
Inter typography, shared spacing, palette-aware feedback and a branded drawer tie
board, search, settings and editor together. Long press selects notes directly;
Archive/Trash stay in the selection toolbar and single-note extras remain available.
File, camera and audio entry share the composer's media menu.

Hidden Markdown previews do not render while typing. Visible work is coalesced and
checks its originating view/source before rendering; attachment-resolution results
are not memoized across updates. Syntax highlighting uses a view-owned single-thread
executor, released with the view. Native navigation transitions use 180 ms.

## Verification

Keep checks proportional to the change. Use an existing focused test when application
behavior changes; documentation-only cleanup does not need a full test/build/lint run.
Do not rerun unchanged full suites just to refresh counts or create more audit reports.

`NodusCanonicalServerTest` is an opt-in host-JVM test. It requires a separately managed,
synthetic loopback fixture through `-PnodusFixtureDir`. Without it, the test is skipped.
The fixture adapter lives only in `src/test`; it is not an emulator transport. Keep
its private client state and credentials out of logs and source control. Cleanup of
retained fixture data needs separate approval.

Room/Robolectric and synthetic HTTP tests do not establish native IME, TalkBack,
process-death, document-provider or physical-device behavior. Instrumentation source
compilation is not device execution. Historical suite totals and lint counts are not
current acceptance evidence. Source changes are not an app update.
