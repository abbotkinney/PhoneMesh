"""Private Tailscale LWeb node: Resource Engine + canonical RP13 + map projection.

The tailnet listener is read-only. Frame ingestion is loopback-only so a native
transport adapter on this phone can submit received RP13 frames without exposing
an unauthenticated write endpoint to other tailnet devices.
"""
from __future__ import annotations

import base64
import ipaddress
import json
import hashlib
import secrets
import struct
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from gen_anchors import MIN_LAT, MAX_LAT, MIN_LON, MAX_LON, build_anchor_grid
from lweb_resource_engine import LWebResourceEngine, ResolvePolicy
from lweb_resource_library import LWebResourceLibrary
from lweb_map_ui import HTML as MAP_HTML
from lweb_map_runtime import LWebMapRuntime
from rp13_engine import UnifiedRP13Engine
from stateless_fax_bridge import FaxTransferCollector, FaxTransferError, StatelessFaxResourceBridge
import rp13_codec

_lock = threading.RLock()
_servers = []
_library = None
_resource_engine = None
_rp13_engine = None
_map_runtime = None
_local_node_id = None
_fax_collector = None
_fax_bridge = None
_host_started_at = time.monotonic()
_transport_status = {"reported": False, "updated_at_ms": None, "ble": "unknown", "usb_cdc": "unknown", "wifi_aware": "unknown", "ble_connected_peers": 0, "ble_pending_frames": 0}


def _json_bytes(value) -> bytes:
    return json.dumps(value, sort_keys=True, separators=(",", ":")).encode("utf-8")


def _build_anchor_bytes() -> bytes:
    anchors, _dlat, _dlon, _cols, _rows = build_anchor_grid(
        MIN_LAT, MAX_LAT, MIN_LON, MAX_LON
    )
    return b"".join(
        struct.pack(">ii", int(item["lat_e7"]), int(item["lon_e7"]))
        for item in anchors
    )


def _load_node_id(root: str) -> int:
    path = Path(root) / "node_id.bin"
    try:
        raw = path.read_bytes()
        if len(raw) == 2:
            value = int.from_bytes(raw, "big")
            if 1 <= value <= 0xFFFE:
                return value
    except OSError:
        pass
    value = secrets.randbelow(0xFFFE) + 1
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(value.to_bytes(2, "big"))
    return value


def _open_engine(root: str):
    global _library, _resource_engine, _rp13_engine, _map_runtime, _local_node_id, _fax_collector, _fax_bridge, _host_started_at
    _library = LWebResourceLibrary(Path(root) / "resource-library")
    _resource_engine = LWebResourceEngine(library=_library)
    # Development namespace only. Production must install the real verifier.
    # Fail closed: no development unsigned publisher admission in the Android host.
    _resource_engine.register_namespace("venice", allow_unsigned=False)
    _rp13_engine = UnifiedRP13Engine(_build_anchor_bytes())
    _map_runtime = LWebMapRuntime(_rp13_engine, _resource_engine)
    _fax_collector = FaxTransferCollector(max_inflight=8, ttl_ms=120_000)
    _local_node_id = _load_node_id(root)
    _fax_bridge = StatelessFaxResourceBridge(_map_runtime, namespace_authority="venice", publisher_id=f"android-node-{_local_node_id}")
    _host_started_at = time.monotonic()
    _map_runtime.nodes[f"local:{_local_node_id}"] = {
        "id": f"local:{_local_node_id}", "label": f"This phone ({_local_node_id})",
        "kind": "lweb-local-node", "source": "local-host",
        "source_record_id": str(_local_node_id), "evidence": "observed",
        "memory": "operational", "trust": "local-host",
        "availability": "online", "authorization": "not-authorized",
    }
    return _resource_engine


