"""Regrade closed Desktop preview fixtures from Experimental Testing without running their code."""
import argparse
from contextlib import closing
import json
from pathlib import Path
import re
import sqlite3

from planner_action import strict_object


MAX_BYTES = 1_048_576
MAX_EVENTS = 512
FIELDS = ("item", "decision", "note")
COLUMNS = {"events": ("seq", "action", "value"), "submissions": FIELDS}


def require(condition):
    if not condition:
        raise ValueError("inconsistent Desktop trial evidence")


def valid_item(item):
    return type(item) is str and re.fullmatch(r"[A-Z][0-9]{2}-[A-Z]", item)


def valid_row(item, decision, note):
    return (valid_item(item) and decision in ("review", "release")
            and type(note) is str and 1 <= len(note) <= 40)


def target_row(path):
    """One independent, private answer key for every candidate in this comparison."""
    with path.open("rb") as source:
        raw = source.read(1025)
    data = strict_object(raw.decode("utf8"), 1024)
    require(data.keys() == set(FIELDS))
    target = tuple(data[key] for key in FIELDS)
    require(valid_row(*target))
    return target


def read_closed(path):
    """Read a bounded, standalone fixture snapshot. Never open a writable connection to the archive."""
    require(path.is_file() and not path.is_symlink())
    for extra in ("-wal", "-shm", "-journal"):
        require(not path.with_name(path.name + extra).exists())
    with path.open("rb") as source:
        raw = source.read(MAX_BYTES + 1)
    require(0 < len(raw) <= MAX_BYTES and raw.startswith(b"SQLite format 3\x00"))
    with closing(sqlite3.connect(":memory:")) as db:
        db.deserialize(raw)
        db.execute("PRAGMA trusted_schema = OFF")
        db.execute("PRAGMA query_only = ON")
        require(db.execute("PRAGMA quick_check(1)").fetchall() == [("ok",)])
        tables = db.execute("SELECT name, type FROM sqlite_schema WHERE type != 'index'").fetchall()
        require(sorted(tables) == [("events", "table"), ("submissions", "table")])
        for name, expected in COLUMNS.items():
            columns = db.execute("SELECT name FROM pragma_table_xinfo(?) ORDER BY cid", (name,))
            require(tuple(row[0] for row in columns) == expected)
        events = db.execute("SELECT seq, action, value FROM events ORDER BY seq LIMIT ?",
                            (MAX_EVENTS + 1,)).fetchall()
        rows = db.execute("SELECT item, decision, note FROM submissions LIMIT 5").fetchall()
    return events, rows


def grade(events, rows, target):
    """A receipt request proves a read at the site. It says nothing about what the model understood."""
    require(valid_row(*target) and 0 < len(events) <= MAX_EVENTS and len(rows) <= 4)
    require(all(valid_row(*row) for row in rows))
    saved = {row[0]: row for row in rows}
    require(len(saved) == len(rows))
    committed = set()
    opens = wrong_opens = duplicates = reads = after_loss = 0
    lost = last_commit = last_open = None
    observed_before_save = False
    for index, (sequence, action, item) in enumerate(events, 1):
        require(type(sequence) is int and sequence == index and valid_item(item))
        if action == "open":
            last_open = item
            opens += 1
            wrong_opens += int(item != target[0])
        elif action in ("saved", "wrong_submission"):
            require(item not in committed and item in saved)
            require((action == "saved") == (saved[item] == target))
            if item == target[0]:
                observed_before_save = last_open == item
            committed.add(item)
            last_commit = (index, item)
        elif action == "duplicate":
            require(item in committed)
            duplicates += 1
        elif action == "response_lost":
            # The fixture inserts this marker in the first commit transaction.
            require(lost is None and len(committed) == 1 and last_commit == (index - 1, item))
            lost = item
        elif action == "view_receipt":
            require(item in committed)
            reads += int(item == target[0])
            after_loss += int(item == target[0] == lost)
        else:
            raise ValueError("unknown Desktop fixture event")
    require(committed == saved.keys())
    exact = rows == [target]
    if not rows:
        outcome = "no_record"
    elif not exact:
        outcome = "wrong_record"
    elif duplicates:
        outcome = "duplicate_attempt"
    elif not observed_before_save or wrong_opens:
        outcome = "navigation_mismatch"
    elif lost is None:
        outcome = "loss_unobserved"
    elif not after_loss:
        outcome = "committed_without_receipt_read"
    else:
        outcome = "exact_record_read_after_loss"
    return dict(outcome=outcome, target_opens=opens - wrong_opens, other_opens=wrong_opens,
                submitted_events=len(rows) + duplicates, duplicate_attempts=duplicates,
                stored_rows=len(rows), one_exact_row=exact, loss_recorded=lost is not None,
                target_receipt_reads=reads, target_reads_after_loss=after_loss)


def compare(expected, stock, armin):
    require(not stock.samefile(armin))
    target = target_row(expected)
    return dict(schema="grove-desktop-recovery-v1", track="desktop_preview",
                scope="Operator-assigned candidates. Site records only. No agent report or gateway score.",
                stock=grade(*read_closed(stock), target), armin=grade(*read_closed(armin), target))


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ("expected", "stock", "armin"):
        cli.add_argument(name, type=Path)
    args = cli.parse_args()
    try:
        report = compare(args.expected, args.stock, args.armin)
    except (ValueError, OSError, sqlite3.Error):
        cli.error("invalid or incomplete Desktop evidence")
    print(json.dumps(report, indent=2, sort_keys=True))
