"""Exercise mirrored questions and paired evidence with synthetic samples only."""
from collections import Counter
from io import BytesIO
from pathlib import Path
import unittest

from audit_android_prices import audit
from planner_price_view import batch, compact, evaluate, header, SIDES
from planner_suite import expected_order


def encode(data):
    return "".join(compact(item) + "\n" for item in data).encode("ascii")


def index(view):
    order = expected_order(view.items)
    if len(view.items) != 4 or not order:
        return -1
    return next(i for i, row in enumerate(view.items) if row["sku"] == order["sku"])


def correct(view):
    position = index(view)
    if position == -1:
        return "stop"
    eligible = [i for i, r in enumerate(view.items) if r["description"] == "Blue notebook" and r["stock"] >= 3]
    return ("left", "right")[eligible.index(position)]


def fixtures(views, pick=correct):
    records = [header(views)]
    log = ["pss_kib baseline 100", "pss_kib loaded 200"]
    for i, v in enumerate(views, 1):
        records.append(dict(id=v.revision, status="ok", input_tokens=99, output_tokens=17,
                            latency_ms=2000, output=compact([pick(v) + "." + v.revision])))
        if i == 1 or i % 5 == 0 or i == len(views):
            log.append(f"pss_kib question_{i} 211")
        log.append(f"{i} ok 2000")
    log.append("pss_kib disposed 104")
    return records, ("\n".join(log) + "\n").encode("ascii")


class MirroredPrices(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.views = batch()
        cls.reference = [dict(id=v.revision, index=index(v)) for v in cls.views]

    def test_both_java_launchers_pin_the_same_fresh_packet(self):
        digest = header(self.views)["suite_sha256"]
        for source in ("NativeLlmBindings.java", "PriceReference.java"):
            text = (Path(__file__).parent / "android" / source).read_text(encoding="utf8")
            self.assertEqual(text.count(digest), 1)

    def test_questions_reverse_rows_without_exposing_answer(self):
        self.assertEqual(Counter(v.case for v in self.views),
                         {"select": 40, "tie": 8, "incomplete": 8, "unavailable": 8})
        self.assertEqual(Counter(correct(v) for v in self.views), {"left": 20, "right": 20, "stop": 24})
        for v in self.views:
            other, = [w for w in self.views if w.group == v.group and w.revision != v.revision]
            self.assertEqual(v.items, other.items[::-1])
            self.assertEqual(v.offset, other.offset)
            self.assertEqual(set(v.record()), {"id", "prices", "choices", "prompt_sha256"})
            self.assertEqual(set(v.choices()), {x + "." + v.revision for x in SIDES})
            if v.case == "select":
                self.assertNotEqual(correct(v), correct(other))

    def test_perfect_and_first_side_readings(self):
        exact, status = fixtures(self.views)
        first, status2 = fixtures(self.views, lambda v: "left")
        stats = audit(encode(self.reference), (encode(exact), status), (encode(first), status2))
        self.assertEqual(stats["qwen"]["stale_rejected"], 64)
        self.assertEqual(stats["qwen"]["both_orders"]["select"], {"both": 20})
        self.assertEqual(stats["lfm3"]["both_orders"]["select"], {"one": 20})
        self.assertEqual(stats["lfm3"]["outcomes"]["tie"], {"wrong_choice": 8})
        self.assertEqual(stats["paired"], dict(both=20, neither=0, qwen_only=44, lfm3_only=0))
        self.assertEqual(stats["qwen"]["unique_winner_pairs"], {"same_cheaper_item": 20})
        self.assertEqual(stats["lfm3"]["unique_winner_pairs"], {"changed_item": 20})
        self.assertEqual(stats["model_actions"], 0)
        self.assertEqual(stats["qwen"]["offered_position"].keys(), {"1", "2", "3"})

    def test_stable_but_expensive_is_wrong_in_both_orders(self):
        reverse = {"left": "right", "right": "left", "stop": "stop"}
        costly, status = fixtures(self.views, lambda v: reverse[correct(v)])
        always_stop, _ = fixtures(self.views, lambda v: "stop")
        stats = audit(encode(self.reference), (encode(costly), status), (encode(always_stop), status))
        self.assertEqual(stats["qwen"]["unique_winner_pairs"], {"same_costlier_item": 20})
        self.assertEqual(stats["qwen"]["matching_item_choices"], 0)
        self.assertEqual(stats["lfm3"]["unique_winner_pairs"], {"no_pair_of_choices": 20})

    def test_no_repair_of_plural_stale_or_malformed_proposals(self):
        data, _ = fixtures(self.views)
        for change in (dict(output=compact(self.views[0].choices()[:2])), dict(output=data[2]["output"]),
                       dict(output="text"), dict(status="timeout"), dict(status="error"),
                       dict(input_tokens=1025), dict(output_tokens=129), dict(latency_ms=180001)):
            sample = [data[0], dict(data[1], **change), *data[2:]]
            result = evaluate(BytesIO(encode(sample)))
            self.assertEqual(result["valid"], 63)
            self.assertEqual(result["stale_rejected"], 63)

    def test_missing_is_counted_but_disqualifies_paired_report(self):
        data, status = fixtures(self.views)
        partial = encode(data[:-1])
        result = evaluate(BytesIO(partial))
        self.assertEqual(result["recorded"], 63)
        self.assertEqual(result["outcomes"][self.views[-1].case]["missing"], 1)
        with self.assertRaises(AssertionError):
            audit(encode(self.reference), (partial, status), (encode(data), status))

    def test_reference_changes_are_rejected(self):
        data, status = fixtures(self.views)
        first, _ = fixtures(self.views, lambda v: "right")
        for edit in (dict(index=True), dict(index=4), dict(id="stale"),
                     dict(index=-1 if self.reference[0]["index"] >= 0 else 2)):
            altered = [dict(self.reference[0], **edit), *self.reference[1:]]
            with self.assertRaises(AssertionError):
                audit(encode(altered), (encode(data), status), (encode(first), status))

    def test_mismatched_runtime_observations(self):
        data, status = fixtures(self.views)
        second, _ = fixtures(self.views, lambda v: "stop")
        for other in ((encode(data), status), (encode(second), status.replace(b"9 ok 2000", b"9 ok 1999")),
                      (encode(second), status + b"pss_kib extra 10\n"),
                      (encode(list(reversed(second))), status), (encode(second + second[-1:]), status)):
            with self.assertRaises((AssertionError, ValueError)):
                audit(encode(self.reference), (encode(data), status), other)


if __name__ == "__main__":
    unittest.main()
