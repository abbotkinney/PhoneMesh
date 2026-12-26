# PhoneMesh requirements and acceptance gates

## Product purpose
PhoneMesh began as a private SOS system and is intended to provide real phone-to-phone, offline-capable communication with automatic store-and-forward relaying. Voice notes are the primary user communication. A person should not need to know routing hashes or understand hop management.

## Architecture constraints
- Native Android.
- Google Nearby Connections is one native peer transport.
- Wi-Fi Aware is a separate native peer transport with NAN discovery/follow-up and an IPv6 TCP data path. It is not a synonym for Nearby.
- Relays forward automatically. No manual per-hop action.
- Keep the transport-independent PhoneMesh packet/router. Do not reintroduce RP13/RP14 frames, codecs, bridges, adapters, or compatibility dependencies.
- Do not call unit tests a world test.

## Voice and traffic
- OGG/Opus mono, 16 kHz, approximately 10 kbps, up to 15 seconds.
- Complete PhoneMesh packet bundle maximum: 32,768 bytes.
- Maximum PhoneMesh payload transmitted per rolling 20-second window: 32,768 bytes, counting each destination copy across attached transports. Charges are persisted so service/process restarts do not reset the budget.
- The implementation measures PhoneMesh packet bytes at transport send boundaries; underlying Google/Android SDK overhead and radio retransmissions are not exposed by those APIs and are not included in that counter.
- Recipient must authenticate, decrypt, store, and play the note.
- Outbox must persist, retry, and clear only on a verified final-recipient acknowledgement.
- Small heartbeat packets are sent every 30 seconds to reduce idle-peer disconnects.

## Identity and privacy
- Each install creates Ed25519 signing and X25519 exchange keys.
- Contact artifacts bind alias, public keys, and node hash under an Ed25519 signature.
- QR and nearby introduction are supported. Nearby introductions remain pending until the user approves after comparing the safety code.
- Trusted contacts can be removed/revoked locally. Revocation cancels queued outbound messages and ACKs for that contact while preserving opaque relay traffic.
- Voice and SOS payloads are encrypted per recipient with X25519, HKDF-SHA256, ChaCha20-Poly1305, and Ed25519 signatures.
- Identity private keys and local voicemail audio are encrypted with Android Keystore AES-GCM.
- Wi-Fi Aware data paths are open at the link layer; PhoneMesh voice/SOS payloads remain end-to-end encrypted at the application layer.
- Manual local key rotation is implemented. Remote revocation propagation, recovery, and independent security review remain required.

## Queue and retention
- Ordinary outbox/relay/ack queue entries expire after 24 hours.
- SOS queue entries expire after 12 hours.
- Voicemail audio expires after seven days.
- Queue retries after transport failure and retries accepted outbound packets until a signed final-recipient receipt arrives.
- SOS replay IDs are persisted for the 12-hour SOS retention window.
- A foreground service owns transports and the durable queue independently of the Activity. Physical background/process-restart verification remains required.

## Diagnostics and world tests
- Diagnostics can isolate Google Nearby Connections from Wi-Fi Aware by enabling one and disabling the other.
- Payload-free logs record run ID, node hash, packet ID/type, TTL, hop count, byte count, transport, result, and SHA-256 hash.
- tx_copy and relay_tx_copy entries are recorded immediately after the shared traffic budget charges a destination copy. Their timestamps and byte counts are the evidence for rolling-window checks.
- WORLD_TEST_PLAN.md defines required physical two-phone, three-phone, isolated Wi-Fi Aware, traffic-budget, restart/retry, and SOS tests.
- Every physical test remains NOT RUN until actual phones produce and retain logs.

## SOS
- SOS is a small, ordinary UI action, not an oversized emergency button.
- SOS is encrypted separately for selected trusted contacts and forwarded as opaque payload by relays.
- A 911 action opens the Android dialer; it does not auto-call and PhoneMesh does not deliver messages to emergency services.
- SOS must not be marketed as an emergency-service replacement.

## User experience
- First-run tutorial and automatic node identity initialization.
- Contact QR sharing and automatic nearby contact-card exchange.
- User-selectable recipients for voice notes and SOS.
- Seven-day voicemail box with playback and deletion.
- Built-in Venice Sand, Boardwalk Dusk, Pacific Sage themes and editable accent color.
- Activity is available from the Android launcher and can be selected as the Home app.

## Remaining completion gates
1. Pass unit tests, lint, and debug APK assembly on the latest commit.
2. Run the physical two-phone Nearby voice test and independently run the two-phone Wi-Fi Aware data-path test.
3. Run the three-phone A-to-B-to-C voice relay test with direct A-to-C connectivity unavailable.
4. Run the rolling 32 KiB/20-second budget test from per-copy diagnostic timestamps.
5. Test interruption/recovery, queue persistence, retransmission, duplicate handling, retention, SOS replay rejection, foreground service operation, and process restart.
6. Complete key rotation/revocation/recovery, permission/background/battery testing, and independent security review.
7. Preserve raw logs, phone models, Android versions, timestamps, packet hashes, and APK hashes for every world-test run.
