# PhoneMesh product requirements and completion gates

This is the working acceptance list for the native PhoneMesh application. It distinguishes user requirements from implementation status. A design or test does not make a feature complete.

## Product purpose
PhoneMesh began as a private SOS system and is intended to provide real phone-to-phone, offline-capable communication with automatic store-and-forward relaying. It must be symmetrical: two users without cellular service must be able to discover, introduce, address, receive from, and relay for one another without either person operating routing hashes.

This is a real-world system, not a simulation. No release claim may be based only on unit tests.

## Architecture constraints
- Native Android implementation.
- Google Nearby Connections is the selected Google peer-to-peer transport.
- Android Wi-Fi Aware is a separate native transport, not a synonym or fallback name for Nearby Connections.
- Wi-Fi Aware discovery follow-up messages are small and unreliable; voice data requires an actual data path or another capable connected transport.
- Keep the transport-independent PhoneMesh packet/router core. Do not reintroduce RP13/RP14 codecs, frames, bridges, adapters, or compatibility paths.
- Relays forward automatically when a packet arrives; users should not manually trigger each hop.
- Never claim an untested radio or path works.

## Communication and voice
- Voice notes are the primary communication experience. Text is not the milestone priority.
- Record OGG/Opus, mono, 16 kHz, approximately 10 kbps; target up to 15 seconds.
- The complete bundle is limited to 32,768 bytes, including all PhoneMesh and voice-envelope overhead.
- No more than 32,768 bytes may be transmitted in any rolling 20-second window, aggregated across transports and destination copies.
- Voice notes must be stored and forwarded through intermediate phones.
- Recipient must be able to reassemble, store, and play the note.
- Delivery status must distinguish queued, transmitted, relayed, delivered, and failed; transport submission is not delivery confirmation.
- Durable queue, retry/acknowledgement behavior, duplicate suppression, and expiry are required.

## Identity, contact introduction, and privacy
- First contact must exchange the artifacts required for both users to communicate symmetrically, including when neither has phone service or a phone number is known.
- Identity artifacts must be shareable by QR/NFC and through nearby introduction.
- A routing identifier/hash must be generated and managed automatically; ordinary users must not be asked to enter or operate hashes.
- Peer identity must be cryptographically verified. Transport authentication tokens are not a substitute.
- Private voice and SOS payloads require end-to-end authenticated encryption.
- Relays should not learn communicating users' real identities or private payload content beyond what routing requires.
- Key rotation, revocation, replay protection, and recovery need explicit behavior.

## Store, retention, and offline alerts
- General messages, contact artifacts, and relay/outbox data expire after a configurable 12- or 24-hour policy.
- Voicemails expire after seven days.
- Received voicemail should create an unobtrusive local sound alert when the phone has no validated internet/cellular network; a local mesh radio connection may still be active.
- Retention must be enforced on startup and during normal operation, not only when the user opens a screen.

## SOS behavior and safety
- SOS must be discreet and integrated into a normal-looking interface; no oversized emergency button.
- Provide a clear 911 dialer fallback. The app must not claim it can contact emergency services when only an offline mesh is available.
- SOS messages must be authenticated, replay-protected, rate-limited, hop-limited, and routed only to the intended contact/group policy.
- Location is opt-in per SOS and must not be broadcast in plaintext.
- The app must distinguish mesh relay from delivery to a person or emergency service.

## App experience
- Calm, lightweight native UI.
- First-run setup and a short tutorial.
- Automatic identity/node initialization.
- Shareable contact/piconet creation.
- Editable appearance: Venice Sand default, Boardwalk Dusk, Pacific Sage, and a user-selected accent color.
- Voicemail box with playback and expiry information.
- A persistent background-capable mesh service with clear Android permission and battery behavior.

## Current implementation snapshot
Verified in source at branch feature/complete-phone-mesh, commit f0d5327fb35d6ea0cf0026453323c6ca01d60b8e:
- Native OGG/Opus recording and playback classes have been added.
- Voice-note envelopes are constrained so the complete PhoneMesh packet is at most 32 KiB.
- A local SQLite voicemail store with seven-day expiry has been added.
- The launcher has a hold-to-record voice-note screen and incoming voicemail list.
- A shared rolling-window TX budget has been added to the router and charged using each transport's estimated fanout.
- Existing Nearby Connections and Wi-Fi Aware adapters remain separate; Wi-Fi Aware follow-up messaging remains unsuitable for voice payloads.

Not yet implemented or not yet verified:
- Build/test/lint/APK result for this commit is pending CI.
- Physical voice transfer across two phones and automatic A-to-B-to-C relay has not been run.
- End-to-end encryption and authenticated peer identity are not integrated.
- First-contact identity artifact exchange, QR/NFC generation and ingestion, and contact authorization are not integrated.
- Durable outbound queue, final-recipient acknowledgements, retries, and multi-hop delivery receipts are not integrated.
- 12/24-hour expiry for non-voicemail records is not integrated.
- Background foreground-service lifecycle and reliable operation with the UI closed are not integrated.
- SOS workflow, signature verification, discreet 911 fallback, and location privacy are not integrated.
- Editable skins, first-run tutorial, and automatic identity setup are not integrated.
- Wi-Fi Aware high-throughput data-path/socket support is not integrated.
- Real radio/world tests remain mandatory.

## Release acceptance gates
1. Two physical Android phones discover and connect using Nearby Connections with no cellular service.
2. Both phones introduce and verify contacts symmetrically without phone numbers, using QR and nearby exchange.
3. A recorded Opus note is delivered, stored, and played on the other phone.
4. Three phones demonstrate A-to-B-to-C delivery with A-C direct connectivity disabled; B relays automatically.
5. Packet captures/logs prove the 32 KiB bundle cap and aggregate 32 KiB/20-second rolling TX cap, counting each destination copy across all transports.
6. Repeat with radio interruption, app backgrounding, process restart, queue persistence, retry, deduplication, and expiry.
7. Verify encrypted payload confidentiality, signature validation, replay rejection, contact revocation, and SOS authorization.
8. Wi-Fi Aware must pass its own independent physical test; it is not inferred from Nearby success.
9. Keep raw logs, device models/OS versions, timestamps, packet hashes, and build SHA-256 with every world-test result.
10. Do not describe PhoneMesh as an emergency-service replacement or production-safe until the safety and field-validation gates are passed.