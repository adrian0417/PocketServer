#!/usr/bin/env python3
"""Sensores: estado del móvil servidor leído de /proc y /sys cuando
el sistema lo permite (en Termux la batería/temperatura a menudo no
constan: se devuelve null, nunca un valor inventado)."""
import os
import shutil
import sys
import time
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from service_common import DATA, ServiceHandler, serve


def _read(path):
    try:
        return Path(path).read_text(encoding="utf-8").strip()
    except OSError:
        return None


def _battery():
    for base in ("/sys/class/power_supply/battery",
                 "/sys/class/power_supply/Battery"):
        capacity = _read(f"{base}/capacity")
        if capacity is not None:
            temp = _read(f"{base}/temp")
            return {"percent": int(capacity) if capacity.isdigit()
                    else None,
                    "status": _read(f"{base}/status"),
                    "temperature_c": (int(temp) / 10.0
                                      if temp and temp.lstrip("-")
                                      .isdigit() else None)}
    return {"percent": None, "status": None, "temperature_c": None}


def _thermal():
    zones = []
    for zone in sorted(Path("/sys/class/thermal").glob("thermal_zone*")):
        raw = _read(str(zone / "temp"))
        if raw and raw.lstrip("-").isdigit():
            value = int(raw)
            zones.append({"zone": zone.name,
                          "temperature_c": value / 1000.0
                          if value > 200 else float(value)})
    return zones[:8]


def _memory():
    info = {}
    for line in (_read("/proc/meminfo") or "").splitlines():
        key, _, rest = line.partition(":")
        if key in ("MemTotal", "MemAvailable"):
            info[key] = int(rest.split()[0]) * 1024
    return {"total_bytes": info.get("MemTotal"),
            "available_bytes": info.get("MemAvailable")}


class Handler(ServiceHandler):
    service_name = "sensores"

    def route(self, path, query):
        if path not in ("/", "/status"):
            return 404, {"error": "not_found"}
        usage = shutil.disk_usage(DATA)
        uptime = _read("/proc/uptime")
        load = os.getloadavg() if hasattr(os, "getloadavg") else None
        return 200, {
            "service": "sensores", "at": int(time.time()),
            "battery": _battery(), "thermal": _thermal(),
            "memory": _memory(),
            "disk": {"free_bytes": usage.free,
                     "total_bytes": usage.total},
            "uptime_seconds": (float(uptime.split()[0])
                               if uptime else None),
            "load_average": list(load) if load else None,
            "cpu_count": os.cpu_count(),
            "note": "null = el sistema no lo expone a Termux/sin root",
        }


if __name__ == "__main__":
    serve(Handler)
