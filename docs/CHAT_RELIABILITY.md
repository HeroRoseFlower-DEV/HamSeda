# Chat reliability and attachments (stage 3)

This stage keeps the app's two-phone, offline-only model. There is no account,
relay, cloud endpoint, or third-party file service. Message text and file
attachments use the existing authenticated one-to-one session.

## Durable delivery and manual retry

- A message row and its outbox row are written in one Room transaction.
- Text retains the existing bounded exponential retry policy.
- Attachments are copied into app-private storage before the outbox transaction.
  The database stores metadata and a local-only path; that path is never put
  on the wire.
- A failed outgoing row may be explicitly reopened. Retry retains its original
  message UUID and sender sequence, resets the attempt budget, and reuses the
  same private attachment bytes. This makes a late ACK or receiver-side
  duplicate harmless.
- Retrying an attachment is refused if its private source file no longer
  exists or exceeds the protocol size bound.

## Bounded conversation history

The live Room query observes only the newest 50 rows for the open conversation.
Older rows are fetched in 50-row keyset pages ordered by (createdAt, id).
The cursor is exclusive and uses a matching composite index; this avoids
unbounded list materialization and large SQL OFFSET scans. The UI merges loaded
pages by stable message ID and preserves chronological ordering.

## File transfer lifecycle

1. The Android document picker grants a temporary content URI.
2. HamSeda copies the source into its private filesDir/attachments/outgoing
   directory, enforces the 2 MiB limit while streaming, sanitizes the display
   name and MIME type, and computes SHA-256.
3. The sender persists the message plus outbox row, then sends one metadata
   frame followed by bounded data chunks. It pauses when the existing outbound
   queue is nearly full so control/audio traffic can continue to drain.
4. The receiver checks the peer/session-bound UUID, declared length, chunk
   count, exact per-chunk lengths, and the 2 MiB ceiling. It stages at most two
   active transfers in private files.
5. The receiver hashes the exact final bytes, compares SHA-256 in constant
   time, promotes the staging file, and inserts the incoming message row.
   Only then does it send MSG_ACK.
6. If the ACK is lost, the sender retries with the same UUID. An already
   persisted receiver row is re-ACKed without creating another attachment.

Partial transfers have a 15-minute inactivity lifetime and are removed on
session teardown. Expired .part files left by process death are pruned on the
next engine startup. A missing or corrupt source file cannot be silently sent.

## Wire compatibility and limits

The attachment message types are added in protocol v6. All frames continue to
be sealed with the established AES-256-GCM control-session keys. The protocol
rejects unknown versions, so both phones must run a v6 build for text, voice,
and attachment sessions. A v5 peer is not compatible with v6.

- Max file size: 2 MiB.
- Chunk data: 3,976 bytes per frame.
- Maximum chunks: 528.
- In-flight receives: 2 per session.
- Partial receive expiry: 15 minutes.
- Sender retries use the original message ID and a longer 60-second retry
  interval after a full attachment pass.

The metadata contains a filename and MIME type, not a filesystem path. The
receiver's completed file remains app-private. Opening it uses a non-exported
FileProvider scoped only to the attachments directory and grants the selected
viewer temporary read access.

## Validation status and two-phone test matrix

Automated source tests cover attachment metadata/chunk codec bounds,
Room retry identity and keyset pagination, and the Room v1-to-v3 migration.
CI compiles instrumented tests. A successful CI build is not evidence that
real radios, file providers, or power-loss recovery have been tested on
physical devices.

Before release, run these checks on two real phones:

| Test | Expected result |
|---|---|
| Android 8 / API 26 ↔ Android 8 / API 26 | Text and small attachments transfer over the supported common transport. |
| Android 8 ↔ current Android | Same v6 handshake, text and attachment behavior. |
| Wi-Fi Direct and Bluetooth Classic | Attachments arrive byte-for-byte; audio/PTT remains responsive during transfer. |
| 0-byte and >2 MiB source | Empty file rejected; oversized file rejected before outbox insertion. |
| 1 byte, exactly 3,976 bytes, chunk boundary ±1, and 2 MiB | All allowed sizes arrive with correct digest. |
| Disconnect mid-transfer | No incomplete message or ACK; reconnect restarts the full transfer from chunk zero using the same message ID. |
| Kill receiver during transfer | Staging file is eventually pruned; retry recreates a valid receive. |
| Drop/delay ACK after successful receive | Sender retries; receiver re-ACKs with one chat row and one file. |
| Corrupt chunk / metadata length / hash | Transfer is rejected and no attachment message is acknowledged. |
| Retry a FAILED text and attachment | Same message identity is reused; no duplicate chat item is created. |
| More than 150 messages | Older pages load without duplicates or missing rows; scroll remains stable. |
| File opening | PDF/image/document opens through the system viewer; no storage permission is requested. |
| Process death / reboot | Outgoing attachment bytes and outbox row remain available for retry. |

Record Android version, device models, transport, file size, transfer duration,
whether voice was active, and diagnostics for every real-device run.
