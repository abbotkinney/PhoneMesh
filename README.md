# PhoneMesh+ native Android

This branch starts the native PhoneMesh implementation from the repository's existing main branch without building on the RP13 Android adapter work.

## Core

- One transport-independent 16-byte PM preamble.
- `MeshPacketCodec` validates magic, packet type, TTL, and exact payload length.
- `HopRouter` performs local delivery, bounded 512-ID duplicate suppression, and multi-transport flooding.
- Forwarding decrements TTL and increments hop count while preserving the packet ID and payload.
- `MeshTransport` is the raw-byte boundary; transport adapters do not interpret the packet.
- `UdpLanTransport` is the first concrete raw transport adapter.

## Preamble

| Offset | Bytes | Field |
|---:|---:|---|
| 0 | 2 | Magic: `0x50 0x4D` (`PM`) |
| 2 | 1 | TTL |
| 3 | 1 | Hop count |
| 4 | 1 | Type: text `0x01`, Opus voice `0x02`, SOS `0xFF` |
| 5 | 8 | Random packet ID |
| 13 | 2 | Payload length, big-endian |
| 15 | 1 | Flags / transport mask |

## Current implementation boundary

Implemented in source: packet codec, raw transport contract, bounded flood router, UDP LAN adapter, minimal native launcher, and unit tests.

Not implemented yet: BLE Coded PHY adapter, Wi-Fi Aware adapter, Wi-Fi Direct peer lifecycle, USB/acoustic adapters, persistent message store, Opus capture/playback and delivery, SOS presentation, and background service lifecycle. The UI currently does not attach a transport.

The preamble is a routing format, not an authentication format. Packet IDs and SOS packets are not authenticated; a receiver must not treat this header alone as proof of sender identity or emergency legitimacy. Android radio support and permissions are device/API dependent.

## Build

From `android-launcher/`, run:

```sh
gradle testDebugUnitTest
gradle assembleDebug
```

A passing source build and physical multi-device radio tests are not claimed until those jobs are run and verified.
