# Android 1.6.2 decisions

## Scope and release

- Ship the Android conflict fix as `1.6.2` (`1006002`) through the signed tag workflow, not as a debug APK. GitHub latest and the last direct USB reading of the owner's Pixel both showed `1.6.1` (`1006001`). The Pixel was not connected at the start of release review. Do not install anything on the Pixel or change the live server.
- Run ten independent, read-only reviews of the working diff. Use reviews 1–8 for triage. Exclude reviews 9 and 10 by their assigned numbers, not by completion order. Only verified P1 and P2 issues are in scope.
- Keep the original conflicting request and its evidence. Closing a redundant proposal is not a note edit. Mark it closed only after a receipt or authoritative terminal conflict record.
- For genuinely different values, offer the client and server choices. Keeping the server version must not wait for a network preflight. A locally saved choice stays pending until delivery; offline is not success.

## Review decisions

All ten agents completed their independent review. The following decisions use reports 1–8 only. We did not act on P3 or lower findings.

| Review | P1/P2 decision |
| --- | --- |
| 1 — field equivalence | A client text or archive edit must remain a revision-guarded apply even if a fresh read matches. An explicitly supplied deletion date (including null) must match before a Trash request can close automatically. No archive timestamp exemption. |
| 2 — parent and child conflicts | Keep each conflict ID and each request distinct. A definitively rejected, retired apply must not block a later discard; an unresolved request still does. Never repeat Trash on an already-trashed note to change its date. |
| 3 — worker delivery | Append explicit choices to the connected worker chain. `KEEP` could ignore a wake-up when a worker had already passed its drain step. Leave unrelated scheduling unchanged. |
| 4 — latency | Keep-server writes use a short Room transaction, not the network lock. Query the two possible resolution paths, not the contents of the whole outbox. The next choice need not wait for a status scan or remote refresh. |
| 5 — connection isolation | At commit, check the same active connection and credential epoch under the lifecycle lock. Duplicate detection, mapping and request creation are in the same transaction. Sending still checks realm and credentials. |
| 6 — interaction | Put client and server actions on the row. Keep exact values behind an optional comparison rather than showing note bodies by default. Keep a confirmation for permanent deletion. Show action errors, not a generic refresh error. Disable only the affected choice while recording. |
| 7 — observation | Compare status **and rows** after reading them from one Room snapshot. Keep the last good display on read failure and allow Refresh to restart observation. |
| 8 — regression evidence | Cover a retired parent apply with three child conflicts, one discard per ID, equal-count row replacement, explicit deletion-date differences and the revision guard on an explicit client text choice. Verify reconnect delivery against a server, not merely enqueue. |

## Reproduction and acceptance

An isolated Android emulator and a disposable Nodus server reproduced the problem with the 1.6.1 source. Starting with one conflict on an already-trashed note, three taps on **Use proposed change** left four pending conflicts on the same note. The server still had the note in Trash.

An in-place upgrade of that test app closed all four conflicts without moving the note. In two separate title conflicts, choosing the client title on one and the server title on the other produced those exact titles on the server. The app then showed **Up to date**. With the fixture disconnected, the local discard request was observable in Room within 76 ms of submitting the choice in that single run. That measurement is not a delivery time or a device-wide performance guarantee.

After review fixes, we repeated the 1.6.1 → 1.6.2 upgrade in a separate emulator package using a fixture-only TLS certificate. The server went from one redundant Trash conflict to four on the old build, then from four pending to four discarded on the new one; the note stayed in Trash. With two different title conflicts, one tap while disconnected saved the server choice; another tap after reconnection chose the other client title. Without manually refreshing the list, the server recorded both decisions, review emptied, and Sync settings showed **Up to date**. No owner data or production services were used.
