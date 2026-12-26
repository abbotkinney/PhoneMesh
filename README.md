# PhoneMesh

Native Android private voice-note and SOS mesh. Voice notes are the primary communication path. Google Nearby Connections is the primary peer transport; Android Wi-Fi Aware remains a separate discovery/follow-up transport.

## Current development branch

feature/complete-phone-mesh — PR #11. This is active implementation work, not a production release.

## Implemented in source

- Native OGG/Opus recording and playback: mono, 16 kHz, approximately 10 kbps, up to 15 seconds.
- Per-contact encrypted voice-note packets using X25519, HKDF-SHA256, ChaCha20-Poly1305, and Ed25519 sender signatures.
- Signed contact identity cards, automatic identity initialization, QR join URI, Android deep-link ingestion, nearby contact-card exchange, and safety-code approval.
- Contact revocation from the contact list.
- AES-GCM protection for identity private keys and locally stored voicemail audio using Android Keystore.
- Seven-day voicemail retention, playback, deletion, and an offline-receipt chime when there is no validated network.
- SQLite store-and-forward queue, retry scheduling, signed final-recipient delivery receipts, 24-hour ordinary queue expiry, and 12-hour SOS queue expiry.
- Private encrypted SOS packets to selected trusted contacts, persistent replay tracking, a small 911 dialer fallback, and higher queue priority.
- Rolling 32 KiB / 20-second PhoneMesh payload budget charged before each destination copy across attached transports.
- 30-second native heartbeat packets to keep idle peer paths active.
- First-run tutorial, Venice Sand / Boardwalk Dusk / Pacific Sage themes, custom accent color, and an Android Home launcher intent.
- Foreground service owns the mesh runtime and durable queue so the Activity can close without intentionally shutting down relaying.
- Native Google Nearby Connections and a separate Wi-Fi Aware adapter. Wi-Fi Aware follow-up payload limits are enforced; it is not currently used to carry voice audio.

## Build

From android-launcher/:

    gradle testDebugUnitTest
    gradle lintDebug
    gradle assembleDebug

CI on an earlier implementation head passed all three gates. Re-run CI on the latest head before calling the current source build-verified. Unit tests, lint, and APK assembly do not establish real radio delivery. The TX budget counts PhoneMesh packet bytes per destination copy; it does not measure hidden SDK, link-layer, or radio retransmission overhead.

## Still required before calling the app complete

- CI must pass on the latest branch head.
- Physical two-phone voice delivery and three-phone A-to-B-to-C relay tests with the direct A-to-C path disabled.
- Independent physical Wi-Fi Aware test; current Wi-Fi Aware adapter is only discovery/follow-up and cannot carry voice-sized payloads.
- Radio interruption, restart, queue persistence, retry, expiry, and 32 KiB/20-second traffic-budget tests on real devices.
- Verify foreground service start/stop behavior, notification permission behavior, Android background restrictions, battery use, and process restart on physical phones.
- Key rotation/recovery and independent security review.
- Full SOS safety validation. The 911 action only opens the Android dialer; PhoneMesh does not dispatch to emergency services.

See PRODUCT_REQUIREMENTS.md for the acceptance checklist and the distinction between source implementation and verified real-world behavior.