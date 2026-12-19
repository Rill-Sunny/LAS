"""Verify historical evidence after the docs/verification to qa/verification move, without rewriting it."""
import collections
import hashlib
import json
from pathlib import Path
import sys

root = Path(__file__).resolve().parents[2]
index, output = map(Path, sys.argv[1:])
records = []
for artifact in json.loads(index.read_text(encoding="utf-8-sig"))["artifacts"]:
    original = artifact["path"].replace("\\", "/")
    mapped = original.replace("docs/verification/", "qa/verification/", 1)
    if not mapped.startswith("qa/verification/"):
        raise ValueError(original)
    candidates = [(root / path).resolve() for path in (mapped, original)]
    if any(not path.is_relative_to(root) for path in candidates):
        raise ValueError(original)
    file = next((path for path in candidates if path.is_file()), None)
    actual = None
    if file:
        with file.open("rb") as stream:
            actual = hashlib.file_digest(stream, "sha256").hexdigest()
    records.append(dict(original=artifact, resolved=file.relative_to(root).as_posix() if file else None,
                        observed=actual, status="missing" if not actual else
                        "matched" if actual.lower() == artifact["sha256"].lower() else "changed"))
counts = dict(collections.Counter(item["status"] for item in records))
with output.open("x", encoding="utf-8") as dst:
    json.dump(dict(counts=counts, records=records), dst, indent=2)
print(counts)
sys.exit(int(not records or counts.get("matched") != len(records)))
