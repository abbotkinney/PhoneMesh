# PhoneMesh physical-world acceptance tests

## Purpose

This plan defines evidence required before PhoneMesh is described as working as a real phone mesh. JVM unit tests, loopback UDP tests, emulator tests, and simulated transport callbacks do not satisfy these gates.

This plan is an acceptance contract, not a report of completed tests. No physical-device result is implied.

## Scope and transport identity

- Google Nearby Connections is the selected Google transport.
- Android Wi-Fi Aware is a separate additional transport and must be tested independently.
- Each adapter must carry opaque native PhoneMesh packet bytes into and out of the native `MeshTransport` / `HopRouter` path.
- RP13 and RP14 are out of scope. No RP13 frames, adapters, bridges, codecs, or test fixtures may be used as substitutes.
- A transport being available in Android APIs or listed in a capability object is not proof that a peer was discovered or that bytes were delivered.

## Evidence rules

A run is valid only when all of the following are captured:

1. At least two physical Android phones, identified by manufacturer/model, Android version/build, and hardware identifier pseudonyms chosen for the report.
2. Exact APK SHA-256 and app build/version on every participating phone.
3. Test run ID generated independently before the first send; wall-clock timestamps plus monotonic elapsed time on each phone.
4. Sender-side record of the exact packet bytes (hex or attached binary), packet ID, byte length, SHA-256, selected transport, and send result.
5. Receiver-side record of the received exact bytes, packet ID, byte length, SHA-256, ingress transport, and receive timestamp.
6. Both devices' transport lifecycle logs: permission state, radio state, advertising/discovery state, endpoint/peer state, connection state, attach/detach events, and errors.
7. Router evidence: ingress transport ID, local-delivery result, duplicate decision, relay target IDs, TTL/hop-count before and after forwarding.
8. Raw logs exported from both devices. Screenshots alone are insufficient.
9. Any failure, timeout, retry, duplicate, or partial delivery is retained in the report. Failed runs are not silently discarded.

Do not publish stable hardware addresses, phone numbers, account identifiers, or other personal identifiers in test reports.

## Test gates

### W0 — Build identity and clean installation

- Install the same candidate APK on two physical phones from a clean app-data state.
- Record APK hashes and device/build metadata.
- Confirm that both apps report the same protocol/build version.
- Fail if builds differ, app data is not clean, or the transport implementation is not present in the installed artifact.

### N1 — Google Nearby Connections, two-phone discovery

- Enable the required phone radios manually; do not rely on the SDK silently enabling them.
- Start advertising and discovery on both phones using the same PhoneMesh service identity and the intended many-to-many strategy.
- Require each phone to record the other as discovered and then connected.
- Record the connection lifecycle callback sequence and endpoint IDs in redacted form.
- Fail if discovery is inferred from a permission, API availability check, or local status flag without a peer callback.

### N2 — Google Nearby Connections, bidirectional opaque-byte transfer

- Generate a fresh random payload and packet ID on Phone A.
- Send the encoded native PhoneMesh packet through the attached `MeshTransport` and `HopRouter`.
- Verify on Phone B that the received bytes are byte-for-byte identical and hashes match.
- Send a different fresh packet from Phone B to Phone A and perform the same verification.
- Repeat with payload lengths 0, 1, 255, 256, 4096, and the configured maximum supported by the adapter.
- Fail on any mutation, truncation, silent drop, duplicate local delivery, or false success result.

### W1 — Wi-Fi Aware, two-phone discovery and data path

- Run independently from N1/N2; do not use Nearby Connections as a hidden fallback.
- Record actual Wi-Fi Aware attach, publish/subscribe, peer discovery, data-path/network establishment, and socket or message delivery events.
- Transfer bidirectionally through the native PhoneMesh transport boundary.
- Test payload sizes against the actual implemented Wi-Fi Aware data path and document the enforced maximum.
- Fail if the adapter reports a peer based only on discovery without proving a working data path, or if traffic is silently sent over another transport.

### R1 — Router ingress, duplicate suppression, and relay

- Use three physical phones A, B, and C.
- Establish A↔B and B↔C over a declared transport. Keep A and C from having a direct link for the duration of the test.
- Send one packet from A. Verify B receives and locally delivers it, then relays it through its other attached transport to C.
- Verify C receives the original packet ID and payload, with exactly one TTL decrement and one hop-count increment at B.
- Replay the identical packet into B and verify duplicate suppression prevents a second local delivery and second relay.
- Record packet bytes and router outcomes at all three devices.
- Fail if the route uses a hidden direct A↔C path, test-only callback, shared process, emulator bridge, or backend relay.

### F1 — Real failure and recovery

Run each case separately and retain logs:

- Turn off Bluetooth while Nearby Connections is active.
- Turn off Wi-Fi while Nearby Connections is active.
- Move devices out of range, then return them to range.
- Kill and relaunch one app.
- Revoke a required permission while stopped, then restart.
- Stop one transport while another remains active.
- Deliver the same packet over two transports.
- Attempt a packet larger than the adapter's declared maximum.

The report must distinguish expected failure, detected failure, recovery, and unrecovered failure. A transport must not remain reported as connected after its connection callback says it disconnected.

## Required result format

Every test case reports one of:

- `PASS`: all required physical observations and byte-level evidence are attached.
- `FAIL`: a required observation did not occur or contradicted the expected behavior.
- `BLOCKED`: a documented external prerequisite prevented execution (for example, device lacks Wi-Fi Aware support).
- `NOT RUN`: no execution evidence exists.

A unit test or emulator test may be linked as supporting evidence, but it cannot change a physical test from NOT RUN/BLOCKED to PASS.

## Current baseline at the time this plan was added

- Native `main` contains the raw `MeshTransport` interface, `HopRouter`, and UDP LAN adapter.
- Native `LauncherActivity` creates the router but attaches no transport.
- The native Gradle module has no Google Nearby Connections dependency or adapter.
- The native CI workflow runs Gradle unit tests, lint, and APK assembly on a hosted runner; it does not run an Android emulator or connected physical-device test.
- The historical RP13 Android branch has BLE GATT and Wi-Fi Aware code, but those adapters exchange RP13 frames through a local RP13 HTTP host and are not native PhoneMesh transports. That branch does not provide a Google Nearby Connections adapter.
- Therefore N1, N2, W1, and R1 are NOT RUN until native adapters and a real-device test procedure exist.

## Change control

Do not mark a gate PASS from a code review, mocked callback, loopback socket, CI green check, or a developer's verbal assertion. Attach the raw evidence bundle and have a human reviewer inspect it before changing the result.
