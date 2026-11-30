"""PhoneMic: use a phone's browser as a microphone for this PC over local Wi-Fi."""

import argparse
import asyncio
import datetime
import ipaddress
import json
import secrets
import socket
import ssl
import sys
import threading
from pathlib import Path

from aiohttp import WSMsgType, web

ROOT = Path(__file__).resolve().parent
STATIC = ROOT / "static"
DATA = ROOT / "data"  # token and certificate; never share this folder
CABLE_NAME = "CABLE Input"
CABLE_DRIVER = "(VB-Audio Virtual Cable)"  # stays the same if the device is renamed


class JitterBuffer:
    """Absorbs Wi-Fi timing wobble while keeping delay bounded (16-bit mono)."""

    def __init__(self, rate, target_ms=60, max_ms=240):
        self.bytes_per_ms = rate * 2 // 1000
        self.target = target_ms * self.bytes_per_ms
        self.limit = max_ms * self.bytes_per_ms
        self.data = bytearray()
        self.primed = False
        self.lock = threading.Lock()

    def push(self, chunk):
        with self.lock:
            self.data += chunk[: len(chunk) & ~1]
            if len(self.data) > self.limit:  # fell behind: skip to the newest audio
                del self.data[: len(self.data) - self.target]

    def pull(self, size):
        with self.lock:
            if not self.primed:
                if len(self.data) < self.target:
                    return bytes(size)
                self.primed = True
            out = bytes(self.data[:size])
            del self.data[:size]
            if len(out) < size:  # ran dry: refill before playing again
                self.primed = False
                out += bytes(size - len(out))
            return out

    def clear(self):
        with self.lock:
            self.data.clear()
            self.primed = False

    @property
    def ms(self):
        return len(self.data) // self.bytes_per_ms


def find_output(sd, name):
    """Pick the output device matching `name`, preferring the low-latency WASAPI one."""
    apis = sd.query_hostapis()
    matches = [
        (index, apis[dev["hostapi"]]["name"])
        for index, dev in enumerate(sd.query_devices())
        if dev["max_output_channels"] > 0 and name.lower() in dev["name"].lower()
    ]
    if not matches and name == CABLE_NAME:  # renamed in Windows settings
        matches = [
            (index, apis[dev["hostapi"]]["name"])
            for index, dev in enumerate(sd.query_devices())
            if dev["max_output_channels"] > 0
            and CABLE_DRIVER in dev["name"]
            and "16ch" not in dev["name"].replace(" ", "").lower()
        ]
    matches.sort(key=lambda m: "WASAPI" not in m[1])
    return matches[0] if matches else (None, None)


class AudioOut:
    def __init__(self, device_name, enabled=True):
        self.enabled = enabled
        self.stream = None
        self.buffer = None
        if not enabled:
            self.label = "no audio (test mode)"
            return
        import sounddevice as sd

        self.sd = sd
        self.device, self.api = find_output(sd, device_name)
        if self.device is None:
            sys.exit(
                f'Audio output "{device_name}" was not found.\n'
                "Install VB-CABLE (https://vb-audio.com/Cable/), restart Windows, then try again.\n"
                "Run with --list-devices to see what is available."
            )
        self.label = sd.query_devices(self.device)["name"]

    def start(self, rate):
        self.stop()
        self.buffer = JitterBuffer(rate)
        if not self.enabled:
            return
        extra = None
        if "WASAPI" in self.api:
            extra = self.sd.WasapiSettings(auto_convert=True)

        def callback(outdata, frames, _time, _status):
            outdata[:] = self.buffer.pull(len(outdata))

        self.stream = self.sd.RawOutputStream(
            samplerate=rate,
            channels=1,
            dtype="int16",
            device=self.device,
            latency="low",
            extra_settings=extra,
            callback=callback,
        )
        self.stream.start()

    def stop(self):
        if self.stream:
            self.stream.close()
            self.stream = None
        self.buffer = None


HOME_NETWORKS = tuple(
    ipaddress.ip_network(n) for n in ("192.168.0.0/16", "10.0.0.0/8", "172.16.0.0/12")
)


def is_lan(address):
    return any(ipaddress.ip_address(address) in network for network in HOME_NETWORKS)


def lan_ip():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        try:
            s.connect(("10.255.255.255", 1))  # picks the LAN interface; sends nothing
            address = s.getsockname()[0]
        except OSError:
            address = "127.0.0.1"
    if is_lan(address):
        return address
    # A VPN can own that route; the phone needs the Wi-Fi or Ethernet address instead.
    try:
        others = socket.gethostbyname_ex(socket.gethostname())[2]
    except OSError:
        others = []
    return next((a for a in others if is_lan(a)), address)


def load_token():
    path = DATA / "token.txt"
    if not path.exists():
        path.write_text(secrets.token_urlsafe(18))
    return path.read_text().strip()


