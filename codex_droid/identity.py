"""One private IPv4 listener with a per-installation, self-signed TLS identity."""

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


def generate(root: Path, host: str):
    """Call only while holding the service lock. Keep the key and cert together."""
    address = IPv4Address(private_ip(host))
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Codex Droid")])
    now = datetime.now(timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(days=1))
        .not_valid_after(now + timedelta(days=1825))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(x509.SubjectAlternativeName([x509.IPAddress(address)]), critical=False)
        .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
        .sign(key, hashes.SHA256())
    )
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


def tls_context(root: Path):
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(root / "identity.pem")
    return ctx
