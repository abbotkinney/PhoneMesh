# PhoneMesh

Native Android private voice-note and SOS mesh. Voice notes are the primary communication path. Google Nearby Connections and Android Wi-Fi Aware are separate native peer transports.

## Current development branch

feature/complete-phone-mesh — PR #11. This is active implementation work, not a production release.

## Implemented in source

- Native OGG/Opus recording and playback: mono, 16 kHz, approximately 10 kbps, up to 15 seconds.
- Per-contact encrypted voice-note packets using X25519, HKDF-SHA256, ChaCha20-Poly1305, and Ed25519 sender signatures.
- Signed contact identity cards, automatic identity initialization, QR join URI, Android deep-link ingestion, nearby contact-card exchange, and safety-code approval.
- Contact revocation from the contact list; revoking a contact cancels queued outbound messages and acknowledgements while preserving opaque relay traffic.
- AES-GCM protection for identity private keys and locally stored voicemail audio using Android Keystore.
- Seven-day voicemail retention, playback, deletion, and an offline-receipt chime when there is no validated network.
- SQLite store-and-forward queue, retry scheduling, signed final-recipient delivery receipts, 24-hour ordinary queue expiry, and 12-hour SOS queue expiry.
- Private encrypted SOS packets to selected trusted contacts, persistent replay tracking, a small 911 dialer fallback, and higher queue priority.
- Persistent rolling 32 KiB / 20-second PhoneMesh payload budget charged before each destination copy across attached transports, including after service/process restarts.
- 30-second native heartbeat packets to keep idle peer paths active.
- First-run tutorial, Venice Sand / Boardwalk Dusk / Pacific Sage themes, custom accent color, and an Android Home launcher intent.
- Foreground service owns the mesh runtime and durable queue so the Activity can close without intentionally shutting down relaying.
- Google Nearby Connections byte transport.
- Wi-Fi Aware discovery/follow-up plus an IPv6 TCP data path for voice-sized packets. Voice/SOS payloads remain end-to-end encrypted.
- Diagnostics / world-test panel: independently enable/disable each transport, inspect node/run IDs and queue depth, and export payload-free packet logs with SHA-256 hashes and per-destination budget-charge events.

## Build

From android-launcher/:

    gradle testDebugUnitTest
    gradle lintDebug
    gradle assembleDebug

Earlier source heads passed unit tests, lint, and APK assembly. The latest diagnostics and Wi-Fi Aware data-path changes require CI on the current head. Build success does not establish real radio delivery. The TX budget counts PhoneMesh packet bytes per destination copy; it does not measure hidden SDK, link-layer, or radio retransmission overhead.

## Physical acceptance

WORLD_TEST_PLAN.md contains the two-phone Nearby voice test, isolated Wi-Fi Aware voice test, three-phone A-to-B-to-C relay test, 32 KiB/20-second budget test, restart/retry tests, and private SOS test. All physical tests remain NOT RUN until performed on actual phones and evidence logs are attached.

Remaining: physical radio tests, remote key-revocation propagation, recovery, and independent security review. Manual local identity rotation is available in Diagnostics. The 911 action only opens the Android dialer; PhoneMesh does not dispatch to emergency services.
