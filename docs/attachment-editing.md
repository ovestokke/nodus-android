# Nodus attachment editing

Filename/description, explicit reference ordering, ready-attachment Markdown insertion
and private form drafts use the existing v2 API. Reference IDs, blob IDs and local keys
are distinct, including aliases of the same bytes.

## Persistence and acceptance

`NodusAttachmentDrafts` stores versioned private input, original observation and scope:
connection, normalized origin, realm, credential epoch, device, local/wire note and
mapping identity. Drafts contain neither credentials nor blob payloads. File and
directory sync establish local retention, not a shared-note update or network delivery.

Before Room enqueue, retain the exact method/path/body, request/operation IDs and
submitted input version. Reopen or uncertain delivery resumes that request; it does
not allocate replacement identities. Another unresolved writer blocks new preparation.
Scope changes, deleted targets and unsupported/malformed records enter recovery.
Opening a form does not overwrite them.

Metadata PATCH includes only changed fields. Renaming does not infer MIME/kind or
rewrite Markdown. Ordering sends every live reference ID exactly once; it must not
filter a newly discovered reference or deduplicate by blob/path. A saved draft keeps
its original revision. Review current version starts a separate observation without
copying/rebasing the old input. Pending/unprojected references can require sync first.

## Closing and recovery

Automatic close requires a validated direct success receipt or an own apply receipt
bound to the exact proposal, operation, scope and submitted version. The operation
must be retired and the canonical read must reach the receipt floor. Matching values,
discard, enqueue, Room persistence and remote applied state alone are insufficient.
An older acknowledgement never clears newer input.

Close and keep draft waits for local writes and verifies the stored input, not the
network. Failed persistence keeps input visible. Exact-version JSON recovery export
is available without interpreting unsupported records as new requests. Export is not
a portable note/media package or import command. Suggested names are basenames, never
private paths. No automatic draft, journal or byte cleanup is performed.

The separate private/local-only description dialog waits for local completion, keeps
newer input and uses committed stable reference identities for repeat Save. See
[note persistence](note-persistence.md). It does not use this shared-form receipt gate.

## Markdown insertion and display

The picker offers this note's live ready references. Image choices require verified
retained raster bytes and decoder/type/size/pixel checks. SVG, HTML and mislabeled
active content stay file links. Insertion checks exact source/range and rechecks the
selected reference, blob membership, scope/epoch and projection basis. Another alias
of a detached reference is not a substitute.

A source-only transaction preserves other fields and inactive representations.
Destinations are exactly `/api/v2/blobs/{blobId}/content`; labels are escaped. Source
outside the range is not trimmed or normalized. Local rendering checks note/reference
membership, origin/realm/blob binding, length and SHA-256. It does not pass Nodus
credentials or canonical HTTP URLs to Coil. File links use Create document with
application/octet-stream output; active content is not opened in a WebView.

## Limits

Local drafts, pending picker state and unwritten keystrokes have different durability
boundaries. Native provider interaction, process death, filesystem/SELinux behavior and
large media collections need device evidence. Interrupted exports are not reported as
complete. New aggregates currently wait for live attachment bytes before projection;
there is no read-only pending-note view or complete upload/recovery workbench.
