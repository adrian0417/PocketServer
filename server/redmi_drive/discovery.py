from __future__ import annotations

import json
import socket
import struct
import threading
import time

from . import (ACCEPTED_SERVICE_NAMES, MDNS_SERVICE_TYPE,
               MDNS_SERVICE_TYPES, __version__)
from .config import Config
from .services.stats import StatsService


class DiscoveryService:
    """mDNS/DNS-SD announcement plus UDP broadcast fallback (stdlib only)."""

    def __init__(self, config: Config, stats: StatsService):
        self.config = config
        self.stats = stats

    def start(self) -> None:
        if getattr(self.config, "discovery_mdns", True):
            self.start_mdns_responder()
        if getattr(self.config, "discovery_udp", True):
            self.start_broadcast_responder()

    @staticmethod
    def _dns_name(name: str) -> bytes:
        out = bytearray()
        for label in name.rstrip(".").split("."):
            raw = label.encode("utf-8")[:63]
            out.append(len(raw))
            out.extend(raw)
        out.append(0)
        return bytes(out)


    @staticmethod
    def _read_dns_name(packet: bytes, offset: int) -> tuple[str, int]:
        labels: list[str] = []
        jumped = False
        next_offset = offset
        seen = 0
        while offset < len(packet) and seen < 32:
            length = packet[offset]
            if length == 0:
                offset += 1
                if not jumped:
                    next_offset = offset
                break
            if length & 0xC0 == 0xC0:
                if offset + 1 >= len(packet):
                    break
                pointer = ((length & 0x3F) << 8) | packet[offset + 1]
                if not jumped:
                    next_offset = offset + 2
                offset = pointer
                jumped = True
                seen += 1
                continue
            offset += 1
            labels.append(packet[offset:offset + length].decode("utf-8", "replace"))
            offset += length
            seen += 1
        return ".".join(labels), next_offset


    @staticmethod
    def _dns_record(name: str, rtype: int, rdata: bytes, ttl: int = 120,
                    cache_flush: bool = False) -> bytes:
        rclass = 0x8001 if cache_flush else 1
        return DiscoveryService._dns_name(name) + struct.pack(">HHIH", rtype, rclass, ttl, len(rdata)) + rdata


    @staticmethod
    def _local_ip_towards(peer_ip: str) -> str | None:
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
                sock.connect((peer_ip, 5353))
                ip = sock.getsockname()[0]
                return ip if ip and not ip.startswith("127.") else None
        except OSError:
            return None


    def _mdns_response(self, query: bytes, peer_ip: str) -> tuple[bytes, bool] | None:
        """Construye respuesta DNS-SD o None si la consulta no es para nosotros.

        Devuelve también si el cliente pidió respuesta unicast (bit QU).
        Solo biblioteca estándar: suficiente para PTR/SRV/TXT/A de un servicio.
        """
        if len(query) < 12:
            return None
        txid, flags, qdcount = struct.unpack(">HHH", query[:6])
        if flags & 0x8000 or qdcount == 0:  # ya es respuesta o no pregunta nada
            return None
        offset = 12
        questions: list[tuple[str, int, int]] = []
        for _ in range(qdcount):
            name, offset = self._read_dns_name(query, offset)
            if offset + 4 > len(query):
                return None
            qtype, qclass = struct.unpack(">HH", query[offset:offset + 4])
            offset += 4
            questions.append((name.lower().rstrip("."), qtype, qclass))
        short = self.config.server_id.replace("-", "")[:8] or "nest"
        instances = {t: f"NestStore-{short}.{t}" for t in MDNS_SERVICE_TYPES}
        host_name = f"neststore-{short}.local"
        legacy_host = f"redmi-drive-{short}.local"
        relevant = set(MDNS_SERVICE_TYPES) | {i.lower() for i in instances.values()} | {
            host_name, legacy_host, "_services._dns-sd._udp.local"}
        if not any(name in relevant for name, _, _ in questions):
            return None
        unicast = any(qclass & 0x8000 for _, _, qclass in questions)
        answers: list[bytes] = []
        additionals: list[bytes] = []
        txt = b"".join(
            bytes([len(item)]) + item
            for item in (
                f"server_id={self.config.server_id}".encode(),
                f"version={__version__}".encode(),
                b"path=/health",
                b"api=v1",
                f"profile={getattr(self.config, 'effective_profile', '') or 'auto'}".encode(),
                f"node_id={self.config.server_id}".encode(),
                *self._cluster_txt(),
            )
        )
        srv = struct.pack(">HHH", 0, 0, self.config.port) + self._dns_name(host_name)
        ptrs = {t: self._dns_record(t, 12, self._dns_name(i)) for t, i in instances.items()}
        srv_recs = {i.lower(): self._dns_record(i, 33, srv, cache_flush=True) for i in instances.values()}
        txt_recs = {i.lower(): self._dns_record(i, 16, txt, cache_flush=True) for i in instances.values()}
        ip = self._local_ip_towards(peer_ip)
        a_rec = None
        if ip:
            try:
                a_rec = self._dns_record(host_name, 1, socket.inet_aton(ip), cache_flush=True)
            except OSError:
                a_rec = None
        for name, qtype, _ in questions:
            if name == "_services._dns-sd._udp.local" and qtype in (12, 255):
                answers.extend(self._dns_record(name, 12, self._dns_name(t)) for t in MDNS_SERVICE_TYPES)
            if name in ptrs and qtype in (12, 255):
                inst = instances[name].lower(); answers.append(ptrs[name])
                additionals.extend([srv_recs[inst], txt_recs[inst]])
                if a_rec: additionals.append(a_rec)
            if name in srv_recs and qtype in (33, 255):
                answers.append(srv_recs[name])
                if a_rec: additionals.append(a_rec)
            if name in txt_recs and qtype in (16, 255): answers.append(txt_recs[name])
            if name in (host_name, legacy_host) and qtype in (1, 255) and a_rec:
                answers.append(self._dns_record(name, 1, socket.inet_aton(ip), cache_flush=True))
        if not answers:
            return None
        # Deduplicar conservando orden.
        answers = list(dict.fromkeys(answers))
        additionals = [r for r in dict.fromkeys(additionals) if r not in answers]
        header = struct.pack(
            ">HHHHHH", txid, 0x8400, 0, len(answers), 0, len(additionals))
        return header + b"".join(answers + additionals), unicast


    def _cluster_txt(self) -> tuple[bytes, ...]:
        cluster = getattr(self.stats, "cluster", None)
        if cluster is None:
            return ()
        try:
            state = cluster.state()
            return (f"cluster_id={state['cluster_id']}".encode(),
                    f"role={state['role']}".encode())
        except Exception:
            return ()

    def _mdns_announcement(self, peer_ip: str = "192.168.1.1", service_type: str = MDNS_SERVICE_TYPE) -> bytes | None:
        query = struct.pack(">HHHHHH", 0, 0, 1, 0, 0, 0) + self._dns_name(
            service_type) + struct.pack(">HH", 12, 1)
        built = self._mdns_response(query, peer_ip)
        return built[0] if built else None


    def start_mdns_responder(self, ) -> None:
        """Anuncia _neststore._tcp y alias legacy _redmidrive._tcp por mDNS; si Android/Termux lo bloquea, el
        servidor sigue y la APK usa broadcast UDP / última IP / escaneo LAN."""
        def run() -> None:
            try:
                sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                try:
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
                except (AttributeError, OSError):
                    pass
                sock.bind(("", 5353))
                membership = struct.pack(
                    "4s4s", socket.inet_aton("224.0.0.251"),
                    socket.inet_aton("0.0.0.0"))
                sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, membership)
                sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 255)
                sock.settimeout(30)
            except OSError as exc:
                print(f"mDNS no disponible ({exc}); descubrimiento por fallback LAN", flush=True)
                return
            print(f"mDNS: anunciando {MDNS_SERVICE_TYPES} en el puerto {self.config.port}", flush=True)
            last_announce = 0.0
            while True:
                try:
                    packet, addr = sock.recvfrom(4096)
                except socket.timeout:
                    packet, addr = b"", ("", 0)
                except OSError:
                    continue
                if packet:
                    try:
                        built = self._mdns_response(packet, addr[0])
                        if built:
                            response, unicast = built
                            target = addr if unicast else ("224.0.0.251", 5353)
                            sock.sendto(response, target)
                    except Exception:
                        pass
                if time.time() - last_announce >= 60:
                    last_announce = time.time()
                    for service_type in MDNS_SERVICE_TYPES:
                        announcement = self._mdns_announcement(addr[0] or "192.168.1.1", service_type)
                        if announcement:
                            try: sock.sendto(announcement, ("224.0.0.251", 5353))
                            except OSError: pass
        threading.Thread(target=run, name="mdns-responder", daemon=True).start()


    def _broadcast_payload(self, request: dict) -> dict:
        return {**self.stats.health(), "port": self.config.port, "nonce": request.get("nonce", "")}


    def start_broadcast_responder(self, ) -> None:
        """Fallback LAN: responde a broadcast UDP con identidad no secreta.

        La APK no envía la frase aquí; después verifica /health y la identidad
        fijada antes de usar /api/stats con autenticación.
        """
        def run() -> None:
            try:
                sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                sock.bind(("", self.config.discovery_udp_port))
            except OSError as exc:
                print(f"Broadcast de descubrimiento no disponible ({exc})", flush=True)
                return
            print(f"Descubrimiento UDP broadcast en el puerto {self.config.discovery_udp_port}", flush=True)
            while True:
                try:
                    packet, addr = sock.recvfrom(2048)
                    request = json.loads(packet.decode("utf-8"))
                    if request.get("service") not in ACCEPTED_SERVICE_NAMES:
                        continue
                    payload = self._broadcast_payload(request)
                    sock.sendto(json.dumps(payload).encode("utf-8"), addr)
                except Exception:
                    continue
        threading.Thread(target=run, name="broadcast-discovery", daemon=True).start()
