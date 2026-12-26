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
- Maximum PhoneMesh payload transmitted per rolling 20-second window: 32,768 bytes, counting each destination copy across attached transports.
- The implementation measures PhoneMesh packet bytes at transport send boundaries; underlying Google/Android SDK overhead and radio retransmissions are not exposed by those APIs and are not included in that counter.
- Recipient must authenticate, decrypt, store, and play the note.
- Outbox must persist, retry, and clear only on a verified final-recipient acknowledgement.
- Small heartbeat packets are sent every 30 seconds to reduce idle-peer disconnects.

## Identity and privacy
- Each install creates Ed25519 signing and X25519 exchange keys.
- Contact artifacts bind alias, public keys, and node hash under an Ed25519 signature.
- QR and nearby introduction are supported. Nearby introductions remain pending until the user approves after comparing the safety code.
- Trusted contacts can be removed/revoked locally.
- Voice and SOS payloads are encrypted per recipient with X25519, HKDF-SHA256, ChaCha20-Poly1305, and Ed25519 signatures.
- Identity private keys and local voicemail audio are encrypted with Android Keystore AES-GCM.
- Wi-Fi Aware data paths are currently open at the link layer; PhoneMesh voice/SOS payloads remain end-to-end encrypted at the application layer.
- Key rotation, remote revocation propagation, recovery, and independent security review remain required.

## Queue and retention
- Ordinary outbox/relay/ack queue entries expire after 24 hours.
- SOS queue entries expire after 12 hours.
- Voicemail audio expires after seven days.
- Queue retries after transport failure and retries accepted outbound packets until a signed final-recipient receipt arrives.
- SOS replay IDs are persisted for the 12-hour SOS retention window.
- A foreground service owns transports and the durable queue independently of the Activity. Physical background/process-restart verification remains required.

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

## Current source implementation status
Source on feature/complete-phone-mesh includes the items above except the items explicitly listed as remaining. The Wi-Fi Aware data-path implementation is new source and must pass CI and physical device tests before it is considered operational. Even after CI passes, no physical radio or multi-hop claim is valid until device tests are run.

## Remaining completion gates
1. Pass unit tests, lint, and debug APK assembly on the latest commit.
2. Test two physical Android phones with cellular service disabled: Nearby discovery, QR pairing, trust approval, voice recording, encrypted delivery, playback, and signed receipt.
3. Independently test Wi-Fi Aware data-path setup and voice transfer between two physical devices.
4. Test three physical phones A-to-B-to-C with direct A-to-C connectivity disabled. Verify B automatically relays and C plays the voice note.
5. Test interruption/recovery, queue persistence, retransmission, duplicate handling, retention, SOS replay rejection, foreground service operation, and process restart.
6. Capture packet logs and verify the 32 KiB complete-bundle cap and rolling 32 KiB/20-second PhoneMesh payload budget across destination copies.
7. Complete key rotation/revocation/recovery, permission/background/battery testing, and independent security review.
8. Preserve raw logs, phone models, Android versions, timestamps, packet hashes, and APK hashes for every world-test run.