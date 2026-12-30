"""Tiny reproducible fixtures. No live endpoints, weights, credentials or model code."""
from hashlib import sha256
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import planner_checkpoint as pins


class CheckpointTests(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.data = {}
        self.logs = []
        for variant, (repo, revision) in pins.CANDIDATES.items():
            directory = self.root / variant
            directory.mkdir()
            siblings = []
            for name in pins.FILES:
                value = (name + (variant if name in pins.SHARDS else "")).encode()
                (directory / name).write_bytes(value)
                member = dict(rfilename=name, size=len(value))
                if name in pins.SMALL:
                    (self.root / f"{variant}-{name}").write_bytes(value)
                else:
                    member["lfs"] = dict(size=len(value), sha256=sha256(value).hexdigest())
                siblings.append(member)
            siblings.append(dict(rfilename="README.md"))
            self.data[variant] = dict(id=repo, sha=revision, siblings=siblings[::-1])
            self.save(variant)
        self.proof = pins.public_reference(self.root)
        for i, tag in enumerate(("stock", "armin", "armin", "stock"), 1):
            self.logs.append(dict(sequence=i, **self.proof["candidates"][tag]))

    def save(self, tag):
        (self.root / f"{tag}-ref.json").write_text(json.dumps(self.data[tag]), encoding="utf8")

    def test_capture_matches_direct_hashes_without_starting_anything(self):
        with (patch("socket.socket", side_effect=AssertionError("network")),
              patch("subprocess.Popen", side_effect=AssertionError("child"))):
            for name in pins.CANDIDATES:
                actual = pins.measure(self.root / name, name, self.proof)
                expected = self.proof["candidates"][name]
                self.assertTrue(all(expected[k] == v for k, v in actual.items()))
            pins.check_headers(self.logs, self.proof)
        self.assertEqual(self.proof["shards_per_checkpoint"], 88)

    def test_capture_requires_exact_revision_and_consistent_metadata(self):
        old = json.dumps(self.data)
        for problem in ("revision", "missing", "duplicate", "bad_size", "same_shard", "extra_shard"):
            self.data = json.loads(old)
            doc = self.data["armin"]
            entries = doc["siblings"]
            with self.subTest(problem=problem), self.assertRaises(ValueError):
                if problem == "revision":
                    doc["sha"] = "a" * 40
                if problem == "missing":
                    entries.pop()
                if problem == "duplicate":
                    entries.append(entries[-1])
                if problem == "bad_size":
                    entries[-1]["lfs"]["size"] += 1
                if problem == "same_shard":
                    entries[-1] = self.data["stock"]["siblings"][-1]
                if problem == "extra_shard":
                    entries.append(dict(rfilename="extra.safetensors"))
                self.save("armin")
                pins.public_reference(self.root)

    def test_modified_template_and_tokenizer_are_not_matched(self):
        template = self.root / ("armin-" + pins.TEMPLATE)
        text = template.read_bytes()
        template.write_bytes(text[::-1])
        with self.assertRaises(ValueError):
            pins.public_reference(self.root)
        template.write_bytes(text)
        row = next(r for r in self.data["armin"]["siblings"] if r["rfilename"] == "tokenizer.json")
        row["lfs"]["sha256"] = "0" * 64
        self.save("armin")
        with self.assertRaises(ValueError):
            pins.public_reference(self.root)

    def test_local_mismatch_extra_shard_or_wrong_assignment(self):
        root = self.root / "stock"
        with self.assertRaises(ValueError):
            pins.measure(root, "armin", self.proof)
        for name in (pins.SHARDS[12], pins.INDEX, pins.TOKENIZER[0], pins.TEMPLATE, *pins.CONFIG):
            file = root / name
            original = file.read_bytes()
            file.write_bytes(original[::-1])
            with self.subTest(name=name), self.assertRaises(ValueError):
                pins.measure(root, "stock", self.proof)
            file.write_bytes(original)
        (root / "extra.safetensors").write_bytes(b"extra")
        with self.assertRaises(ValueError):
            pins.measure(root, "stock", self.proof)

    def test_missing_mislabeled_and_interchanged_headers(self):
        for logs in (self.logs[1:], [self.logs[1], *self.logs[1:]],
                     [dict(self.logs[1], sequence=1), *self.logs[1:]]):
            with self.assertRaises(ValueError):
                pins.check_headers(logs, self.proof)
        for key in ("weights", "template", "tokenizer", "quantization"):
            with self.assertRaises(ValueError):
                pins.check_headers([*self.logs[:3], dict(self.logs[-1], **{key: "8" * 64})], self.proof)

    def test_public_receipt_tracks_the_exact_revisions(self):
        original = json.loads(pins.PROOF.read_bytes())
        self.assertEqual(original["shards_per_checkpoint"], len(pins.SHARDS))
        a, b = [original["candidates"][tag] for tag in pins.CANDIDATES]
        self.assertNotEqual(a["weights"], b["weights"])
        for tag, pair in pins.CANDIDATES.items():
            entry = original["candidates"][tag]
            self.assertEqual((entry["repository"], entry["revision"]), pair)
        for key in ("index", "tokenizer", "template", "quantization", "generation", "config"):
            self.assertEqual(a[key], b[key])
            self.assertRegex(a[key], "^[0-9a-f]{64}$")


if __name__ == "__main__":
    unittest.main()
