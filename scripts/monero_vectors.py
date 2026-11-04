#!/usr/bin/env python3
"""Independent Monero/p2pgate encoding vectors.

This script is the Python reference for `phase-0-monero-encoding.md`. It
does not import the Kotlin code. It decodes Monero addresses with an
independent block-base58 implementation, validates the Keccak-256 checksum
through the `openssl` CLI, and computes BLAKE2b-256 with hashlib.

Usage:
    python3 scripts/monero_vectors.py --write
    python3 scripts/monero_vectors.py --check

`--write` regenerates the JSON under
`oracle-monero/src/test/resources/vectors/`. `--check` recomputes and
compares, exiting non-zero on any difference.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import sys
from pathlib import Path

# --- base58 ---------------------------------------------------------------

ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
REVERSE = {c: i for i, c in enumerate(ALPHABET)}
ENCODED_BLOCK_SIZES = [0, 2, 3, 5, 6, 7, 9, 10, 11]
DECODED_BLOCK_SIZES = {0: 0, 2: 1, 3: 2, 5: 3, 6: 4, 7: 5, 9: 6, 10: 7, 11: 8}


def _encode_block(block: bytes) -> str:
    size = len(block)
    num = int.from_bytes(block, "big")
    out = [ALPHABET[0]] * ENCODED_BLOCK_SIZES[size]
    i = ENCODED_BLOCK_SIZES[size] - 1
    while i >= 0:
        out[i] = ALPHABET[num % 58]
        num //= 58
        i -= 1
    return "".join(out)


def base58_encode(data: bytes) -> str:
    full, rem = divmod(len(data), 8)
    parts = [_encode_block(data[i * 8 : (i + 1) * 8]) for i in range(full)]
    if rem:
        parts.append(_encode_block(data[full * 8 :]))
    return "".join(parts)


def _decode_block(block: str, size: int) -> bytes:
    num = 0
    for c in block:
        if c not in REVERSE:
            raise ValueError(f"invalid base58 character {c!r}")
        num = num * 58 + REVERSE[c]
    if size < 8 and num >= (1 << (8 * size)):
        raise ValueError("base58 block overflow")
    return num.to_bytes(size, "big")


def base58_decode(s: str) -> bytes:
    full, rem = divmod(len(s), 11)
    if rem == 0:
        if full == 0:
            return b""
        full -= 1
        rem = 11
    if rem not in DECODED_BLOCK_SIZES:
        raise ValueError(f"invalid base58 block length {rem}")
    out = bytearray()
    for i in range(full):
        out += _decode_block(s[i * 11 : (i + 1) * 11], 8)
    if rem:
        out += _decode_block(s[full * 11 :], DECODED_BLOCK_SIZES[rem])
    if base58_encode(bytes(out)) != s:
        raise ValueError("non-canonical base58")
    return bytes(out)


# --- keccak / blake2b -----------------------------------------------------


def keccak256(data: bytes) -> bytes:
    return subprocess.run(
        ["openssl", "dgst", "-keccak-256", "-binary"],
        input=data,
        stdout=subprocess.PIPE,
        check=True,
    ).stdout


def blake2b256(data: bytes) -> bytes:
    return hashlib.blake2b(data, digest_size=32).digest()


# --- addresses ------------------------------------------------------------

PREFIXES = {
    18: ("mainnet", "standard"),
    19: ("mainnet", "integrated"),
    42: ("mainnet", "subaddress"),
    53: ("testnet", "standard"),
    54: ("testnet", "integrated"),
    63: ("testnet", "subaddress"),
    24: ("stagenet", "standard"),
    25: ("stagenet", "integrated"),
    36: ("stagenet", "subaddress"),
}

NETWORK_CODES = {"mainnet": 0, "stagenet": 1, "testnet": 2}

# Public vectors from ~/crypto/monero/tests/functional_tests/validate_address.py
ADDRESSES = [
    ("mainnet-standard-1", "42ey1afDFnn4886T7196doS9GPMzexD9gXpsZJDwVjeRVdFCSoHnv7KPbBeGpzJBzHRCAs9UxqeoyFQMYbqSWYTfJJQAWDm"),
    ("mainnet-standard-2", "44Kbx4sJ7JDRDV5aAhLJzQCjDz2ViLRduE3ijDZu3osWKBjMGkV1XPk4pfDUMqt1Aiezvephdqm6YD19GKFD9ZcXVUTp6BW"),
    ("testnet-standard-1", "9ujeXrjzf7bfeK3KZdCqnYaMwZVFuXemPU8Ubw335rj2FN1CdMiWNyFV3ksEfMFvRp9L9qum5UxkP5rN9aLcPxbH1au4WAB"),
    ("stagenet-standard-1", "53teqCAESLxeJ1REzGMAat1ZeHvuajvDiXqboEocPaDRRmqWoVPzy46GLo866qRFjbNhfkNckyhST3WEvBviDwpUDd7DSzB"),
    ("mainnet-integrated-1", "4BxSHvcgTwu25WooY4BVmgdcKwZu5EksVZSZkDd6ooxSVVqQ4ubxXkhLF6hEqtw96i9cf3cVfLw8UWe95bdDKfRQeYtPwLm1Jiw7AKt2LY"),
    ("mainnet-subaddress-1", "8AsN91rznfkBGTY8psSNkJBg9SZgxxGGRUhGwRptBhgr5XSQ1XzmA9m8QAnoxydecSh5aLJXdrgXwTDMMZ1AuXsN1EX5Mtm"),
    ("mainnet-subaddress-2", "86kKnBKFqzCLxtK1Jmx2BkNBDBSMDEVaRYMMyVbeURYDWs8uNGDZURKCA5yRcyMxHzPcmCf1q2fSdhQVcaKsFrtGRsdGfNk"),
    ("testnet-integrated-1", "AApMA1VuhiCaHzr5X2KXi2Zc9oJ3VaGjkfChxxpRpxkyKf1NetvbRbQTbFMrGkr85DjnEH7JsBaoUFsgKwZnmtnVWnoB8MDotCsLb7eWwz"),
    ("testnet-subaddress-1", "BdKg9udkvckC5T58a8Nmtb6BNsgRAxs7uA2D49sWNNX5HPW5Us6Wxu8QMXrnSx3xPBQQ2iu9kwEcRGAoiz6EPmcZKbF62GS"),
    ("testnet-subaddress-2", "BcFvPa3fT4gVt5QyRDe5Vv7VtUFao9ci8NFEy3r254KF7R1N2cNB5FYhGvrHbMStv4D6VDzZ5xtxeKV8vgEPMnDcNFuwZb9"),
    ("stagenet-integrated-1", "5K8mwfjumVseCcQEjNbf59Um6R9NfVUNkHTLhhPCmNvgDLVS88YW5tScnm83rw9mfgYtchtDDTW5jEfMhygi27j1QYphX38hg6m4VMtN29"),
    ("stagenet-subaddress-1", "73LhUiix4DVFMcKhsPRG51QmCsv8dYYbL6GcQoLwEEFvPvkVvc7BhebfA4pnEFF9Lq66hwvLqBvpHjTcqvpJMHmmNjPPBqa"),
    ("stagenet-subaddress-2", "7A1Hr63MfgUa8pkWxueD5xBqhQczkusYiCMYMnJGcGmuQxa7aDBxN1G7iCuLCNB3VPeb2TW7U9FdxB27xKkWKfJ8VhUZthF"),
]


def decode_address(address: str) -> dict:
    raw = base58_decode(address)
    if len(raw) not in (69, 77):
        raise ValueError(f"bad address length {len(raw)}")
    tag = raw[0]
    if tag & 0x80:
        raise ValueError("multi-byte varint prefix is not supported")
    if tag not in PREFIXES:
        raise ValueError(f"unknown prefix {tag}")
    network, kind = PREFIXES[tag]
    expected_len = 77 if kind == "integrated" else 69
    if len(raw) != expected_len:
        raise ValueError(f"{kind} address must be {expected_len} bytes")
    checksum = keccak256(raw[:-4])[:4]
    if checksum != raw[-4:]:
        raise ValueError("bad checksum")
    return {
        "address": address,
        "network": network,
        "kind": kind,
        "bytes": raw.hex(),
    }


# --- hashes and messages ---------------------------------------------------

ADDRESS_DOMAIN = b"ergo-intent/monero-address/v1"
RECIPIENT_DOMAIN = b"ergo-intent/monero-recipient/v1"
EVENT_DOMAIN = b"ergo-intent/monero-event/v1"
INTENT_PREFIX = "ergo-intent/monero-payment/v1:"
P2PGATE_PREFIX = "p2pgate/monero-payment/v1:"

INVOICE = bytes(range(32))
NONCE = bytes(range(0xA0, 0xB0))
TXID = b"\x11" * 32
AMOUNT = 1_000_000_000_000  # 1 XMR in piconero
HEIGHT = 3_000_000


def address_hash(raw: bytes, invoice: bytes = INVOICE) -> bytes:
    return blake2b256(ADDRESS_DOMAIN + raw + invoice)


def recipient_hash(raw: bytes, nonce: bytes = NONCE, amount: int = AMOUNT) -> bytes:
    return blake2b256(RECIPIENT_DOMAIN + raw + nonce + amount.to_bytes(8, "big"))


def event_bytes(network: str, ah: bytes, invoice: bytes, txid: bytes, amount: int, height: int) -> bytes:
    if amount <= 0:
        raise ValueError("amount must be positive")
    return (
        EVENT_DOMAIN
        + bytes([1, 1, NETWORK_CODES[network]])
        + ah
        + invoice
        + txid
        + amount.to_bytes(8, "big")
        + height.to_bytes(8, "big")
    )


def deal_terms_v2(nonce: bytes, amount: int, fiat_amount: int, currency: bytes,
                  buyer: bytes, seller: bytes, expiry: int, rh: bytes) -> bytes:
    if len(nonce) != 16 or len(currency) != 3 or len(buyer) != 33 or len(seller) != 33 or len(rh) != 32:
        raise ValueError("bad field length")
    return (
        bytes([2])
        + nonce
        + bytes([3, 3])
        + amount.to_bytes(8, "big")
        + fiat_amount.to_bytes(8, "big")
        + currency
        + buyer
        + seller
        + expiry.to_bytes(4, "big")
        + rh
    )


def deal_terms_v1(nonce: bytes, amount: int, fiat_amount: int, currency: bytes,
                  buyer: bytes, seller: bytes, expiry: int) -> bytes:
    return (
        bytes([1])
        + nonce
        + bytes([1, 1])
        + amount.to_bytes(8, "big")
        + fiat_amount.to_bytes(8, "big")
        + currency
        + buyer
        + seller
        + expiry.to_bytes(4, "big")
    )


def build_vectors() -> dict:
    decoded = {}
    for name, address in ADDRESSES:
        info = decode_address(address)
        info["name"] = name
        decoded[name] = info

    hash_vectors = []
    for name, info in decoded.items():
        if info["kind"] == "integrated":
            continue
        raw = bytes.fromhex(info["bytes"])
        hash_vectors.append({
            "name": name,
            "address": info["address"],
            "invoice": INVOICE.hex(),
            "addressHash": address_hash(raw).hex(),
            "nonce": NONCE.hex(),
            "amount": str(AMOUNT),
            "recipientHash": recipient_hash(raw).hex(),
        })

    # Event vectors: one per network; use the first standard/subaddress address.
    event_specs = [
        ("event-mainnet-standard", "mainnet-standard-1", AMOUNT, HEIGHT),
        ("event-stagenet-subaddress", "stagenet-subaddress-1", 123_456_789_012, 3_100_000),
        ("event-testnet-standard", "testnet-standard-1", 1, 3_200_000),
        ("event-u64-boundary", "mainnet-standard-1", 1 << 63, 3_300_000),
    ]
    events = []
    for name, address_name, amount, height in event_specs:
        info = decoded[address_name]
        raw = bytes.fromhex(info["bytes"])
        ah = address_hash(raw)
        body = event_bytes(info["network"], ah, INVOICE, TXID, amount, height)
        events.append({
            "name": name,
            "address": info["address"],
            "version": 1,
            "eventType": 1,
            "invoice": INVOICE.hex(),
            "txid": TXID.hex(),
            "amount": str(amount),
            "height": str(height),
            "addressHash": ah.hex(),
            "bytes": body.hex(),
            "id": blake2b256(body).hex(),
        })

    # Deal terms: one XMR v2 vector bound to the stagenet subaddress, one to
    # mainnet, plus the legacy USDT v1 vector.
    buyer = b"\x02" + b"\x11" * 32
    seller = b"\x03" + b"\x22" * 32
    currency = b"USD"

    def v2(name: str, address_name: str, amount: int, fiat_amount: int, expiry: int) -> dict:
        info = decoded[address_name]
        raw = bytes.fromhex(info["bytes"])
        rh = recipient_hash(raw, NONCE, amount)
        body = deal_terms_v2(NONCE, amount, fiat_amount, currency, buyer, seller, expiry, rh)
        return {
            "name": name,
            "address": info["address"],
            "nonce": NONCE.hex(),
            "amount": str(amount),
            "fiatAmount": str(fiat_amount),
            "fiatCurrency": currency.decode(),
            "buyerPubKey": buyer.hex(),
            "sellerPubKey": seller.hex(),
            "quoteExpiry": expiry,
            "recipientHash": rh.hex(),
            "bytes": body.hex(),
            "dealId": blake2b256(body).hex(),
        }

    deals = [
        v2("xmr-v2-stagenet", "stagenet-subaddress-1", AMOUNT, 15_600, 1_800_000_000),
        v2("xmr-v2-mainnet", "mainnet-standard-1", 250_000_000_000, 4_900, 1_800_000_100),
    ]
    v1_body = deal_terms_v1(NONCE, 50_000_000, 15_600, b"EGP", buyer, seller, 1_800_000_000)
    deals.append({
        "name": "usdt-v1-legacy",
        "address": None,
        "nonce": NONCE.hex(),
        "amount": "50000000",
        "fiatAmount": "15600",
        "fiatCurrency": "EGP",
        "buyerPubKey": buyer.hex(),
        "sellerPubKey": seller.hex(),
        "quoteExpiry": 1_800_000_000,
        "recipientHash": None,
        "bytes": v1_body.hex(),
        "dealId": blake2b256(v1_body).hex(),
    })

    first_deal_id = bytes.fromhex(deals[0]["dealId"])
    messages = [
        {
            "name": "intent-invoice",
            "input": INVOICE.hex(),
            "message": INTENT_PREFIX + INVOICE.hex(),
        },
        {
            "name": "p2pgate-deal",
            "input": first_deal_id.hex(),
            "message": P2PGATE_PREFIX + first_deal_id.hex(),
        },
    ]

    return {
        "format": 1,
        "generatedBy": "scripts/monero_vectors.py",
        "moneroVersion": "v0.18.0.0-2841-g8340be5e9",
        "addresses": [decoded[name] for name, _ in ADDRESSES],
        "hashes": hash_vectors,
        "messages": messages,
        "events": events,
        "dealTerms": deals,
    }


def render(vectors: dict) -> str:
    return json.dumps(vectors, indent=2, sort_keys=True) + "\n"


def main() -> int:
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--write", action="store_true")
    mode.add_argument("--check", action="store_true")
    args = parser.parse_args()

    root = Path(__file__).resolve().parents[1]
    target = root / "oracle-monero/src/test/resources/vectors/monero-vectors.json"
    rendered = render(build_vectors())

    if args.write:
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(rendered, encoding="utf-8")
        print(f"wrote {target}")
        return 0

    if not target.exists():
        print(f"missing {target}; run --write first", file=sys.stderr)
        return 1
    if target.read_text(encoding="utf-8") != rendered:
        print(f"{target} is stale; run --write and review the diff", file=sys.stderr)
        return 1
    print(f"{target} is up to date")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
