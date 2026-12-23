"""Diagnóstico: ¿la dirección es un servidor Bedrock (UDP) o Java (TCP)?

Uso: python tools/check_server.py host:puerto [host:puerto ...]
"""

import json
import socket
import struct
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from bedrock_lan_proxy import raknet  # noqa: E402


def _varint(n: int) -> bytes:
    out = b""
    while True:
        b = n & 0x7F
        n >>= 7
        out += bytes([b | (0x80 if n else 0)])
        if not n:
            return out


def _read_varint(sock) -> int:
    result = shift = 0
    while True:
        b = sock.recv(1)
        if not b:
            raise ConnectionError("conexión cerrada")
        result |= (b[0] & 0x7F) << shift
        if not b[0] & 0x80:
            return result
        shift += 7


def java_status(host: str, port: int, timeout: float = 5.0) -> dict:
    with socket.create_connection((host, port), timeout=timeout) as s:
        hs = _varint(0) + _varint(767) + _varint(len(host)) + host.encode() + struct.pack(">H", port) + _varint(1)
        s.sendall(_varint(len(hs)) + hs)
        s.sendall(_varint(1) + _varint(0))
        _read_varint(s)  # longitud del paquete
        _read_varint(s)  # id
        length = _read_varint(s)
        data = b""
        while len(data) < length:
            chunk = s.recv(length - len(data))
            if not chunk:
                break
            data += chunk
        return json.loads(data.decode("utf-8", "replace"))


def raknet_open_connection(host: str, port: int, timeout: float = 4.0) -> str:
    """Envía Open Connection Request 1 (como un cliente que quiere entrar). Un servidor RakNet
    contesta con Open Connection Reply 1 (0x06) aunque ignore los pings."""
    family, addr = raknet.resolve(host, port)
    with socket.socket(family, socket.SOCK_DGRAM) as s:
        s.settimeout(timeout / 3)
        for mtu in (1400, 1200, 576):
            pkt = bytes([0x05]) + raknet.MAGIC + bytes([11]) + bytes(mtu - 18 - 28)
            s.sendto(pkt, addr)
            try:
                data, _ = s.recvfrom(4096)
                return f"RESPONDE (paquete 0x{data[0]:02x}, {len(data)} bytes)"
            except (socket.timeout, ConnectionResetError):
                continue
    return "no responde"


def nethernet_http(host: str, port: int, timeout: float = 6.0) -> list:
    """Señalización NetherNet por HTTP(S), como hace una consola 26.60+ al entrar por IP:
    GET <esquema>://host:puerto/v1/join. Distingue «no conecta» de «conecta pero no contesta»."""
    import http.client
    import ssl

    out = []
    try:
        with socket.create_connection((host, port), timeout=timeout):
            out.append("TCP: el puerto ACEPTA conexiones")
    except Exception as exc:  # noqa: BLE001
        return [f"TCP: el puerto no acepta conexiones ({type(exc).__name__}: {exc})"]

    path = "/v1/join?version=1.26.70&protocol=2259&platform=-1&id=1234567890"
    headers = {"User-Agent": "libhttpclient/1.0.0.0"}

    def get(label: str, conn) -> None:
        try:
            conn.request("GET", path, headers=headers)
            r = conn.getresponse()
            body = r.read(1500)
            out.append(f"{label}: {r.status} {r.reason} {dict(r.getheaders())} -> {body[:900]!r}")
        except Exception as exc:  # noqa: BLE001
            out.append(f"{label}: error ({type(exc).__name__}: {exc})")
        finally:
            conn.close()

    get("HTTPS con certificado de confianza", http.client.HTTPSConnection(host, port, timeout=timeout))
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    get("HTTPS sin comprobar el certificado", http.client.HTTPSConnection(host, port, timeout=timeout, context=ctx))
    get("HTTP", http.client.HTTPConnection(host, port, timeout=timeout))
    return out


def main() -> None:
    for arg in sys.argv[1:]:
        host, port = raknet.parse_address(arg)
        print(f"== {host}:{port}")
        try:
            info, ms = raknet.query_server(host, port, timeout=6, attempts=3)
            print(f"  Bedrock (UDP): RESPONDE en {ms:.0f} ms -> {info.to_motd()}")
        except Exception as exc:  # noqa: BLE001
            print(f"  Bedrock (UDP): no responde ({exc})")
        try:
            print(f"  RakNet (intento de conexión): {raknet_open_connection(host, port)}")
        except Exception as exc:  # noqa: BLE001
            print(f"  RakNet (intento de conexión): error ({exc})")
        for line in nethernet_http(host, port):
            print(f"  NetherNet {line}")
        try:
            start = time.monotonic()
            st = java_status(host, port)
            ver = st.get("version", {})
            players = st.get("players", {})
            print(f"  Java (TCP): RESPONDE en {(time.monotonic()-start)*1000:.0f} ms -> "
                  f"versión {ver.get('name')} | {players.get('online')}/{players.get('max')} jugadores")
        except Exception as exc:  # noqa: BLE001
            print(f"  Java (TCP): no responde ({exc})")


if __name__ == "__main__":
    main()