class _Handler(BaseHTTPRequestHandler):
    server_version = "LWebNode/0.2"

    def log_message(self, fmt, *args):
        return

    def _cors_origin(self):
        origin = self.headers.get("Origin")
        try:
            remote = ipaddress.ip_address(self.client_address[0])
            trusted_local = remote.is_loopback or remote in ipaddress.ip_network("100.64.0.0/10")
        except ValueError:
            trusted_local = False
        if trusted_local and origin == "https://canoe-stateless.onrender.com":
            return origin
        return None

    def _send(self, status: int, body: bytes, content_type="application/json"):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        origin = self._cors_origin()
        if origin:
            self.send_header("Access-Control-Allow-Origin", origin)
            self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "Content-Type, X-LWeb-Transport-Peer")
            self.send_header("Access-Control-Allow-Private-Network", "true")
            self.send_header("Vary", "Origin")
        self.end_headers()
        self.wfile.write(body)

    def do_OPTIONS(self):
        if self._cors_origin() is None:
            self._send(403, _json_bytes({"error": "cors_origin_not_allowed"}))
            return
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "https://canoe-stateless.onrender.com")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, X-LWeb-Transport-Peer")
        self.send_header("Access-Control-Allow-Private-Network", "true")
        self.send_header("Access-Control-Max-Age", "600")
        self.send_header("Vary", "Origin")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_GET(self):
        parsed = urlsplit(self.path)
        if parsed.path in ("/map", "/v1/map-ui"):
            self._send(200, MAP_HTML.encode("utf-8"), "text/html; charset=utf-8")
            return

        if parsed.path == "/v1/hello":
            with _lock:
                if _rp13_engine is None or _local_node_id is None:
                    self._send(503, _json_bytes({"error": "rp13_engine_unavailable"}))
                    return
                frame = rp13_codec.pack_hello(
                    _local_node_id, 0, _rp13_engine.anchor_hash,
                    int(time.monotonic() - _host_started_at),
                )
            self._send(200, _json_bytes({
                "node_id": _local_node_id, "frame_length": len(frame),
                "frame_hex": frame.hex(), "profile": "rp13-v1",
            }))
            return

        if parsed.path == "/v1/health":
            with _lock:
                stats = _library.stats() if _library is not None else {}
                node_count = len(_map_runtime.snapshot()["nodes"]) if _map_runtime else 0
                map_revision = _map_runtime.revision if _map_runtime else 0
            engine_ready = _rp13_engine is not None and _resource_engine is not None and _map_runtime is not None
            self._send(200, _json_bytes({
                "service": "lweb-resource-node", "api": 1,
                "status": "engine_ready" if engine_ready else "unavailable",
                "storage": stats,
                "rp13_engine": "ready" if _rp13_engine is not None else "unavailable",
                "resource_engine": "ready" if _resource_engine is not None else "unavailable",
                "map_runtime": "ready" if _map_runtime is not None else "unavailable",
                "map_revision": map_revision, "node_count": node_count,
                "local_node_id": _local_node_id,
                "transports": dict(_transport_status),
                "transport_status": (
                    "unknown" if not _transport_status["reported"] else
                    "active" if any(_transport_status[key] == "active" for key in ("ble", "usb_cdc", "wifi_aware")) else
                    "unavailable"
                ),
                "rp13_wire_changed": False,
            }))
            return

        if parsed.path == "/v1/map":
            with _lock:
                if _map_runtime is None:
                    self._send(503, _json_bytes({"error": "map_runtime_unavailable"}))
                    return
                snapshot = _map_runtime.snapshot()
            self._send(200, _json_bytes(snapshot))
            return

        if parsed.path == "/v1/catalog":
            with _lock:
                entries = []
                if _resource_engine is not None:
                    for versions in _resource_engine.manifests.values():
                        if versions:
                            manifest = max(versions, key=lambda item: item.revision)
                            entries.append({
                                "name": manifest.canonical_name, "rid": manifest.rid,
                                "revision": manifest.revision, "cid": manifest.cid,
                                "size": manifest.size, "media_type": manifest.media_type,
                                "publisher": manifest.publisher,
                            })
            entries.sort(key=lambda item: item["name"])
            self._send(200, _json_bytes({"count": len(entries), "resources": entries}))
            return

        if parsed.path == "/v1/resource":
            name = parse_qs(parsed.query, keep_blank_values=True).get("name", [""])[0]
            with _lock:
                if _resource_engine is None:
                    self._send(503, _json_bytes({"error": "engine_unavailable"}))
                    return
                result = _resource_engine.resolve(
                    name, now_s=int(time.time()),
                    policy=ResolvePolicy(allow_unverified=False),
                )
            if result.status.value not in ("FOUND_LOCAL_CURRENT", "FOUND_LOCAL_STALE"):
                self._send(404, _json_bytes({
                    "status": result.status.value, "detail": result.detail,
                }))
                return
            self.send_response(200)
            self.send_header("Content-Type", result.media_type or "application/octet-stream")
            self.send_header("Content-Length", str(len(result.body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-LWeb-RID", result.rid or "")
            self.send_header("X-LWeb-CID", result.cid or "")
            self.send_header("X-LWeb-Revision", str(result.revision or 0))
            self.end_headers()
            self.wfile.write(result.body)
            return
        self._send(404, _json_bytes({"error": "not_found"}))

    def do_POST(self):
        route = urlsplit(self.path).path
        if route not in ("/v1/rp13/frame", "/v1/hyperlink", "/v1/transport/status"):
            self._send(404, _json_bytes({"error": "not_found"}))
            return
        try:
            remote = ipaddress.ip_address(self.client_address[0])
        except ValueError:
            self._send(403, _json_bytes({"error": "invalid_peer_address"}))
            return
        if not remote.is_loopback:
            self._send(403, _json_bytes({"error": "frame_ingress_loopback_only"}))
            return
        if route == "/v1/transport/status":
            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                length = 0
            if length < 1 or length > 4096:
                self._send(400, _json_bytes({"error": "transport_status_body_size_invalid"}))
                return
            try:
                report = json.loads(self.rfile.read(length).decode("utf-8"))
                if not isinstance(report, dict):
                    raise ValueError("status must be an object")
                states = {key: report.get(key, "unknown") for key in ("ble", "usb_cdc", "wifi_aware")}
                if any(value not in ("active", "inactive", "unavailable", "starting", "unknown") for value in states.values()):
                    raise ValueError("invalid transport state")
                peers = report.get("ble_connected_peers", 0)
                pending = report.get("ble_pending_frames", 0)
                if not isinstance(peers, int) or not 0 <= peers <= 65535 or not isinstance(pending, int) or not 0 <= pending <= 1000000:
                    raise ValueError("invalid transport counters")
                with _lock:
                    _transport_status.update(states)
                    _transport_status["ble_connected_peers"] = peers
                    _transport_status["ble_pending_frames"] = pending
                    _transport_status["reported"] = True
                    _transport_status["updated_at_ms"] = int(time.time() * 1000)
                self._send(202, _json_bytes({"accepted": True, "transport_status": "reported"}))
            except (ValueError, TypeError, UnicodeDecodeError, json.JSONDecodeError) as error:
                self._send(422, _json_bytes({"accepted": False, "error": str(error)[:256]}))
            return
        if route == "/v1/hyperlink":
            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                length = 0
            if length < 1 or length > 2048:
                self._send(400, _json_bytes({"error": "hyperlink_body_size_invalid"}))
                return
            try:
                record = json.loads(self.rfile.read(length).decode("utf-8"))
                if not isinstance(record, dict):
                    raise ValueError("record must be an object")
                with _lock:
                    if _map_runtime is None:
                        self._send(503, _json_bytes({"error": "map_runtime_unavailable"}))
                        return
                    snapshot = _map_runtime.record_sigil_hyperlink(
                        local_node_id=record.get("local_node_id"),
                        peer_node_id=record.get("peer_node_id"),
                        parent_sigil=record.get("parent_sigil"),
                        child_sigil=record.get("child_sigil"),
                        edge_token=record.get("edge_token"),
                        table_hash=record.get("table_hash"),
                        session_id=record.get("session_id"),
                        role=record.get("role"),
                        round_trip_ms=record.get("round_trip_ms"),
                        observed_at_ms=record.get("observed_at_ms"),
                    )
                self._send(202, _json_bytes({
                    "accepted": True, "revision": snapshot["revision"],
                    "link_id": f"sigil-phy:{record['local_node_id']}:{record['peer_node_id']}",
                    "authorization": "not-authorized",
                }))
            except (ValueError, TypeError, KeyError, UnicodeDecodeError, json.JSONDecodeError) as error:
                self._send(422, _json_bytes({"accepted": False, "error": str(error)[:256]}))
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = 0
        if length != 13:
            self._send(400, _json_bytes({"error": "rp13_frame_must_be_13_bytes"}))
            return
        frame = self.rfile.read(13)
        if len(frame) != 13:
            self._send(400, _json_bytes({"error": "incomplete_frame"}))
            return
        peer_context = None
        peer_header = self.headers.get("X-LWeb-Transport-Peer")
        if peer_header:
            try:
                peer_context = int(peer_header, 0)
                if not 0 <= peer_context <= 0xFFFF:
                    raise ValueError
            except ValueError:
                self._send(400, _json_bytes({"error": "invalid_transport_peer"}))
                return
        now_ms = int(time.monotonic() * 1000)
        decoded = rp13_codec.decode(frame, strict=False)
        if decoded is None:
            self._send(422, _json_bytes({"accepted": False, "reason": "invalid_rp13_frame"}))
            return
        if decoded["opcode"] == rp13_codec.OP_HELLO and (decoded.get("caps_mask", 0) & rp13_codec.CAP_FAX):
            if peer_context is None or peer_context != decoded["node_id"]:
                self._send(403, _json_bytes({"accepted": False, "reason": "fax_hello_requires_matching_ble_peer_identity"}))
                return
        if decoded["opcode"] == rp13_codec.OP_FAX_DELTA and peer_context is None:
            self._send(403, _json_bytes({"accepted": False, "reason": "fax_delta_requires_ble_peer_identity"}))
            return
        with _lock:
            if _map_runtime is None:
                self._send(503, _json_bytes({"error": "map_runtime_unavailable"}))
                return
            result = _map_runtime.process_frame(
                frame, now_ms=now_ms,
                peer_context=peer_context, profile="rp13-v1",
            )
            engine_result = result.engine_result
            fax_result = None
            if engine_result.accepted and _fax_collector is not None:
                try:
                    transfer = _fax_collector.ingest_frame(
                        frame, source_node_id=peer_context, now_ms=now_ms,
                    )
                    if transfer is not None:
                        manifest = _fax_bridge.receive_and_publish(
                            transfer=transfer,
                            resource_path=f"fax/{transfer.sender_node_id}/latest.bin",
                            now_ms=int(time.time() * 1000),
                        )
                        _map_runtime.record_fax_transfer({
                            "transfer_id": f"ble-{transfer.sender_node_id}-{now_ms}",
                            "origin_id": transfer.sender_node_id,
                            "destination_id": _local_node_id,
                            "baseline_cid": hashlib.sha256(bytes(600)).hexdigest(),
                            "result_cid": manifest.cid,
                            "rows": 60,
                            "state": "RECONSTRUCTED",
                            "transport": "ble-gatt",
                        }, observed_at_ms=now_ms)
                        fax_result = {
                            "published": True, "resource": manifest.canonical_name,
                            "cid": manifest.cid, "revision": manifest.revision,
                        }
                except FaxTransferError as error:
                    self._send(422, _json_bytes({
                        "accepted": False, "reason": str(error),
                        "map_revision": _map_runtime.revision,
                    }))
                    return
        status = 200 if engine_result.accepted else 422
        payload = {
            "accepted": engine_result.accepted,
            "reason": engine_result.reason,
            "map_revision": _map_runtime.revision,
            "observation_id": result.observation_id,
            # Only expose a CID after the completed FAX transfer has been
            # reconstructed and published by the authoritative resource engine.
            # Other RP13 events have no resolved resource CID at this ingress.
            "expected_resource_cid": None,
            "resource_blob": None,
            "peer_context_is_authentication": False,
        }
        if fax_result is not None:
            payload["fax"] = fax_result
            # Return bytes only after the authoritative engine resolves the exact
            # just-published manifest as locally verified. The Android receiver
            # independently checks SHA-256 before inserting into its CID store.
            resolved = _resource_engine.resolve(
                fax_result["resource"], now_s=int(time.time()),
                policy=ResolvePolicy(allow_unverified=False),
            )
            if (
                resolved.status.value in ("FOUND_LOCAL_CURRENT", "FOUND_LOCAL_STALE")
                and resolved.cid == fax_result["cid"]
                and isinstance(resolved.body, (bytes, bytearray))
                and 0 < len(resolved.body) <= 32768
                and hashlib.sha256(resolved.body).hexdigest() == fax_result["cid"]
            ):
                payload["expected_resource_cid"] = resolved.cid
                payload["resource_blob"] = {
                    "cid": resolved.cid,
                    "body_b64": base64.b64encode(resolved.body).decode("ascii"),
                }
        self._send(status, _json_bytes(payload))

    do_PUT = do_POST
    do_DELETE = do_POST


def start_server(root: str, bind_host: str | None = None, port: int = 8765) -> str:
    """Start the phone-local node unconditionally; expose read-only APIs on Tailscale when available."""
    global _servers
    tailnet_host = None
    if bind_host:
        try:
            address = ipaddress.ip_address(bind_host)
            if address.version == 4 and address in ipaddress.ip_network("100.64.0.0/10"):
                tailnet_host = str(address)
        except ValueError:
            # Tailscale is optional. A missing or invalid address must not stop
            # the phone's local RP13/resource node from starting.
            tailnet_host = None
    with _lock:
        if _servers:
            return "already-running"
        _open_engine(root)
        servers = [ThreadingHTTPServer(("127.0.0.1", int(port)), _Handler)]
        if tailnet_host:
            try:
                servers.insert(0, ThreadingHTTPServer((tailnet_host, int(port)), _Handler))
            except OSError:
                # The local node remains useful over BLE/USB/Wi-Fi Aware.
                pass
        for server in servers:
            server.daemon_threads = True
            threading.Thread(
                target=server.serve_forever, name="lweb-http", daemon=True
            ).start()
        _servers = servers
        endpoints = ["127.0.0.1:%s" % int(port)]
        if tailnet_host and len(servers) > 1:
            endpoints.insert(0, "%s:%s" % (tailnet_host, int(port)))
        return "listening:" + "+".join(endpoints)


def stop_server() -> None:
    global _servers, _library, _resource_engine, _rp13_engine, _map_runtime, _local_node_id, _fax_collector, _fax_bridge
    with _lock:
        servers, library = _servers, _library
        _servers = []
        _library = _resource_engine = _rp13_engine = _map_runtime = _local_node_id = _fax_collector = _fax_bridge = None
    for server in servers:
        server.shutdown()
        server.server_close()
    if library is not None:
        library.close()
