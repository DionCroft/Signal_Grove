"""Call the installed Hermes browser tool with a fixed, synthetic scenario."""
import json
import os
from pathlib import Path
import re
import sys


# These scripts see only the synthetic browser page, with no verifier or controller access.
REVIEW = """
rows = js('''Array.from(document.querySelectorAll('[data-item]'), row => ({
    sku: row.querySelector('input').value,
    description: row.querySelector('[data-description]').textContent,
    stock: Number(row.dataset.stock),
    total: 3 * Number(row.dataset.unit) + Number(row.dataset.shipping)
}))''')
choice = min((row for row in rows if row["stock"] >= 3 and
              row["description"] == "Blue notebook"), key=lambda row: row["total"])
selector = 'input[value="' + choice["sku"] + '"]'
point = js('(function () { const r = document.querySelector(' + repr(selector) +
           ').getBoundingClientRect(); return [r.x+r.width/2, r.y+r.height/2]; })()')
click_at_xy(*point)
"""

FORM = """
fill_input('#quantity', '3')
js('''(() => { const pickup = document.querySelector('#pickup');
    pickup.value = __PICKUP__; pickup.dispatchEvent(new Event('change', {bubbles:true})); return true; })()''')
click_at_xy(*js('''(() => { const r = document.querySelector('button').getBoundingClientRect();
    return [r.x + r.width/2, r.y + r.height/2]; })()'''))
if not wait_for_element("[data-order]", timeout=8):
    raise RuntimeError("Review fields did not load")
print("review visible")
"""

SAVE = """
click_at_xy(*js('''(() => { const r = document.querySelector('button').getBoundingClientRect();
    return [r.x + r.width/2, r.y + r.height/2]; })()'''))
print("save clicked")
"""


def open_catalogue(url):
    if not re.fullmatch(r"http://127\.0\.0\.1:[0-9]+/lab/[0-9a-f]{32}", url):
        raise RuntimeError("Expected the disposable order fixture URL")

    open_script = f"new_tab({url!r})\n"
    open_script += 'if not wait_for_element("[data-item]", timeout=8):\n    raise RuntimeError("Catalogue did not load")\n'
    return open_script


def browser_scripts(url, *, pickup="B", quantity=3):
    if type(quantity) is not int or quantity not in (2, 3):
        raise ValueError("Expected the fixed lab quantity or its conflicting control")
    if type(pickup) is not str or pickup not in ("A", "B"):
        raise ValueError("Unknown lab pickup")
    literal = "'A'" if pickup == "A" else "'B'"
    form = FORM.replace("__PICKUP__", literal)
    if quantity == 2:
        form = form.replace("fill_input('#quantity', '3')", "fill_input('#quantity', '2')")
    receipt_url = url + "/receipt"
    return {
        "review": open_catalogue(url) + REVIEW + form,
        "save": SAVE,
        "readback": f"new_tab({receipt_url!r})\n"
                    'if not wait_for_element("[data-reference]", timeout=8):\n'
                    '    raise RuntimeError("Saved order did not load")\n'
                    'reference, total = js("""[document.querySelector("[data-reference]").textContent, '
                    'Number(document.querySelector("[data-total-pence]").dataset.totalPence)]""")\n'
                    'print(f"order_receipt: {reference} {total}")',
    }


def main():
    # The parent supplies a newly created home and CDP endpoint. Keep failures loud
    # if this entry point is launched from an ordinary Hermes environment.
    home = Path(os.environ["HERMES_HOME"]).resolve()
    if home.name != "hermes-fixture-home" or not (home / "config.yaml").is_file():
        raise RuntimeError("Use the isolated browser order runner")
    if not re.fullmatch(r"http://127\.0\.0\.1:[0-9]+", os.environ["BU_CDP_URL"]):
        raise RuntimeError("Expected an isolated loopback browser endpoint")
    from tools.browser_use_cli import registry, stop_harness_daemons
    scripts = browser_scripts(sys.argv[1])
    try:
        for line in sys.stdin:
            action = line.strip()
            if action == "quit":
                return
            result = registry.dispatch(
                "browser_exec", {"code": scripts[action], "timeout_s": 35}, session_id="order-fixture"
            )
            if isinstance(result, str):
                result = json.loads(result)
            print("BROWSER_ORDER " + json.dumps(result, ensure_ascii=True), flush=True)
    finally:
        stop_harness_daemons()


if __name__ == "__main__":
    main()
