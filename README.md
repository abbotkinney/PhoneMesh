# PhoneMesh+ native Android

PhoneMesh is a native Android phone-to-phone mesh. The packet/router core is transport-independent: transports carry opaque byte arrays, and the router owns local delivery, duplicate suppression, and forwarding.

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

## Implemented in this branch

- `MeshPacketCodec`: fixed-layout encode/decode, magic/type/TTL validation, and exact-length enforcement.
- `HopRouter`: local delivery, bounded 512-ID duplicate suppression, in-flight admission protection, and multi-transport flooding.
- Forwarding decrements TTL and increments hop count while preserving packet ID, type, flags, and payload.
- The ingress transport is excluded from relay egress.
- Egress failures are returned per transport; one failed egress does not prevent attempts on other transports.
- `MeshTransport`: opaque raw-byte interface with explicit asynchronous transport-error reporting.
- `UdpLanTransport`: configured-peer UDP transport, startup rollback on bind failure, atomic peer-list replacement, datagram-size enforcement, and per-destination send-submission outcomes. UDP send acceptance is not remote delivery confirmation.
- `TransportCapabilityNegotiator`: conservative local/peer capability intersection; incompatible or unavailable links are rejected.
- `TransportSelector`: deterministic candidate filtering and ranking by packet support, payload size, bidirectionality, link quality, latency, and optional low-power preference.
- Capability data is an adapter contract, not a claim that BLE Coded PHY, Wi-Fi Aware, Wi-Fi Direct, USB CDC, or acoustic hardware is present.
- Minimal native launcher and Android unit tests.

## Not implemented / not verified

- Concrete BLE (including runtime Bluetooth-version/PHY discovery and peer handshake) adapter.
- Wi-Fi Aware adapter and peer lifecycle.
- Wi-Fi Direct peer lifecycle.
- USB CDC and acoustic adapters.
- Wiring negotiated capabilities into live transport selection and automatic transport switching.
- Persistent message storage and seven-day expiry.
- Opus capture, playback, packetization, and network delivery.
- SOS presentation.
- Background/foreground service lifecycle and reliable operation while the UI is closed.
- A running multi-hop path across physical phones or radios.

The launcher currently attaches no transport. A source build or unit-test pass would not prove physical multi-hop operation.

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
