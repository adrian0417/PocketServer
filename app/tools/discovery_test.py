#!/usr/bin/env python3
"""Verifica la construcción de respuestas mDNS/DNS-SD del servidor v5."""
import importlib.util
import os
import struct
import tempfile
from pathlib import Path

server_py = Path.home() / "workspace/proactivity/redmi-drive-v5-discovery/redmi-drive-prototype/server.py"
with tempfile.TemporaryDirectory() as tmp:
    os.environ["DRIVE_DATA_DIR"] = tmp
    os.environ["DRIVE_PORT"] = "18099"
    spec = importlib.util.spec_from_file_location("redmi_server", server_py)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    mod.ensure_layout()
    first_id = mod.SERVER_ID
    assert first_id
    # Persistencia: recargar identidad desde disco.
    mod.SERVER_ID = ""
    mod.ensure_layout()
    assert mod.SERVER_ID == first_id
    print("OK server_id persistente", first_id)

    query = struct.pack(">HHHHHH", 0x1234, 0, 1, 0, 0, 0)
    query += mod._dns_name("_redmidrive._tcp.local")
    query += struct.pack(">HH", 12, 0x8001)  # PTR + respuesta unicast
    built = mod._mdns_response(query, "192.168.1.50")
    assert built is not None
    response, unicast = built
    assert unicast is True
    assert struct.unpack(">H", response[6:8])[0] >= 1  # answers
    assert b"RedmiDrive-" in response
    assert b"server_id=" in response
    assert struct.pack(">H", 18099) in response
    print("OK respuesta mDNS PTR/SRV/TXT con puerto e identidad")

    other = struct.pack(">HHHHHH", 1, 0, 1, 0, 0, 0)
    other += mod._dns_name("_http._tcp.local") + struct.pack(">HH", 12, 1)
    assert mod._mdns_response(other, "192.168.1.50") is None
    print("OK consultas ajenas ignoradas")
    payload = mod._broadcast_payload({"service": "redmi-drive", "nonce": "n1"})
    assert payload["server_id"] == first_id and payload["port"] == 18099
    assert payload["nonce"] == "n1" and payload["service"] == "redmi-drive"
    print("OK payload broadcast UDP")
print("Todas las pruebas de descubrimiento han pasado.")
