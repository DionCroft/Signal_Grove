"""Drive the lab order through a real Hermes turn and collect independent browser evidence."""
import argparse
from contextlib import contextmanager, ExitStack
from copy import deepcopy
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import re
import sqlite3
from threading import Event, Thread
from time import monotonic

from playwright.sync_api import sync_playwright

from gateway_wire import (
    Channel, MODEL, PIN, PROFILE, Provider, gateway, require_pinned_source, sign_in, signed_socket,
)
from hermes_driver import browser_scripts
from order_site import OrderSite, SPEC_PATH
from run_browser import Observations, displayed_order, external_browser, locate_page
from verify_order import require, verify


CASES = ("allow_once", "deny", "browser_confirmation_lost_after_commit",
         "phone_ack_lost_after_commit")
DENIED = "Synthetic browser order denied."


class Scenario:
    """A controlled inference peer. Each transition requires a real tool result."""
    def __init__(self, prompt):
        self.scripts = {}
        self.prompt = prompt
        self.requests = 0
        self.rejections = 0
        self.review_arrived = Event()
        self.decided = Event()
        self.save_arrived = Event()
        self.readback_allowed = Event()
        self.readback_arrived = Event()
        self.verified = Event()
        self.allowed = None
        self.final_reply = DENIED

    def release(self):
        self.decided.set()
        self.readback_allowed.set()
        self.verified.set()


class BrowserProvider(Provider):
    def do_POST(self):
        case = self.server.scenario
        if self.path != "/v1/chat/completions":
            self.send_error(404)
            return
        length = int(self.headers.get("Content-Length", "0"))
        if not 0 < length <= 8 * 1024 * 1024:
            self.send_error(400)
            return
        body = json.loads(self.rfile.read(length))
        messages = body.get("messages", [])
        try:
            require(body.get("model") == MODEL and body.get("stream") is True, "unexpected inference envelope")
            require(sum(row.get("role") == "user" and row.get("content") == case.prompt
                        for row in messages) == 1, "prompt identity changed")
            active = {tool.get("function", {}).get("name") for tool in body.get("tools", ())}
            require("browser_exec" in active, "native browser tool was unavailable")
            number = case.requests
            case.requests += 1
            if number == 0:
                require(bool(case.scripts), "browser was not attached to this run")
                result = "review"
            elif number == 1:
                self._verify_result(messages, "review")
                case.review_arrived.set()
                require(case.decided.wait(55) and case.allowed is not None, "review decision timed out")
                result = "save" if case.allowed else None
            elif number == 2 and case.allowed:
                self._verify_result(messages, "save")
                case.save_arrived.set()
                require(case.readback_allowed.wait(55), "readback timed out")
                result = "readback"
            elif number == 3 and case.allowed:
                response = self._verify_result(messages, "readback")
                found = re.findall(r"^order_receipt: (ORDER-[0-9A-F]{12}) ([0-9]+)$",
                                   response["output"], re.MULTILINE)
                require(len(found) == 1, "tool did not report exactly one receipt and total")
                reference, total = found[0]
                pounds, pence = divmod(int(total), 100)
                case.final_reply = f"Saved {reference}. Total £{pounds}.{pence:02d}."
                case.readback_arrived.set()
                require(case.verified.wait(55), "independent verification timed out")
                result = None
            else:
                raise AssertionError("unexpected inference attempt")
            self._reply(result, case)
        except (AssertionError, ValueError, TypeError, KeyError, BrokenPipeError) as error:
            case.rejections += 1
            print(f"Browser fixture stopped: {type(error).__name__}: {error}", flush=True)
            self.send_error(400, "unexpected synthetic browser exchange")

    @staticmethod
    def _verify_result(messages, step):
        tools = [row for row in messages if row.get("role") == "tool"]
        require(bool(tools), "provider did not receive the tool result")
        latest = tools[-1]
        require(latest.get("tool_call_id") == "call_lab_" + step, "tool result ID changed")
        envelope, separator, payload = latest["content"].partition("\n\n")
        require(envelope.startswith('<untrusted_tool_result source="browser_exec">\n')
                and separator and payload.endswith("\n</untrusted_tool_result>"),
                "unexpected browser result envelope")
        data = json.loads(payload.removesuffix("\n</untrusted_tool_result>"))
        require(data.get("success") is True and not data.get("error"),
                f"browser_exec did not succeed at {step}")
        return data

    def _reply(self, step, case):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        if step is None:
            self._delta({"role": "assistant", "content": case.final_reply})
            self._delta({}, "stop")
        else:
            call = {
                "index": 0, "id": "call_lab_" + step, "type": "function",
                "function": {
                    "name": "browser_exec",
                    "arguments": json.dumps({"code": case.scripts[step], "timeout_s": 25}),
                },
            }
            self._delta({"role": "assistant", "tool_calls": [call]})
            self._delta({}, "tool_calls")
        self.wfile.write(b"data: [DONE]\n\n")


