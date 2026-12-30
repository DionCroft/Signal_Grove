"""Trusted controller checks for the disposable loopback site only."""
import re

from planner_pages import read_catalogue
from verify_order import require


def catalogue_view(response, url):
    """Cross-check the actual response bytes against the live visible catalogue."""
    page = response.frame.page
    require(response.url == page.url == url and response.status == 200
            and response.request.method == "GET" and response.request.is_navigation_request()
            and response.frame == page.main_frame, "wrong catalogue navigation")
    _, heading, fragment = response.text().partition("<h1>Lab supplies</h1>")
    require(heading and fragment.endswith("</main></body></html>"), "catalogue document changed")
    items, fields = read_catalogue(fragment.removesuffix("</main></body></html>"))
    rendered = page.evaluate("""() => {
        const form = document.querySelector('main > form');
        const rows = Array.from(form.querySelectorAll('[data-item]'), row => {
            const radio = row.querySelector('input[type=radio][name=sku]');
            if (radio.disabled || radio.checked || !radio.checkVisibility() ||
                Array.from(row.cells).some(cell => !cell.checkVisibility())) return null;
            return [radio.value, ...Array.from(row.cells, cell => cell.innerText.trim())];
        });
        return [form.method, form.action, rows,
                Array.from(form.querySelectorAll('[id]'), control => control.id)];
    }""")

    def price(pence):
        return f"£{pence // 100}.{pence % 100:02d}"

    expected = [[row["sku"], f'{row["description"]} ({row["sku"]})', str(row["stock"]),
                 price(row["unit_pence"]), price(row["shipping_pence"])] for row in items]
    require(rendered == ["post", url + "/review", expected, fields],
            "browser controls disagree with the response")
    return items, fields


def tab_result(output, expected_url):
    """The pinned tool prints its own tab header before the script's result."""
    require(type(output) is str, "missing browser result")
    lines = output.splitlines()
    require(len(lines) == 2 and re.fullmatch(r"new_tab: [0-9A-F]{32} " + re.escape(expected_url), lines[0]),
            "unconfirmed browser tab")
    return lines[1]


def fresh_navigation(response, url, previous_pages):
    """Exclude delayed Save redirects even if they arrive after readback starts."""
    return (response.url == url and response.request.redirected_from is None
            and response.request.method == "GET" and response.request.is_navigation_request()
            and response.frame.page not in previous_pages
            and response.frame == response.frame.page.main_frame)


def receipt_reply(tool_output, fresh, total_label, evidence):
    """Render a result only after the independent verifier has confirmed a single effect."""
    require(all(evidence.get(field) is True for field in
                ("receipt_match", "server_record_match", "browser_readback_match", "observed_fresh_readback"))
            and all(type(evidence.get(field)) is int and evidence[field] == 1 for field in
                    ("committed_records", "submit_attempts", "accepted_submissions", "observed_save_count",
                     "observed_browser_submission_count")), "receipt not confirmed")
    reference, order = fresh
    total = order["total_pence"]
    require(type(reference) is str and re.fullmatch(r"ORDER-[0-9A-F]{12}", reference)
            and type(total) is int and 0 <= total <= 999_999 and order["currency"] == "GBP"
            and total_label == f"£{total // 100}.{total % 100:02d}", "invalid receipt fields")
    require(type(tool_output) is str and tool_output == f"order_receipt: {reference} {total}",
            "browser tool disagrees with the fresh receipt")
    return f"Saved {reference}. Total {total_label}."
