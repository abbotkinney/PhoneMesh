# Native PhoneMesh transport implementation notes

This document describes the first native Android radio adapters. It is implementation status, not a claim of real-world validation.

## Google Nearby Connections

- Android implementation: `NearbyConnectionsTransport`.
- SDK: `com.google.android.gms:play-services-nearby:19.5.1`.
- Strategy: `P2P_CLUSTER`, with advertising and discovery using the same package service ID.
- Data path: Google Nearby `Payload.Type.BYTES` payloads carry the unchanged encoded PhoneMesh packet bytes.
- Adapter cap: 32 KiB per packet, deliberately below the SDK's documented BYTES payload maximum.
- The adapter accepts connection requests to establish the initial transport path. This is not a peer identity or authorization system. Do not treat a connected endpoint as trusted solely because Nearby accepted it.
- A successful SDK submission is not an end-to-end delivery acknowledgement. Asynchronous transfer failures are reported separately.

## Android Wi-Fi Aware

- Android implementation: `WifiAwareTransport`.
- Discovery: native Wi-Fi Aware attach, publish and subscribe using a fixed PhoneMesh service name.
- Data path: native NAN follow-up messages via `DiscoverySession.sendMessage`, carrying unchanged PhoneMesh packet bytes.
- Adapter cap: 255 bytes. Android documents follow-up messages as lightweight and potentially lossy, duplicated, or out of order. This is not a Wi-Fi Aware data-path/socket implementation and is not a bulk or voice transport.
- Peer handles are temporary session-scoped routing handles, not durable peer identities.

## Lifecycle and current launcher

`PhoneMeshTransportManager` owns attachment/detachment through `HopRouter`. The launcher requests runtime permissions, then independently attempts to attach Google Nearby Connections and Wi-Fi Aware when the platform declares the feature.

## Evidence status

- The adapters are source implementations only until the PR's hosted Android CI completes against the current head.
- Hosted CI tests, lint, and APK assembly do not prove radio discovery or physical packet delivery.
- Two-phone and three-phone tests remain NOT RUN until raw evidence is collected from actual devices using `WORLD_TEST_PLAN.md`.
- No RP13/RP14 frames, codecs, bridges, or compatibility paths are used by these adapters.
