# PhoneMesh physical-device validation gate

This repository's GitHub Actions job runs JVM unit tests and builds a debug APK. It does not prove radio interoperability. A release candidate must not be marked transport-ready until the following evidence is attached to the exact tested commit.

## Required test topology

Use two physical Android phones (A and B), with a third phone (C) for multi-hop tests. Record Android build, device model, app version, commit SHA, radio permissions, and test timestamp. Do not use emulator results as substitutes for radio tests.

## Required cases

| Area | Procedure | Pass condition | Evidence |
|---|---|---|---|
| BLE discovery | A and B advertise/scan with app foreground and background | Each sees the other; no fabricated peer identity | Both device logs |
| BLE admission | Send valid, unknown-key, bad-signature, and replayed peer traffic | Only valid, non-replayed authenticated traffic is admitted | Key IDs, rejection reasons, test logs |
| BLE delivery | Exchange valid 13-byte RP13 frames in both directions | Byte-exact payload delivery; malformed lengths rejected | Frame capture and logs |
| USB CDC | Connect supported CDC device; disconnect/reconnect during traffic | USB starts and recovers independently of BLE | USB attach, detach, and transfer logs |
| Wi-Fi Aware | Discover, establish data path, exchange frames in both directions | Bidirectional RP13 delivery through a common transport API | Aware session and frame logs |
| MNP flood | A-B-C piconet with duplicate and expired frames | Hop budget decremented once per forward; duplicates/expired frames dropped | Per-node ledger and queue records |
| MNP direct unicast | Route A to C through B | Only selected next hop receives forwarded frame | Topology snapshot and packet trace |
| Store-carry-forward | Disconnect B, enqueue, reconnect | Durable queued frame delivered once before expiry | Persistent queue before/after |
| Reverse ACK | Deliver data and return matching ACK over reverse route | ACK matched to original message and route | Correlated message IDs |
| Resource transfer | Transfer content over supported transports | CID computed from received bytes; incomplete/corrupt data never forwarded | Source/destination CID and byte count |
| Voice | Record on A, deliver to B, interrupt/resume, play | Durable transfer resumes; final bytes/hash match; playback succeeds | Transfer state and hash |
| Topology | Vary direct, relayed, unknown, GPS and non-GPS peers | Only reported edges drawn; unknown connectivity remains unknown | Map snapshot and screenshot |
| Health | Disable each radio independently while service remains up | Health reports each adapter's actual state and failure reason | Health JSON for each state |

## Release gate

- Every case must be run on physical hardware for the release candidate.
- Attach raw logs and the exact tested commit SHA.
- A skipped, unavailable, or unexecuted case is **NOT VERIFIED**, never PASS.
- Any authentication, frame-integrity, resource-integrity, or routing-policy failure blocks release.
- CI success means only that the CI checks in that workflow passed; it does not waive this gate.

## Current status

No physical-device execution evidence is present in this repository snapshot. All cases above remain **NOT VERIFIED** until evidence is committed or attached to the release record.