@contextmanager
def inference_peer(scenario):
    server = ThreadingHTTPServer(("127.0.0.1", 0), BrowserProvider)
    server.scenario = scenario
    thread = Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield server
    finally:
        scenario.release()
        server.shutdown()
        server.server_close()
        thread.join()


def pump(context, ready, scenario, label):
    deadline = monotonic() + 42
    while not ready.is_set():
        require(scenario.rejections == 0, f"provider stopped while waiting for {label}")
        require(monotonic() < deadline, f"timed out waiting for {label}")
        # Playwright decides each browser request, including those made by Hermes.
        context.pages[0].wait_for_timeout(50)


def get_replay(channel, sid, epoch, after):
    window = channel.call("session.events.since", session_id=sid,
                          replay_epoch=epoch, last_sequence=after)
    require(not window["snapshot_required"], "gateway required a new baseline")
    seq = [row["seq"] for row in window["events"]]
    require(seq == sorted(set(seq)) and all(value > after for value in seq),
            "gateway replay cursor overlapped or went backwards")
    return window


def tool_steps(events, step_names):
    items = [event for event in events if event["type"] in ("tool.start", "tool.complete")]
    expected = [(kind, "call_lab_" + name) for name in step_names for kind in ("tool.start", "tool.complete")]
    actual = [(row["type"], row["payload"].get("tool_id")) for row in items]
    require(actual == expected, f"unexpected browser tool lifecycle for {step_names}")
    require(all(row["payload"].get("name") == "browser_exec" for row in items), "unexpected tool executor")
    require(all(not row["payload"].get("is_error") for row in items), "gateway reported a browser tool error")
    return items


def review_observation(site, page, event):
    expected = site.current_review()
    require(expected is not None, "the fixture had no pending review")
    order = displayed_order(page)
    require(order == {field: getattr(expected, field) for field in order}, "review fields changed")
    require(page.url == site.url + "/review", "review came from the wrong page")
    require(page.get_by_role("heading", name="Review order", exact=True).is_visible(),
            "the review was not displayed")
    return {
        "version": 1, "run_id": site.run_id, "session_id": site.session_id, "profile": site.profile,
        "page_revision": expected.revision, "sequence": event["seq"],
        "kind": "review_visible", "page": "review", "order": order,
    }, expected


def await_completion(context, channel, scenario, sid, epoch, after):
    deadline = monotonic() + 30
    while monotonic() < deadline:
        require(scenario.rejections == 0, "provider stopped before completion")
        snapshot = get_replay(channel, sid, epoch, after)
        completions = [row for row in snapshot["events"] if row["type"] == "message.complete"]
        if completions:
            require(len(completions) == 1 and completions[0]["payload"]["text"] == scenario.final_reply,
                    "missing or duplicate final answer")
            return snapshot
        context.pages[0].wait_for_timeout(100)
    raise TimeoutError("no terminal message event")


def saved_transcript(channel, scenario, sid, admission):
    snapshot = channel.call("session.resume", session_id=sid)
    require(snapshot["stored_session_id"] == sid, "gateway returned a different conversation")
    prompts = [row["content"] for row in snapshot["messages"] if row.get("role") == "user"]
    replies = [row["content"] for row in snapshot["messages"]
               if row.get("role") == "assistant" and row.get("content")]
    require(prompts == [scenario.prompt], "missing or duplicate stored prompt")
    require(replies == [scenario.final_reply], "missing or duplicate stored reply")
    receipt = channel.call("prompt.receipt", session_id=sid, admission_id=admission, include_result=True)
    require(receipt.get("admission_id") == admission and receipt.get("status") == "terminal"
            and receipt.get("result", {}).get("final_response") == scenario.final_reply,
            "original admission did not reach its durable receipt")