def ensure_cert(ip):
    """Phone browsers only allow the mic on HTTPS, so make a local certificate."""
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID

    cert_path, key_path, ip_path = DATA / "cert.pem", DATA / "key.pem", DATA / "cert-ip.txt"
    if cert_path.exists() and key_path.exists() and ip_path.exists() and ip_path.read_text() == ip:
        return cert_path, key_path

    # Keep the same key when the IP changes: the Android app trusts this key.
    if key_path.exists():
        key = serialization.load_pem_private_key(key_path.read_bytes(), password=None)
    else:
        key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "PhoneMic")])
    now = datetime.datetime.now(datetime.timezone.utc)
    alt_names = [x509.DNSName("localhost"), x509.IPAddress(ipaddress.ip_address("127.0.0.1"))]
    if ip != "127.0.0.1":
        alt_names.append(x509.IPAddress(ipaddress.ip_address(ip)))
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=397))
        .add_extension(x509.SubjectAlternativeName(alt_names), critical=False)
        .sign(key, hashes.SHA256())
    )
    cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    key_path.write_bytes(
        key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    ip_path.write_text(ip)
    return cert_path, key_path


def key_fingerprint(cert_path):
    """SHA-256 of the certificate's public key, carried in the pairing link."""
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization

    public = x509.load_pem_x509_certificate(cert_path.read_bytes()).public_key()
    digest = hashes.Hash(hashes.SHA256())
    digest.update(
        public.public_bytes(
            serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
        )
    )
    return digest.finalize().hex()


def make_app(audio, token):
    active = {"ws": None}

    async def index(_request):
        return web.FileResponse(STATIC / "index.html")

    async def socket_handler(request):
        ws = web.WebSocketResponse(max_msg_size=64 * 1024, heartbeat=10)
        await ws.prepare(request)

        # The first message must prove the phone scanned this PC's link.
        try:
            hello = await ws.receive_json(timeout=5)
            offered = str(hello["token"]).encode()
            rate = int(hello["rate"])
        except (asyncio.TimeoutError, KeyError, TypeError, ValueError):
            await ws.close(code=4000, message=b"bad hello")
            return ws
        if not secrets.compare_digest(offered, token.encode()):
            await ws.close(code=4001, message=b"bad token")
            return ws
        if not 8000 <= rate <= 96000:
            await ws.close(code=4000, message=b"bad rate")
            return ws

        previous, active["ws"] = active["ws"], ws
        if previous is not None and not previous.closed:
            await previous.close(code=4002, message=b"replaced")
        try:
            audio.start(rate)
        except Exception as error:  # report device failures to the phone
            print(f"Audio device error: {error}")
            await ws.close(code=4003, message=b"audio device error")
            return ws

        await ws.send_json({"type": "ready", "pc": socket.gethostname(), "device": audio.label})
        print(f"Phone connected from {request.remote} ({rate} Hz)")
        try:
            async for message in ws:
                if active["ws"] is not ws:
                    break
                if message.type == WSMsgType.BINARY:
                    audio.buffer.push(message.data)
                elif message.type == WSMsgType.TEXT:
                    try:
                        body = json.loads(message.data)
                    except ValueError:
                        continue
                    if not isinstance(body, dict):
                        continue
                    if body.get("type") == "ping":
                        await ws.send_json(
                            {"type": "pong", "t": body.get("t"), "buffer": audio.buffer.ms}
                        )
                    elif body.get("type") == "mute":
                        audio.buffer.clear()
        finally:
            if active["ws"] is ws:
                active["ws"] = None
                audio.stop()
                print("Phone disconnected")
        return ws

    @web.middleware
    async def no_cache(request, handler):
        response = await handler(request)
        if not response.prepared:
            response.headers["Cache-Control"] = "no-store"
        return response

    app = web.Application(middlewares=[no_cache])
    app.router.add_get("/", index)
    app.router.add_get("/ws", socket_handler)
    app.router.add_static("/static", STATIC)
    return app


def show_link(url):
    print("\nScan with your phone (same Wi-Fi as this PC):\n")
    try:
        import qrcode

        code = qrcode.QRCode(border=2)
        code.add_data(url)
        code.print_ascii(invert=True)
    except ImportError:
        print("(install 'qrcode' to see a QR code here)")
    print(f"\n  {url}\n")
    print("Keep this link private. Press Ctrl+C to stop.\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=8443)
    parser.add_argument("--device", default=CABLE_NAME, help="part of the output device name")
    parser.add_argument("--list-devices", action="store_true")
    parser.add_argument("--no-audio", action="store_true", help="test mode: discard audio")
    args = parser.parse_args()

    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    if args.list_devices:
        import sounddevice as sd

        print(sd.query_devices())
        return

    DATA.mkdir(exist_ok=True)
    audio = AudioOut(args.device, enabled=not args.no_audio)
    token = load_token()
    ip = lan_ip()
    cert, key = ensure_cert(ip)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert, key)

    print(f"PhoneMic is sending phone audio to: {audio.label}")
    show_link(f"https://{ip}:{args.port}/#t={token}&f={key_fingerprint(cert)}")
    web.run_app(
        make_app(audio, token),
        host="0.0.0.0",
        port=args.port,
        ssl_context=context,
        print=None,
        access_log=None,
    )


if __name__ == "__main__":
    main()
