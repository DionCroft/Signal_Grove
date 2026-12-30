"""Offline evidence for the two planned Nemotron checkpoints. Never start a runtime."""
import argparse
from hashlib import sha256
import json
from pathlib import Path
import re

from planner_lab import line
from planner_suite import compact

CANDIDATES = {
    "stock": ("nvidia/NVIDIA-Nemotron-3.5-Super-VL-120B-A12B-NVFP4",
              "ae1368329b1fc76b71534c5d04b87b35d9cc6e15"),
    "armin": ("armin1/Nemotron-3.5-Super-VL-120B-A12B-NVFP4-abliterated",
              "1e1c8ecf1976ee0ec387c114c1964a6f3506e804"),
}
SHARDS = tuple(f"model-{i:05d}-of-00088.safetensors" for i in range(1, 89))
TEMPLATE = "chat_template.jinja"
TOKENIZER = ("tokenizer.json", "tokenizer_config.json")
CONFIG = ("config.json", "hf_quant_config.json", "generation_config.json")
INDEX = "model.safetensors.index.json"
SMALL = (TEMPLATE, TOKENIZER[1], *CONFIG)
FILES = (*SHARDS, INDEX, *TOKENIZER, TEMPLATE, *CONFIG)
PROOF = Path(__file__).resolve().parents[2] / "docs/contracts/browser-nemotron-checkpoints.json"


def _check(condition):
    if not condition:
        raise ValueError("checkpoint evidence mismatch")


def _unique(pairs):
    data = dict(pairs)
    _check(len(pairs) == len(data))
    return data


def _capture(path):
    with path.open("rb") as stream:
        raw = stream.read(8_000_001)
    _check(len(raw) <= 8_000_000)
    result = json.loads(raw, object_pairs_hook=_unique)
    _check(type(result) is dict)
    return result


def _group(files, names):
    return sha256(compact([[name, *files[name]] for name in sorted(names)]).encode("ascii")).hexdigest()


def summarize(files):
    """Use the same digest construction for public LFS metadata and measured files."""
    _check(set(files) == set(FILES))
    for size, digest in files.values():
        _check(type(size) is int and size > 0 and type(digest) is str and re.fullmatch("[0-9a-f]{64}", digest))
    return dict(weights=_group(files, SHARDS), weight_bytes=sum(files[k][0] for k in SHARDS),
                index=files[INDEX][1], template=files[TEMPLATE][1], tokenizer=_group(files, TOKENIZER),
                quantization=files[CONFIG[1]][1], config=files[CONFIG[0]][1], generation=files[CONFIG[2]][1])


def public_files(directory, variant):
    """Check public metadata captured with blobs=true and the five small raw files."""
    repo, revision = CANDIDATES[variant]
    metadata = _capture(directory / f"{variant}-ref.json")
    _check(metadata.get("id") == repo and metadata.get("sha") == revision)
    _check(type(metadata.get("siblings")) is list)
    files = {}
    for record in metadata["siblings"]:
        _check(type(record) is dict and type(record.get("rfilename")) is str)
        name = record["rfilename"]
        if name not in FILES:
            _check(not name.endswith(".safetensors"))
            continue
        size = record.get("size")
        _check(name not in files and type(size) is int and size > 0)
        if name in SMALL:
            path = directory / f"{variant}-{name}"
            _check(size <= 9_000_000 and path.stat().st_size == size)
            digest = sha256(path.read_bytes()).hexdigest()
        else:
            lfs = record.get("lfs")
            _check(type(lfs) is dict and type(lfs.get("size")) is int and lfs["size"] == size)
            digest = lfs.get("sha256")
        files[name] = (size, digest)
    _check(set(files) == set(FILES))
    return files


def public_reference(directory):
    report = {"schema": "grove-nemotron-checkpoints-v1", "shards_per_checkpoint": len(SHARDS),
              "scope": "public reference only", "candidates": {}}
    stock = None
    for variant, (repo, revision) in CANDIDATES.items():
        manifest = public_files(directory, variant)
        pins = summarize(manifest)
        if stock is None:
            stock = manifest
        else:
            _check(all(stock[k] == manifest[k] for k in FILES if k not in SHARDS))
            _check(all(stock[k][1] != manifest[k][1] for k in SHARDS))
        report["candidates"][variant] = dict(repository=repo, revision=revision, **pins)
    return report


def measure(directory, variant, reference):
    """Only explicit operator-provided, locally staged files. No importing repository code."""
    ref = reference["candidates"][variant]
    _check(reference["schema"] == "grove-nemotron-checkpoints-v1"
           and (ref["repository"], ref["revision"]) == CANDIDATES[variant])
    _check({p.name for p in directory.glob("*.safetensors")} == set(SHARDS))
    files = {}
    for name in FILES:
        path = directory / name
        _check(path.is_file())
        before = path.stat()
        with path.open("rb") as stream:
            digest = sha256()
            while chunk := stream.read(4 * 1024 * 1024):
                digest.update(chunk)
        after = path.stat()
        _check((before.st_size, before.st_mtime_ns) == (after.st_size, after.st_mtime_ns))
        files[name] = (before.st_size, digest.hexdigest())
    result = summarize(files)
    _check(all(result[k] == ref.get(k) for k in result))
    return result


def check_headers(headers, reference):
    """An adapter alone cannot attest which model was running."""
    _check(len(headers) == 4)
    for i, (record, label) in enumerate(zip(headers, ("stock", "armin", "armin", "stock"), strict=True), 1):
        candidate = reference["candidates"][label]
        _check(type(record) is dict and type(record.get("sequence")) is int and record["sequence"] == i)
        _check(all(record.get(k) == candidate[k] for k in ("weights", "tokenizer", "template", "quantization")))


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    sub = cli.add_subparsers(dest="action", required=True)
    public = sub.add_parser("public", help="recheck the public revision evidence")
    public.add_argument("directory", type=Path)
    local = sub.add_parser("measure", help="stream the 75 GB of files on an authorized, idle test host")
    local.add_argument("variant", choices=CANDIDATES)
    local.add_argument("directory", type=Path)
    logs = sub.add_parser("headers", help="verify four public content pins in trial headers only")
    logs.add_argument("paths", type=Path, nargs=4)
    args = cli.parse_args()
    try:
        reference = _capture(PROOF)
        if args.action == "measure":
            pins = measure(args.directory, args.variant, reference)
            report = dict(scope="measured files only", variant=args.variant, pins=pins)
        elif args.action == "public":
            report = public_reference(args.directory)
            _check(report == reference)
        else:
            headers = []
            for path in args.paths:
                with path.open("rb") as stream:
                    headers.append(line(stream))
            check_headers(headers, reference)
            report = dict(scope="four header content pins only", blocks=len(headers))
    except (KeyError, ValueError, OSError, RecursionError):
        cli.error("invalid or inconsistent checkpoint evidence")
    print(json.dumps(report, sort_keys=True, indent=2))


if __name__ == "__main__":
    main()
