"""Restore signed release assets from unchanged public ZIP entries plus changed bytes."""
import hashlib
import json
import lzma
from pathlib import Path
import sys

directory = Path(__file__).resolve().parent
source = Path(sys.argv[1])
output = Path(sys.argv[2])
output.mkdir(exist_ok=True)
if hashlib.sha256(source.read_bytes()).hexdigest() != '27ce23376ee0d793309da79496704373a33d3631746c791792ad2faf124fcb99':
    raise SystemExit('Unexpected Community 3 download')
changes = lzma.decompress(b''.join(p.read_bytes() for p in sorted(directory.glob('chunk-*'))))
for item in json.loads((directory / 'recipes.json').read_text()):
    dest = output / item['file']
    lookup = (source.read_bytes(), changes)
    with dest.open('wb') as target:
        for kind, offset, count in item['spans']:
            target.write(lookup[kind][offset:offset + count])
    digest = hashlib.sha256(dest.read_bytes()).hexdigest()
    if item['sha'] != digest:
        raise SystemExit(f'Invalid checksum for {dest.name}')
    print(digest, dest.name)
    source = dest


