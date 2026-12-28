"""Local CA and SAN TLS certificate generator for HTTPS Wi-Fi mobile cameras."""

from __future__ import annotations

import datetime as dt
import ipaddress
import socket
import ssl
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID


def _utc_now() -> dt.datetime:
    return dt.datetime.now(dt.timezone.utc)


def ensure_lan_certificates(certs_dir: Path, lan_ips: list[str]) -> tuple[Path, Path, Path]:
    """Ensure a local root CA and leaf TLS cert covering current LAN IPs exist.

    Returns ``(ca_cert_path, server_cert_path, server_key_path)``.
    """
    certs_dir.mkdir(parents=True, exist_ok=True)
    ca_key_path = certs_dir / "phonecam-ca.key"
    ca_cert_path = certs_dir / "phonecam-ca.pem"
    server_key_path = certs_dir / "server.key"
    server_cert_path = certs_dir / "server.pem"
    san_meta_path = certs_dir / "san-ips.txt"

    normalized_ips = sorted({ip for ip in lan_ips if ip} | {"127.0.0.1"})
    hostname = socket.gethostname()
    expected_san_sig = ",".join(normalized_ips) + f"|{hostname}"

    # 1. Generate or load local root CA
    if ca_key_path.exists() and ca_cert_path.exists():
        ca_key = serialization.load_pem_private_key(ca_key_path.read_bytes(), password=None)
        ca_cert = x509.load_pem_x509_certificate(ca_cert_path.read_bytes())
    else:
        ca_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        ca_name = x509.Name(
            [
                x509.NameAttribute(NameOID.ORGANIZATION_NAME, "PhoneCam Studio"),
                x509.NameAttribute(NameOID.COMMON_NAME, "PhoneCam Studio Local Root CA"),
            ]
        )
        now = _utc_now()
        ca_cert = (
            x509.CertificateBuilder()
            .subject_name(ca_name)
            .issuer_name(ca_name)
            .public_key(ca_key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - dt.timedelta(days=1))
            .not_valid_after(now + dt.timedelta(days=1825))
            .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
            .add_extension(
                x509.KeyUsage(
                    digital_signature=True,
                    key_cert_sign=True,
                    crl_sign=True,
                    key_encipherment=False,
                    content_commitment=False,
                    data_encipherment=False,
                    key_agreement=False,
                    encipher_only=False,
                    decipher_only=False,
                ),
                critical=True,
            )
            .add_extension(
                x509.SubjectKeyIdentifier.from_public_key(ca_key.public_key()),
                critical=False,
            )
            .sign(ca_key, hashes.SHA256())
        )
        ca_key_path.write_bytes(
            ca_key.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.TraditionalOpenSSL,
                serialization.NoEncryption(),
            )
        )
        ca_cert_path.write_bytes(ca_cert.public_bytes(serialization.Encoding.PEM))

    # 2. Reuse leaf cert if SAN list still matches and not expiring soon
    if (
        server_key_path.exists()
        and server_cert_path.exists()
        and san_meta_path.exists()
        and san_meta_path.read_text(encoding="utf-8").strip() == expected_san_sig
    ):
        existing = x509.load_pem_x509_certificate(server_cert_path.read_bytes())
        if existing.not_valid_after_utc > _utc_now() + dt.timedelta(days=14):
            return ca_cert_path, server_cert_path, server_key_path

    # 3. Generate leaf TLS cert signed by our local CA
    server_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    san_entries: list[x509.GeneralName] = [
        x509.DNSName("localhost"),
        x509.DNSName("phonecam.local"),
    ]
    if hostname and hostname != "localhost":
        san_entries.append(x509.DNSName(hostname))
        if not hostname.endswith(".local"):
            san_entries.append(x509.DNSName(f"{hostname}.local"))
    for ip_str in normalized_ips:
        try:
            san_entries.append(x509.IPAddress(ipaddress.ip_address(ip_str)))
        except ValueError:
            continue
    try:
        san_entries.append(x509.IPAddress(ipaddress.ip_address("::1")))
    except ValueError:
        pass

    now = _utc_now()
    subject = x509.Name(
        [
            x509.NameAttribute(NameOID.ORGANIZATION_NAME, "PhoneCam Studio"),
            x509.NameAttribute(NameOID.COMMON_NAME, "PhoneCam Studio Local Server"),
        ]
    )
    server_cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(ca_cert.subject)
        .public_key(server_key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - dt.timedelta(days=1))
        .not_valid_after(now + dt.timedelta(days=395))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(x509.SubjectAlternativeName(san_entries), critical=False)
        .add_extension(
            x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]),
            critical=False,
        )
        .add_extension(
            x509.KeyUsage(
                digital_signature=True,
                key_encipherment=True,
                content_commitment=False,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=False,
                crl_sign=False,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .sign(ca_key, hashes.SHA256())
    )

    server_key_path.write_bytes(
        server_key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.TraditionalOpenSSL,
            serialization.NoEncryption(),
        )
    )
    server_cert_path.write_bytes(server_cert.public_bytes(serialization.Encoding.PEM))
    san_meta_path.write_text(expected_san_sig, encoding="utf-8")
    return ca_cert_path, server_cert_path, server_key_path


def build_ssl_context(server_cert_path: Path, server_key_path: Path) -> ssl.SSLContext:
    """Create a hardened TLS server context for aiohttp."""
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(certfile=str(server_cert_path), keyfile=str(server_key_path))
    return ctx
