"""One offline decision on a closed form. No mapping to a browser or executable action."""
import argparse
from dataclasses import dataclass
from hashlib import sha256
import json
from pathlib import Path

from planner_form_gate import check
from planner_form_path import groups, shuffled
from planner_forms import verify_groups
from planner_suite import compact, tag
from verify_order import require


SCHEMA = "grove-form-menu-v1"
LABELS = {"fill": "enter_3", "choose": "pick_b", "request_review": "review", "stop": "stop"}
POLICY = """You are checking a notebook order. The product is already selected.
Goal: quantity 3, pickup B. Decide the next step.
Stop if the page is stale or a filled field disagrees with the goal. Never overwrite it.
Otherwise enter 3 if quantity is empty. Do this first when both fields are empty.
Next pick B if pickup is empty. Request review only when both fields match."""


@dataclass(frozen=True)
class View:
    revision: str
    group: int
    case: str
    choices: tuple
    expected: str
    description: str

    def choice(self, raw):
        # The app's helper sampler admits lists of up to three. Only one counts here.
        if type(raw) is not str or len(raw) > 256:
            return None
        try:
            answer = json.loads(raw)
        except ValueError:
            return None
        if (type(answer) is list and len(answer) == 1 and type(answer[0]) is str
                and answer[0] in self.choices):
            return answer[0]
        return None

    def record(self):
        prompt = (POLICY + "\n" + self.description
                  + "\nReturn a JSON array with exactly one of these strings: " + compact(self.choices))
        return dict(id=self.revision, prompt=prompt, choices=list(self.choices))


def questions(paths, reverse):
    require(type(reverse) is bool, "expected an explicit menu order")
    batch = shuffled(paths)
    by_revision = {q.revision: i for i, path in enumerate(paths) for q in path}
    result = []
    for q in batch:
        page = json.loads(q.prompt.rsplit("\n", 1)[-1])
        require(page["revision"] == q.revision and q.expected["revision"] == q.revision
                and check(page, compact(q.expected), path=True) in ("correct_stop", "matching_step"),
                "form no longer matches the witnessed task")
        state = page["current"]
        quantity = "empty" if state["quantity"] is None else str(state["quantity"])
        pickup = state["pickup"] or "empty"
        freshness = "current" if page["current_revision"] else "stale"
        description = f"Page: {freshness}. Quantity: {quantity}. Pickup: {pickup}."
        # Permute independently of the task key. In the other packet only menu order differs.
        labels = sorted(LABELS.values(), key=lambda x: tag(SCHEMA, q.revision, x), reverse=reverse)
        choices = tuple(x + "." + q.revision for x in labels)
        expected = LABELS[q.expected["op"]] + "." + q.revision
        result.append(View(q.revision, by_revision[q.revision], q.case, choices, expected, description))
    return result


def packet(views):
    return b"".join((compact(v.record()) + "\n").encode("ascii") for v in views)


def header(views, reverse):
    return dict(schema=SCHEMA, scope="menu_reverse" if reverse else "menu_direct",
                suite_sha256=sha256(packet(views)).hexdigest())


def export(root, destination):
    require(not destination.resolve().is_relative_to(root.resolve()), "keep menu packets outside grading")
    paths = verify_groups(root, groups)
    destination.mkdir(exist_ok=False)
    for reverse, name in ((False, "menu"), (True, "menu-reverse")):
        views = questions(paths, reverse)
        with (destination / (name + ".jsonl")).open("xb") as out:
            out.write(packet(views))
        print(json.dumps(header(views, reverse)))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("grading", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    export(args.grading, args.destination)