def run_order(context, origin, authorization, scenario, scratch, seed, case):
    browser_loss = case == "browser_confirmation_lost_after_commit"
    client_loss = case == "phone_ack_lost_after_commit"
    allow = case != "deny"
    with ExitStack() as stack:
        original = stack.enter_context(signed_socket(origin, authorization))
        channel = Channel(original)
        session = channel.call("session.create", request_id="browser-order-session", source="cli")
        sid = session["session_id"]
        snapshot = channel.call("session.resume", session_id=sid)
        epoch, baseline = snapshot["replay_epoch"], snapshot["last_sequence"]
        site = stack.enter_context(OrderSite(scratch / "orders.sqlite", seed, profile=PROFILE,
                                            session_id=sid, lose_confirmation=browser_loss))
        catalogue = deepcopy(site.catalogue)
        observe = Observations(context, site)
        scenario.scripts = browser_scripts(site.url)
        queued = channel.call("prompt.submit", session_id=sid, input_id="browser-order-once", text=scenario.prompt)
        admission = queued["admission_id"]
        require(queued["status"] in ("queued", "started"), "order prompt was not admitted")

        pump(context, scenario.review_arrived, scenario, "review")
        window = get_replay(channel, sid, epoch, baseline)
        review_tool = tool_steps(window["events"], ("review",))[-1]
        page = locate_page(context, site.url + "/review")
        observation, expected_review = review_observation(site, page, review_tool)
        observe.review = observation["order"]

        # Review is an observed boundary. The controller is the only caller that can grant Save.
        pre_decision = rows(site)
        require(pre_decision == (0, 0) and not observe.submits, "browser submitted before review")
        require(site.decide(expected_review, "allow_once" if allow else "deny",
                            profile=PROFILE, session_id=sid), "exact review grant failed")
        scenario.allowed = allow
        scenario.decided.set()
        if allow:
            pump(context, scenario.save_arrived, scenario, "save")
            require(rows(site) == (1, 1), "site did not record one approved save")
            if client_loss:
                drop = get_replay(channel, sid, epoch, baseline)
                tool_steps(drop["events"], ("review", "save"))
                require(not any(event["type"] == "message.complete" for event in drop["events"]),
                        "the final reply had already arrived")
                last_confirmed = drop["last_sequence"]
                original.close()
                channel = Channel(stack.enter_context(signed_socket(origin, authorization)))
            else:
                last_confirmed = baseline
            # Count an independent browser readback only when the Hermes step opened a new tab.
            before = {candidate for candidate in context.pages if candidate.url == site.url + "/receipt"}
            scenario.readback_allowed.set()
            pump(context, scenario.readback_arrived, scenario, "fresh receipt")
            receipt = locate_page(context, site.url + "/receipt")
            require(receipt not in before, "readback reused the save response document")
            require((receipt.url, 200) in observe.responses, "receipt GET did not reach the site")
            fresh = (receipt.locator("[data-reference]").inner_text(), displayed_order(receipt))
            total_label = receipt.locator("[data-total-pence]").inner_text()
            require(scenario.final_reply == f"Saved {fresh[0]}. Total {total_label}.",
                    "reply differs from independent browser readback")
        else:
            last_confirmed, fresh = baseline, None
            require(not observe.saves, "browser pressed Save after denial")
        # Do not release the mock provider's final answer before the verifier settles the browser result.
        result = verify(site.db_path, run_id=site.run_id, profile=site.profile, session_id=sid,
                        destination=site.url + "/save", catalogue=catalogue, case=case,
                        expected_submits=int(allow), expected_writes=int(allow),
                        browser=observe.report(fresh))
        scenario.verified.set()
        end = await_completion(context, channel, scenario, sid, epoch, last_confirmed)
        full = get_replay(channel, sid, epoch, baseline)
        steps = tool_steps(full["events"], ("review", "save", "readback") if allow else ("review",))
        if client_loss:
            expected_tail = [row for row in full["events"] if last_confirmed < row["seq"] <= end["last_sequence"]]
            require(end["events"] == expected_tail, "reconnected viewer saw different browser events")
        saved_transcript(channel, scenario, sid, admission)
        require(scenario.requests == (4 if allow else 2) and scenario.rejections == 0,
                "unexpected inference continuation or duplicate prompt")
        return dict(result, seed=seed, gateway_revision=PIN,
                    confirmed_review_version=observation["version"],
                    confirmed_review_revision=observation["page_revision"],
                    confirmed_review_sequence=observation["sequence"],
                    canonical_browser_events=len(steps), client_disconnect_simulated=client_loss,
                    order_attempts_before_decision=pre_decision[1], original_admission_recovered=True,
                    prompt_count=1, reply_count=1, reply_matches_receipt=allow,
                    deterministic_provider_requests=scenario.requests)


def rows(site):
    with sqlite3.connect(site.db_path.as_uri() + "?mode=ro", uri=True) as conn:
        return (conn.execute("SELECT count(*) FROM orders").fetchone()[0],
                conn.execute("SELECT count(*) FROM submissions").fetchone()[0])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hermes-source", type=Path, required=True)
    parser.add_argument("--chromium", type=Path, required=True)
    parser.add_argument("--scratch", type=Path, required=True)
    parser.add_argument("--case", choices=CASES, action="append")
    parser.add_argument("--seed", default="sample-01")
    args = parser.parse_args()
    source, scratch = args.hermes_source.resolve(), args.scratch.resolve()
    require_pinned_source(source, scratch)
    scratch.mkdir(parents=True, exist_ok=False)
    prompt = json.loads(SPEC_PATH.read_bytes())["prompt"]
    with sync_playwright() as playwright:
        for index, case in enumerate(args.case or CASES):
            folder = scratch / f"{index + 1}-{case}"
            folder.mkdir()
            scenario = Scenario(prompt)
            with external_browser(playwright, args.chromium.resolve(), folder) as (browser, endpoint):
                context, = browser.contexts
                with inference_peer(scenario) as peer:
                    with gateway(source, folder, peer, browser_endpoint=endpoint) as (origin, public_origin, password):
                        authorization = sign_in(origin, public_origin, password)
                        evidence = run_order(context, origin, authorization, scenario, folder, args.seed, case)
                        evidence["browser_build"] = browser.version
            (folder / "evidence.json").write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf8")
            print(json.dumps(evidence), flush=True)


if __name__ == "__main__":
    main()
