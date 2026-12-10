"""Reassemble an existing signed APK from byte ranges and the original release."""
import hashlib
import io
import json
import lzma
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
BASE = "27ce23376ee0d793309da79496704373a33d3631746c791792ad2faf124fcb99"
ARM64 = "8411fb8c76150a6a65bdba56ba08139b4a71cda90c15aa8fa39d9807c88c79e2"

def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

base, dest = map(Path, sys.argv[1:])
if sha256(base) != BASE:
    raise SystemExit("Unexpected source APK checksum")

ranges = json.loads((HERE / "ranges.json").read_text())
literal = io.BytesIO(lzma.decompress((HERE / "literal.bin.xz").read_bytes()))
with base.open("rb") as source, dest.open("wb") as target:
    inputs = {"base": source, "literal": literal}
    for kind, offset, length in ranges:
        archive = inputs[kind]
        archive.seek(offset)
        chunk = archive.read(length)
        if len(chunk) != length:
            raise SystemExit("Incomplete input range")
        target.write(chunk)

if sha256(dest) != ARM64:
    raise SystemExit("Unexpected ARM64 APK checksum")
print(ARM64, dest)
