#!/usr/bin/env python3
"""Healthcheck: GET /health y validación mínima.

Uso: scripts/healthcheck.py [http://host:8080]
"""
import json
import sys
import urllib.request

base = (sys.argv[1] if len(sys.argv) > 1
        else "http://127.0.0.1:8080").rstrip("/")
url = base + "/health"
with urllib.request.urlopen(url, timeout=5) as r:
    data = json.loads(r.read().decode("utf-8"))
assert data.get("service") or data.get("service_type"), data
assert data.get("version"), data
print(f"OK {url} version={data['version']} "
      f"server_id={str(data.get('server_id', ''))[:8]}…")
