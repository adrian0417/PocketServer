#!/usr/bin/env python3
"""Coherencia VERSION/shared vs fuentes de verdad en código."""
import json
import re
import sys
from pathlib import Path

root = Path(__file__).resolve().parent.parent
gradle = (root / "app/app/build.gradle.kts").read_text(encoding="utf-8")
app = re.search(r'versionName = "([^"]+)"', gradle).group(1)
code = int(re.search(r"versionCode = (\d+)", gradle).group(1))
srv = re.search(r'__version__ = "([^"]+)"',
                (root / "server/redmi_drive/__init__.py")
                .read_text(encoding="utf-8")).group(1)
v = json.loads((root / "shared/versions.json").read_text(encoding="utf-8"))
errs = []
if v["app"]["version"] != app:
    errs.append(f"app shared {v['app']['version']} != {app}")
if v["app"]["version_code"] != code:
    errs.append("version_code no coincide")
if v["server"]["version"] != srv:
    errs.append(f"server shared {v['server']['version']} != {srv}")
ver = dict(line.split("=", 1) for line in
           (root / "VERSION").read_text(encoding="utf-8").splitlines()
           if "=" in line and not line.startswith("#"))
if ver.get("app") != app or ver.get("server") != srv:
    errs.append("VERSION no coincide con el código")
if errs:
    print("ERROR versiones:", "; ".join(errs), file=sys.stderr)
    sys.exit(1)
print(f"Versiones OK: app {app} (vc{code}) · servidor {srv}")
