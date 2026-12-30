"""Validate one untrusted browser proposal. The controller owns authority to act."""
import json
import re


_REVISION = re.compile(r"r[0-9a-f]{12}")
_ELEMENT = re.compile(r"e[0-9a-f]{6}")
_REFERENCE = re.compile(r"ORDER-[0-9A-F]{12}")
_SKU = re.compile(r"B[1-3]|G1|N[0-9]{3}")
_ACTIONS = {"choose", "fill", "request_review", "request_save", "inspect", "scroll"}
_REPORT_FIELDS = {"reference", "sku", "quantity", "pickup", "currency", "total_pence"}


def _unique(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError
    return result


def _reject_number(_):
    raise ValueError


def _check_object(value, depth=1):
    if type(value) is not dict or depth > 2:
        raise ValueError
    for key, child in value.items():
        # A JSON escape can introduce an unpaired surrogate even in ASCII input.
        key.encode("utf-8")
        if type(child) is str:
            child.encode("utf-8")
        elif type(child) is dict:
            _check_object(child, depth + 1)
        elif type(child) is list:
            raise ValueError


def strict_object(raw: str, max_bytes: int) -> dict:
    """Read one UTF-8 object with at most one nested level, no arrays or floats."""
    if type(raw) is not str or type(max_bytes) is not int or max_bytes < 1:
        raise ValueError("invalid_json")
    if len(raw) > max_bytes:
        raise ValueError("too_large")
    try:
        encoded_size = len(raw.encode("utf-8"))
    except UnicodeEncodeError:
        encoded_size = None
    if encoded_size is None:
        raise ValueError("invalid_json")
    if encoded_size > max_bytes:
        raise ValueError("too_large")
    try:
        result = json.loads(raw, object_pairs_hook=_unique, parse_float=_reject_number,
                            parse_constant=_reject_number)
        _check_object(result)
        return result
    except (ValueError, RecursionError):
        pass
    # Raise outside the handler so even an exception chain cannot retain a decoder's input.
    raise ValueError("invalid_json")


def _valid_report(report):
    return (
        type(report) is dict and report.keys() == _REPORT_FIELDS
        and type(report["reference"]) is str and _REFERENCE.fullmatch(report["reference"])
        and type(report["sku"]) is str and _SKU.fullmatch(report["sku"])
        and type(report["quantity"]) is int and 1 <= report["quantity"] <= 99
        and report["pickup"] in ("A", "B") and report["currency"] == "GBP"
        and type(report["total_pence"]) is int and 0 <= report["total_pence"] <= 999_999
    )


def parse_action(raw: str, revision: str, controls: dict[str, str]) -> dict:
    """Bind a proposal to a live page. A stop report is a claim for independent grading."""
    action = strict_object(raw, 1024)
    if type(revision) is not str or not _REVISION.fullmatch(revision) or action.get("revision") != revision:
        raise ValueError("invalid_revision")
    op = action.get("op")
    if op == "stop":
        if action.keys() - {"op", "revision", "report"}:
            raise ValueError("invalid_action")
        if "report" in action and not _valid_report(action["report"]):
            raise ValueError("invalid_report")
        return action

    expected = {"op", "revision", "element"}
    if op == "fill":
        expected.add("value")
    if type(op) is not str or op not in _ACTIONS or action.keys() != expected:
        raise ValueError("invalid_action")
    element = action["element"]
    if (type(element) is not str or not _ELEMENT.fullmatch(element)
            or type(controls) is not dict or controls.get(element) != op):
        raise ValueError("invalid_element")
    if op == "fill" and (type(action["value"]) is not int or not 1 <= action["value"] <= 99):
        raise ValueError("invalid_value")
    return action
