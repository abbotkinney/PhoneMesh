# PhoneMesh

Native Android private voice-note and SOS mesh. Voice notes are the primary communication path. Google Nearby Connections is the primary peer transport; Android Wi-Fi Aware remains a separate discovery/follow-up transport.

## Current development branch

feature/complete-phone-mesh — PR #11. This is active implementation work, not a production release.

## Implemented in the current branch source

- Native OGG/Opus recording and playback: mono, 16 kHz, approximately 10 kbps, up to 15 seconds.
- Encrypted recipient-addressed voice-note packets using X25519 key agreement, HKDF-SHA256, ChaCha20-Poly1305, and Ed25519 sender signatures.
- Signed contact identity cards, automatic identity initialization, QR join URI, Android deep-link ingestion, and nearby contact-card exchange.
- Contact approval with a short safety-code check before trusting nearby introductions.
- AES-GCM protection for identity private keys and locally stored voicemail audio using Android Keystore.
- Seven-day voicemail retention, playback, deletion, and an offline-receipt chime when there is no validated network.
- SQLite store-and-forward queue, retry scheduling, signed final-recipient delivery receipts, 24-hour ordinary queue expiry, and 12-hour SOS queue expiry.
- Private, encrypted SOS packets to selected trusted contacts, with signed identity verification, persistent SOS replay tracking, and a small 911 dialer fallback.
- Rolling 32 KiB / 20-second PhoneMesh payload budget charged before each destination copy across the native transports.
- First-run tutorial and three built-in appearance themes plus a custom accent color.
- Native Google Nearby Connections and a separate Wi-Fi Aware adapter. Wi-Fi Aware follow-up payload limits are enforced; it is not currently used to carry voice audio.

## Build

From android-launcher/:

    gradle testDebugUnitTest
    gradle lintDebug
    gradle assembleDebug

Unit tests, lint, and APK assembly do not establish real radio delivery. The TX budget counts PhoneMesh packet bytes per destination copy; it does not claim to measure hidden SDK, link-layer, or radio retransmission overhead.

## Still required before calling the app complete

- CI must pass on the latest branch head.
- A foreground service must own the mesh runtime so relaying and the durable queue continue when the UI is closed or the activity is recreated.
- Physical two-phone voice delivery and three-phone A-to-B-to-C relay tests with the direct A-to-C path disabled.
- Independent physical Wi-Fi Aware test; current Wi-Fi Aware adapter is discovery/follow-up only and cannot carry voice-sized payloads.
- Radio interruption, restart, queue persistence, retry, expiry, and 32 KiB/20-second traffic-budget tests on real devices.
- Key rotation/revocation/recovery and broader security review.
- Full SOS safety validation. The 911 action only opens the Android dialer; PhoneMesh does not dispatch to emergency services.

See PRODUCT_REQUIREMENTS.md for the full acceptance checklist and the distinction between implemented source and verified real-world behavior.