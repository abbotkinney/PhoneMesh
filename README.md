# PhoneMesh

Native Android private voice-note and SOS mesh. Voice notes are the primary communication path. Google Nearby Connections and Android Wi-Fi Aware are separate native peer transports.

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
- Google Nearby Connections byte transport.
- Wi-Fi Aware discovery/follow-up plus an in-band IPv6 TCP data-path implementation for voice-sized packets. The Wi-Fi Aware path uses an open link protected by PhoneMesh end-to-end encryption.

## Build

From android-launcher/:

    gradle testDebugUnitTest
    gradle lintDebug
    gradle assembleDebug

CI has passed unit tests and lint on the foreground-service branch; APK assembly is still running. The new Wi-Fi Aware data-path source requires its own CI run. Unit tests, lint, and APK assembly do not establish real radio delivery. The TX budget counts PhoneMesh packet bytes per destination copy; it does not measure hidden SDK, link-layer, or radio retransmission overhead.

## Still required before calling the app complete

- CI must pass on the latest branch head.
- Physical two-phone voice delivery over Nearby Connections.
- Independent physical Wi-Fi Aware data-path test.
- Three-phone A-to-B-to-C relay test with the direct A-to-C path disabled.
- Radio interruption, restart, queue persistence, retry, expiry, and 32 KiB/20-second traffic-budget tests on real devices.
- Verify foreground service start/stop behavior, notification permission behavior, Android background restrictions, battery use, and process restart on physical phones.
- Key rotation/recovery and independent security review.
- Full SOS safety validation. The 911 action only opens the Android dialer; PhoneMesh does not dispatch to emergency services.

See PRODUCT_REQUIREMENTS.md for the acceptance checklist and the distinction between source implementation and verified real-world behavior.