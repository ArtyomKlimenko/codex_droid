"""One PC key and a self-signed leaf certificate per advertised address."""

import contextlib
import hashlib
import ssl
import textwrap
from datetime import datetime, timedelta, timezone
from ipaddress import IPv4Address, IPv4Network
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

from .storage import private_write

NETWORKS = tuple(
    IPv4Network(s)
    for s in ("127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10")
)


def private_ip(value):
    address = IPv4Address(value)
    if not any(address in network for network in NETWORKS):
        raise ValueError("Choose one LAN, private overlay or loopback IPv4 address.")
    return str(address)


def _leaf(key, host, expires=None):
    address: x509.IPAddress | x509.DNSName
    try:
        address = x509.IPAddress(IPv4Address(host))
    except ValueError:
        address = x509.DNSName(host)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Codex Droid")])
    now = datetime.now(timezone.utc)
    return (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(days=1))
        .not_valid_after(expires or now + timedelta(days=1825))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(x509.SubjectAlternativeName([address]), critical=False)
        .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
        .sign(key, hashes.SHA256())
    )


def generate(root: Path, host: str):
    """Call only while holding the service lock. Keep the key and cert together."""
    key = ec.generate_private_key(ec.SECP256R1())
    cert = _leaf(key, private_ip(host))
    pem = cert.public_bytes(serialization.Encoding.PEM) + key.private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()
    )
    private_write(root / "identity.pem", pem.decode("ascii"))
    return cert


def certificate(root: Path):
    return x509.load_pem_x509_certificate((root / "identity.pem").read_bytes())


def fingerprint(cert):
    # The phone pins the entire certificate. Show an 80-bit comparison string.
    return " ".join(textwrap.wrap(cert.fingerprint(hashes.SHA256()).hex()[:20].upper(), 4))


def identity(root: Path, host: str):
    if (root / "identity.pem").exists():
        cert = certificate(root)
        names = cert.extensions.get_extension_for_class(x509.SubjectAlternativeName)
        if IPv4Address(host) in names.value.get_values_for_type(
            x509.IPAddress
        ) and cert.not_valid_after_utc > datetime.now(timezone.utc):
            return cert
        raise ValueError(
            "The PC address or certificate changed. Use 'codex-droid reset' first, then pair again."
        )
    return generate(root, host)


def _path(root, name):
    if not name:
        return root / "identity.pem"
    original = certificate(root)
    names = original.extensions.get_extension_for_class(x509.SubjectAlternativeName)
    if any(str(item.value) == name for item in names.value):
        return root / "identity.pem"
    label = hashlib.sha256(name.encode("ascii")).hexdigest()
    return root / "routes" / (label + ".crt")


def _matches(cert, primary, name):
    """Keep the saved pin only when it belongs to this PC and this exact route."""
    now = datetime.now(timezone.utc)
    if not cert.not_valid_before_utc <= now < cert.not_valid_after_utc <= primary.not_valid_after_utc:
        return False
    try:
        names = cert.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
    except x509.ExtensionNotFound:
        return False
    return cert.public_key() == primary.public_key() and len(names) == 1 and str(names[0].value) == name


def route_certificate(root, name, *, create=True):
    """Only serve creates a new leaf. Pair/check must show the exact existing one."""
    primary = certificate(root)
    if primary.not_valid_before_utc > datetime.now(timezone.utc):
        raise ValueError("The PC certificate is not valid yet. Check the system clock.")
    if primary.not_valid_after_utc <= datetime.now(timezone.utc):
        raise ValueError("The PC certificate expired. Stop the bridge, reset and pair again.")
    path = _path(root, name)
    if path == root / "identity.pem":
        return primary
    if path.exists():
        with contextlib.suppress(ValueError):
            existing = x509.load_pem_x509_certificate(path.read_bytes())
            if _matches(existing, primary, name):
                return existing
    if not create:
        raise ValueError("Restart codex-droid to create a certificate for this address.")
    path.parent.mkdir(mode=0o700, exist_ok=True)
    key = serialization.load_pem_private_key((root / "identity.pem").read_bytes(), password=None)
    if key.public_key() != primary.public_key():
        raise ValueError("The PC key and its certificate do not match.")
    cert = _leaf(key, name, primary.not_valid_after_utc)
    private_write(path, cert.public_bytes(serialization.Encoding.PEM).decode("ascii"))
    return cert


def tls_context(root: Path, name=None):
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(_path(root, name), root / "identity.pem")
    return ctx
