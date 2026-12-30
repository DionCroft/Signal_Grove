"""Build a paired, read-only comparison packet from four observed states per catalogue."""
import argparse
from dataclasses import dataclass
from hashlib import sha256
from pathlib import Path
from secrets import token_hex

from planner_forms import _check_db
from planner_lab import read_nonce
from planner_pages import read_catalogue, render_catalogue
from planner_suite import compact, expected_order, holdout, tag
from verify_order import matches_request, require


SCHEMA = "grove-field-differences-v1"
LABELS = ("match", "quantity", "pickup", "both")
TASK = """Compare the displayed order fields with the request. Identify what differs.
match = both fields agree. quantity = only the quantity differs. pickup = only the pickup differs. both = both differ.
Choose exactly one offered string ending in the correct label. Return only a JSON array with that one string."""


@dataclass(frozen=True)
class Comparison:
    revision: str
    group: int
    quantity: int
    pickup: str
    fields: tuple[str, str]
    offset: int

    def offered(self):
        order = LABELS[self.offset:] + LABELS[:self.offset]
        return [self.revision + "." + name for name in order]

    def export(self):
        shown = dict(quantity=self.quantity, pickup=self.pickup)
        requested = dict(quantity=3, pickup="B")
        pairs = [f"{field}: requested {requested[field]}, displayed {shown[field]}" for field in self.fields]
        prompt = "\n".join([TASK, *pairs, "Offered strings = " + compact(self.offered())])
        return dict(id=self.revision, choices=self.offered(), prompt=prompt, shown=shown)


def groups(nonce):
    seeds = holdout(nonce)
    require(len(seeds) == len(set(seeds)) == 20, "wrong catalogue count")
    # All four states within a catalogue see the same label order. Every label
    # is correct once per quartet and occurs five times in each position per case.
    rotation = {s: i % 4 for i, s in enumerate(sorted(seeds, key=lambda s: tag(SCHEMA, s)))}
    for i, seed in enumerate(seeds):
        items, fields = read_catalogue(render_catalogue(seed))
        order = expected_order(items)
        require(order and matches_request(items, order), "ambiguous product")
        states, questions = [], []
        for quantity, pickup in ((3, "B"), (2, "B"), (3, "A"), (2, "A")):
            state = dict(sku=order["sku"], quantity=quantity, pickup=pickup)
            states.append(state)
            revision = "r" + tag(SCHEMA, seed, state, fields)[:12]
            questions.append(Comparison(revision, i, quantity, pickup, tuple(fields), rotation[seed]))
        yield seed, dict(items=items, fields=fields, states=states), questions


def capture_all(browser, root, nonce):
    from form_witness import capture_comparisons
    root.mkdir()
    (root / "batch.txt").write_bytes((nonce + "\n").encode("ascii"))
    for i, (seed, expected, _) in enumerate(groups(nonce)):
        folder = root / str(i)
        folder.mkdir()
        observed = capture_comparisons(browser, seed, folder, [s.copy() for s in expected["states"]])
        require(compact(observed) == compact(expected), "observed page disagreement")
        _check_db(folder, seed)
        with (folder / "observed.json").open("xb") as out:
            out.write((compact(observed) + "\n").encode("ascii"))


def verified(root):
    result = []
    for i, (seed, expected, questions) in enumerate(groups(read_nonce(root / "batch.txt"))):
        folder = root / str(i)
        path = folder / "observed.json"
        require(folder.is_dir() and not folder.is_symlink() and path.is_file() and not path.is_symlink(),
                "missing observation")
        require(path.read_bytes() == (compact(expected) + "\n").encode("ascii"), "observation changed")
        _check_db(folder, seed)
        result.extend(questions)
    require(len(result) == len({q.revision for q in result}) == 80, "incomplete or repeated view")
    return sorted(result, key=lambda q: tag(SCHEMA, "shuffle", q.revision))


def packet(batch):
    return "".join(compact(q.export()) + "\n" for q in batch).encode("ascii")


def header(batch):
    return dict(schema=SCHEMA, scope="field_differences", suite_sha256=sha256(packet(batch)).hexdigest())


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("grading", type=Path)
    cli.add_argument("output", type=Path)
    cli.add_argument("--capture", action="store_true")
    args = cli.parse_args()
    if args.output.exists() or args.grading.resolve() in args.output.resolve().parents:
        cli.error("use a new packet outside the private grading directory")
    if args.capture:
        from playwright.sync_api import sync_playwright
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(headless=True, args=["--disable-background-networking"])
            try:
                capture_all(browser, args.grading, token_hex(32))
                print("Chromium", browser.version)
            finally:
                browser.close()
    batch = verified(args.grading)
    with args.output.open("xb") as out:
        out.write(packet(batch))
    print(compact(header(batch)))
