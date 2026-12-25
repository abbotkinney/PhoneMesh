# PhoneMesh hop-forwarding status

This document records the implementation boundary for the Android PhoneMesh hop adapter. It does not redefine RP13 or authorize a new wire profile.

## Wire facts in this repository

- RP13 v1 is the existing 13-byte frame.
- `Rp13MnpContract` currently accepts a 14-byte experimental form: the unchanged 13-byte RP13 frame followed by one MNP bridge byte.
- That bridge byte is defined as: 4-bit remaining-hop count, 1-bit SOS priority, 1-bit resource-blob flag, and 2-bit hop class.
- There is no separate byte-sequence preamble in the inspected Android contract. The bridge byte is a suffix, not a prefix.
- The pinned RP13 source's `lweb/map/MNP-ADAPTER.md` defines MNP v1 as the `lweb.mnp/1` semantic interchange adapter, explicitly not a binary RP13 profile. It says the adapter does not define an MNP binary/network transport. Therefore the PhoneMesh 14-byte form must remain identified as experimental until the wire contract is reconciled with the pinned RP13 architecture. Do not describe it as canonical RP13.

## Implemented in the Android repair branch

- Strict 13/14-byte length admission.
- RP13 core extraction without modifying its 13 bytes.
- MNP bridge bit-field encode/decode.
- Hop-budget decrement on the forwarded copy.
- Duplicate ledger and atomic ledger-plus-fanout queue insertion.
- Resource-bearing frame admission fails closed unless the authoritative resolver returns a CID and the local blob store verifies that CID.
- Persistent SQLite forwarding queue.
- BLE sender now waits for the remote GATT write response.
- BLE receiver now sends that response only after its local RP13/MNP admission path finishes. This is hop-by-hop receiver admission confirmation, not end-to-end destination delivery.
- Failed BLE attempts remain in SQLite, increment an attempt counter, and use bounded exponential retry delay.
- Queued frames expire; hop-created queue entries inherit the hop-ledger expiry.

## Deliberately not claimed as complete

1. **Direct unicast:** no verified destination-to-next-hop route is supplied to the Android router. The current router must not guess a destination or flood a unicast packet.
2. **Store-carry-forward:** persistent queue retention and retry are implemented for already selected next-hop peers. Destination-aware deferred routing and peer recontact scheduling are not complete.
3. **Reverse ACK:** BLE GATT write response confirms local admission at the next phone. It is not an MNP reverse-ACK frame and does not prove final destination delivery. The current 14-byte contract has no message identifier or acknowledgement payload for an end-to-end reverse ACK.
4. **Topology-driven routing:** PhoneMesh currently selects directly connected BLE peers for the local flood class. The pinned topology's MNP-imported relationships are discovery-only and not authorized/routable; no trusted route-selection handoff is wired into this Android router.
5. **Peer authentication:** Ed25519 key and replay-nonce helpers exist in the SQLite store, but the active BLE ingress does not yet require a verified signed peer envelope before relay.
6. **General resource routing:** verified CID handoff is currently limited to the implemented FAX publication path, not arbitrary resource-bearing RP13 events.
7. **Preamble reconciliation:** no independent preamble parser or byte-level preamble definition is present in this Android package. Do not invent one.

## Required completion gates

- Reconcile the 14-byte experimental bridge with the pinned RP13 MNP semantic-adapter contract before calling the wire format final.
- Supply an authenticated topology route API that returns a verified next hop and destination semantics.
- Define the message correlation and acknowledgement semantics for end-to-end reverse ACK without silently changing RP13 bytes.
- Implement destination-aware store-carry-forward and expiry/recovery tests.
- Enforce peer authentication before queue insertion or relay.
- Add deterministic multi-hop tests (A→B→C), duplicate/replay tests, disconnect/reconnect retry tests, expiry tests, and physical two-/three-phone validation.
- Do not call the feature complete until those gates pass.
