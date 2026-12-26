# PhoneMesh physical-world acceptance plan

Status: NOT RUN. This document is a test procedure, not evidence that any radio or multi-hop test has passed.

## Evidence capture
- Install the same debug APK SHA-256 on every test phone and record the APK hash in the test report.
- Record device model, Android version/build, PhoneMesh app version, run ID, node hash, date/time, battery level, and transport toggles.
- In PhoneMesh, open Diagnostics / world test, create a new test run, and export the evidence log from every phone.
- Logs contain packet IDs, packet types, TTL, hop count, transport, byte counts, per-destination budget charges, outcomes, and SHA-256 packet hashes. They do not contain voice payloads or plaintext SOS content.
- Keep cellular data disabled for offline tests. Record whether Wi-Fi and Bluetooth are enabled; do not assume that disabling cellular disables Nearby or Wi-Fi Aware.

## N1 — Two-phone Google Nearby voice note
1. Use phones A and B. In Diagnostics, enable Google Nearby Connections and disable Wi-Fi Aware on both.
2. Exchange contact QR cards, approve each other after comparing the safety codes, and confirm both contacts show as trusted.
3. Select B on A. Record a voice note between 10 and 15 seconds and send it.
4. Confirm B receives the note, plays intelligible audio, and the sender sees a signed delivery confirmation.
5. Repeat B-to-A.
6. Export logs from both phones. Confirm the packet type is OPUS_VOICE, the bundle is no larger than 32,768 bytes, signatures/decryption succeed, and a DELIVERY_ACK returns.
Pass only if the receiving phone plays the note and the sender receives the verified final-recipient receipt.

## W1 — Two-phone Wi-Fi Aware data path
1. Use the same two phones. Disable Google Nearby Connections and enable Wi-Fi Aware on both.
2. Confirm the Diagnostics active-transport list contains android-wifi-aware and does not contain google-nearby.
3. Repeat QR/trust pairing if needed, then send voice notes in both directions.
4. Confirm the Wi-Fi Aware data path establishes and carries the full voice packet over its IPv6 TCP socket; discovery follow-up messages alone do not count.
5. Export both logs. Confirm TX/RX events are attributed to android-wifi-aware and the receiver plays the note and returns a signed receipt.
Pass only if voice transfer works while Nearby is disabled. A Nearby success cannot be used as evidence for this test.

## M1 — Three-phone A-to-B-to-C relay
1. Use phones A, B, and C. Enable Nearby on all three and disable Wi-Fi Aware to isolate the selected transport.
2. Pair and trust the necessary contacts. Place B between A and C so A and C cannot establish a direct Nearby connection. Verify that A and C do not appear as direct peers.
3. A sends a 10–15 second encrypted voice note addressed to C.
4. B must receive and automatically relay the opaque packet without manual action. C must receive, decrypt, store, and play it.
5. C's signed DELIVERY_ACK must return through B to A. A must show delivery confirmation.
6. Export logs from all three phones. Correlate packet ID and SHA-256 hash across A TX, B RX/relay TX, C RX, and the reverse ACK path. Verify the hop count increments and TTL decreases.
Pass only if C plays the note and A receives the signed receipt while the direct A-to-C path is unavailable.

## B1 — 32 KiB / 20-second traffic budget
1. Use at least two phones and enable only one transport at a time.
2. Send a sequence of voice notes and other permitted packets so the combined traffic attempts to exceed the budget.
3. Export logs and use individual tx_copy events. Each event represents one PhoneMesh packet copy charged before transport send. The runtime queues relays through the background dispatcher, so relay copies also appear as tx_copy.
4. On each phone, sort tx_copy events by elapsed_realtime_ns. For every rolling 20-second interval, sum byteCount. The sum must never exceed 32,768 bytes. Do not count the summary tx events; they are not additional charges.
5. Confirm every complete encoded PhoneMesh packet is at most 32,768 bytes.
Note: this is the PhoneMesh packet-byte budget at the app transport boundary. Android/Google SDK framing and radio-layer retransmissions are not exposed to the app and are not included.

## R1 — Store, retry, restart, and expiry
1. Queue a voice note while no peer is reachable; verify it remains in the durable outbox.
2. Close the Activity while leaving the foreground service running. Bring a peer into range and verify delivery continues.
3. Interrupt the radio during transfer, restore it, and verify retry plus final receipt.
4. Force-stop/restart the app and verify durable queue recovery. Record any platform restrictions or lost work.
5. Verify voicemail audio is stored encrypted and expires after seven days; ordinary queued packets expire after 24 hours and SOS queue packets after 12 hours.

## S1 — Private SOS
1. Select one trusted recipient and send a private SOS.
2. Confirm only the selected recipient can authenticate/decrypt it. An unselected trusted contact must not see plaintext.
3. Confirm relays carry only the encrypted packet and the recipient returns a signed receipt.
4. Confirm the 911 control only opens the Android dialer and never places an automatic call.
5. Replay the same authenticated SOS packet and confirm persistent replay protection prevents a second alert.

## W2 — Radio interruption and recovery
1. With an active Nearby and separately an active Wi-Fi Aware link, interrupt the selected radio or move devices out of range.
2. Confirm failed sends remain queued and the UI does not claim delivery.
3. Restore connectivity and confirm queued packets are retried and acknowledged.

## Results template
- Test ID:
- Result: NOT RUN / PASS / FAIL
- Date/time:
- APK SHA-256:
- Phone A/B/C models and Android versions:
- Cellular/Wi-Fi/Bluetooth state:
- Transport toggles:
- Diagnostics run IDs:
- Packet IDs and hashes:
- Observed bytes per rolling 20 seconds:
- Screenshots/log attachments:
- Deviations and failure details:

Do not mark any test PASS based solely on unit tests, lint, or successful APK assembly.
