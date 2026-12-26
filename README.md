# PhoneMesh

PhoneMesh is a native Android private-communication and store-and-forward mesh project. Voice notes are the primary communication path. Phones should discover nearby peers, exchange verified contact artifacts, and relay encrypted bundles automatically across intermediate phones.

## Current branch

The active implementation work is on feature/complete-phone-mesh (PR #11). It is based on the native Google Nearby Connections transport branch and keeps Wi-Fi Aware as a separate transport.

## Current implementation

- Fixed 16-byte PhoneMesh preamble with TTL, hop count, packet type, packet ID, payload length, and flags.
- Transport-independent router with local delivery, bounded duplicate suppression, TTL/hop forwarding, and per-transport send results.
- Google Nearby Connections adapter for connected peer byte transfers.
- Separate Android Wi-Fi Aware discovery/follow-up adapter. Its follow-up messages are small and unreliable; it is not currently a voice-data path.
- Native OGG/Opus recorder configured for mono 16 kHz / 10 kbps, 15-second maximum.
- Voice-note envelope bounded so the complete PhoneMesh packet does not exceed 32 KiB.
- Local SQLite voicemail store with seven-day expiry.
- Voice-note playback and a hold-to-record native launcher UI.
- Shared rolling 32 KiB / 20-second transmit budget charged across router egress using each transport's estimated destination fanout.

## Build and verification

From android-launcher/:

    gradle testDebugUnitTest
    gradle lintDebug
    gradle assembleDebug

Passing unit tests or producing an APK does not prove radio interoperability or real multi-hop delivery. See PRODUCT_REQUIREMENTS.md for the full acceptance checklist and current gaps.

## Important limitations

This branch is not a production emergency communication system. Peer identity verification, end-to-end encryption, QR/NFC introduction, durable outbound delivery acknowledgements/retries, background service operation, complete SOS workflow, editable skins, first-run tutorial, Wi-Fi Aware data path, and physical two-/three-phone verification remain unfinished. A successful Nearby send submission is not a recipient delivery acknowledgement.