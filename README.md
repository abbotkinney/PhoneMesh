# PhoneMesh+ native Android

PhoneMesh is a native Android phone-to-phone mesh. Its packet/router core is transport-independent: transports carry opaque byte arrays, and the router owns local delivery, duplicate suppression, and forwarding.

## Product direction — native PhoneMesh

The project direction is a real-world native phone mesh. RP13 and RP14 are not part of PhoneMesh: do not reuse their frames, codecs, admission rules, bridges, adapters, or protocol dependencies.

The intended transport set is:
- **Google Nearby Connections** as the selected Google transport.
- **Wi-Fi Aware** as an additional native transport to evaluate and integrate where supported.

These are product requirements supplied by the project owner. They are not claims that either adapter is already implemented or working in the current source. Keep transport implementations independent of packet semantics: they move opaque PhoneMesh packet bytes to and from the native router. A transport manager should own adapter lifecycle, discovery/connection state, availability, and attachment/detachment to the router. Do not silently substitute another transport or remove either intended path.

The PhoneMesh native implementation is the target. Earlier RP13-oriented Android work is historical source material only; reuse a component only after checking that it is protocol-independent and can be connected without importing RP13/RP14 behavior.

## Fixed 16-byte PM preamble

| Offset | Bytes | Field |
|---:|---:|---|
| 0 | 2 | Magic: `0x50 0x4D` (`PM`) |
| 2 | 1 | Hop TTL |
| 3 | 1 | Hop count |
| 4 | 1 | Packet type: text `0x01`, Opus voice `0x02`, SOS `0xFF` |
| 5 | 8 | Random packet ID |
| 13 | 2 | Payload length, big-endian |
| 15 | 1 | Flags / transport mask |

The payload follows immediately after byte 15. The decoder requires the datagram length to equal exactly `16 + payloadLength`. Packet payloads are defensively copied at the model boundary.

## Implemented in main source

- `MeshPacketCodec`: fixed-layout encode/decode, magic/type/TTL validation, and exact-length enforcement.
- `HopRouter`: local delivery, bounded 512-ID duplicate suppression, in-flight admission protection, and multi-transport flooding.
- Forwarding decrements TTL and increments hop count while preserving packet ID, type, flags, and payload.
- The ingress transport is excluded from relay egress.
- Egress failures are returned per transport; one failed egress does not prevent attempts on other transports.
- `MeshTransport`: opaque raw-byte interface with explicit asynchronous transport-error reporting.
- `UdpLanTransport`: configured-peer UDP transport, startup rollback on bind failure, atomic peer-list replacement, datagram-size enforcement, and per-destination send-submission outcomes. UDP send acceptance is not remote delivery confirmation.
- `TransportCapabilityNegotiator`: conservative local/peer capability intersection; incompatible or unavailable links are rejected.
- `TransportSelector`: deterministic candidate filtering and ranking by packet support, payload size, bidirectionality, link quality, latency, and optional low-power preference.
- Minimal native launcher and Android unit tests.

## Integration status and required work

The README and current main-branch source do not establish that the intended Google Nearby Connections or Wi-Fi Aware adapters are implemented. The launcher currently attaches no transport. The current Android app Gradle dependencies do not include the Google Play Services Nearby Connections library.

Required integration work:
- Implement and verify a Google Nearby Connections adapter.
- Implement and verify a Wi-Fi Aware adapter, including API-level capability checks, permissions, discovery, peer lifecycle, and connection teardown.
- Add a transport manager that owns both adapters and attaches/detaches their `MeshTransport` instances to `HopRouter`.
- Connect launcher/application lifecycle to that manager; report actual adapter states rather than inferred readiness.
- Wire capability negotiation into live transport selection only when adapters report real capabilities.
- Verify ingress, local delivery, duplicate suppression, forwarding, ingress exclusion, error handling, and teardown across the transports.
- Verify at least two physical Android devices, and a multi-hop path across three devices, before claiming real-world multi-hop operation.

Other work not established by current main source:
- Persistent message storage and seven-day expiry.
- Opus capture, playback, packetization, and network delivery.
- SOS presentation.
- Background/foreground service lifecycle and reliable operation while the UI is closed.

## Security boundary

The 16-byte preamble is a routing format, not an authentication format. A random 64-bit packet ID is only a deduplication key; it does not authenticate a sender, protect payload confidentiality or integrity, or prove that an SOS is legitimate. The current UDP adapter is not encrypted or authenticated. Do not use this build as a life-safety communications system.

Android radio capabilities, permissions, and background-execution behavior vary by device and OS release.

## Build and verification

From `android-launcher/`:

```sh
gradle testDebugUnitTest
gradle lintDebug
gradle assembleDebug
```

GitHub Actions runs those three checks on `main`. Physical-device tests are a separate requirement and are not replaced by CI.
