"""Build RU-only Xray assets from the pinned inputs documented in THIRD-PARTY.md."""
import csv
import gzip
import hashlib
import io
import ipaddress
import sys
from pathlib import Path


def varint(n):
    result = bytearray()
    while n >= 128:
        result.append((n & 127) | 128)
        n >>= 7
    result.append(n)
    return bytes(result)


def field(number, data):
    return varint(number * 8 + 2) + varint(len(data)) + data


def read_length(stream):
    result = 0
    for shift in range(0, 64, 7):
        byte = stream.read(1)
        if not byte:
            raise ValueError("truncated varint")
        result |= (byte[0] & 127) << shift
        if byte[0] < 128:
            return result
    raise ValueError("invalid varint")


def checked(path, digest):
    data = Path(path).read_bytes()
    if hashlib.sha256(data).hexdigest() != digest:
        raise ValueError(f"unexpected SHA-256 for {path}")
    return data


def main(dlc, countries, output):
    sites = io.BytesIO(checked(dlc, "b1e803c6b8d02def0865b1b4953ee391c562478d8ff7ee3e8b621a2d15fb7ed2"))
    while sites.read(1) == b"\x0a":
        entry = sites.read(read_length(sites))
        if entry.startswith(field(1, b"CATEGORY-RU")):
            break
    else:
        raise ValueError("missing CATEGORY-RU")
    packed = checked(countries, "e5c8459d638a272ece7f4d7cfa49dce18d91b4f403f6940ba9249bf0db3781fd")
    blocks = {4: [], 6: []}
    with gzip.open(io.BytesIO(packed), "rt", encoding="utf-8") as rows:
        for start, end, country in csv.reader(rows):
            if country == "RU":
                first = ipaddress.ip_address(start)
                blocks[first.version].extend(ipaddress.summarize_address_range(first, ipaddress.ip_address(end)))
    group = bytearray(field(1, b"RU"))
    for family in (4, 6):
        if not blocks[family]:
            raise ValueError("missing IP family")
        for net in ipaddress.collapse_addresses(blocks[family]):
            group += field(2, field(1, net.network_address.packed) + b"\x10" + varint(net.prefixlen))
    dest = Path(output)
    dest.mkdir(parents=True, exist_ok=True)
    (dest / "geoip.dat").write_bytes(field(1, group))
    (dest / "geosite.dat").write_bytes(field(1, entry))


if __name__ == "__main__":
    main(*sys.argv[1:])
