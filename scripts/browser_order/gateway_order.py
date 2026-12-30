"""Drive the lab order through a real Hermes turn and collect independent browser evidence."""
import argparse
from base64 import b64decode
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing, contextmanager, ExitStack
from copy import deepcopy
from functools import partial
from hashlib import sha256
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import re
from secrets import token_hex
import sqlite3
import subprocess
from threading import Event, Thread
from time import monotonic
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

from android_selector import AndroidSelector, MODELS, packet
from android_usb import APP as LAB_APP, emulator_lab_target, foreground_identity, usb_target
from browser_activity import BrowserActivity
from browser_controller import catalogue_view, fresh_navigation, receipt_reply, tab_result
from planner_selection import question, reference_choice, resolve
from selector_scripts import observe_script, review_script
from plugin.review_inbox import now_ms
from phone_planner import PHONE_CASES, STAGES, PhonePlanner
from review_preview import capture_review
from gateway_wire import (
    Channel, MODEL, PIN, PROFILE, Provider, gateway, require_pinned_source, sign_in, signed_socket,
)
from disconnect_trial import ViewerGap
from form_witness import _read as read_form
from guarded_form import FormGate
from guarded_scripts import script as form_script
from hermes_driver import browser_scripts
from order_site import OrderSite, SPEC_PATH
import lease_trial
from run_browser import Observations, displayed_order, external_browser, locate_page
from verify_order import matches_request, require, verify, verify_correction, verify_replacement


FORM_STEPS = ("item", "quantity", "pickup", "review")
RECOVERY_CASES = ("allow_once", "deny", "browser_confirmation_lost_after_commit", "phone_ack_lost_after_commit")
CHANGED_CASES = ("observed_pickup_change", "observed_quantity_change", "observed_revision_change")
REVIEW_REFUSALS = (*CHANGED_CASES, "expired", "changed_review", "wrong_profile", "stale_revision", "revoked",
                   "early_pickup_allow")
ANDROID_HANDOFF_CASES = ("correct_pickup", "correct_pickup_deny", "stop_during_save")
CORRECTION_CASES = ("correct_pickup", "correct_pickup_deny", "correct_pickup_allow")
CONTROL_CASES = ("cancel_before_save", "pause_resume", "stop_during_save", *CORRECTION_CASES)
DELAY_CASES = ("delayed_pickup", "stalled_controller", "unchanged_step")
CASES = RECOVERY_CASES + REVIEW_REFUSALS + CONTROL_CASES + DELAY_CASES + ("preview_withheld",)
PLUGIN = "plugin.signal-grove-browser-lab."
TIMELINE = PLUGIN + "timeline"
DENIED = "Synthetic browser order denied."
PHONE_REFUSALS = {
    "expired": "Order review expired. Nothing was saved.",
    "wrong_profile": "Order profile mismatch. Nothing was saved.",
    "revoked": "Order approval revoked. Nothing was saved.",
}


class Scenario:
    """A controlled inference peer. Each transition requires a real tool result."""
    def __init__(self, prompt, *, selector=False, guest=None):
        self.guest = guest
        self.shadow = guest is not None and guest.shadow
        self.selector = selector or guest is not None
        self.stepped = getattr(guest, "steps", False)
        self.form_arrived = {name: Event() for name in FORM_STEPS[:-1]}
        self.form_ready = {name: Event() for name in FORM_STEPS[:-1]}
        self.catalogue_target = None
        self.catalogue_arrived = Event()
        self.selection_ready = Event()
        self.closed = Event()
        self.site_url = None
        self.receipt_output = None
        self.receipt_target = None
        self.scripts = {}
        self.prompt = prompt
        self.requests = 0
        self.rejections = 0
        self.accept_request = Event()
        self.accept_request.set()
        self.gateway_started = Event()
        self.review_step = "review"
        self.review_arrived = Event()
        self.decided = Event()
        self.save_arrived = Event()
        self.readback_allowed = Event()
        self.readback_arrived = Event()
        self.verified = Event()
        self.allowed = None
        self.final_reply = "Catalogue observed. No order requested." if self.shadow else DENIED

    def release(self):
        self.closed.set()
        for ready in self.form_ready.values():
            ready.set()
        self.selection_ready.set()
        self.accept_request.set()
        self.allowed = False
        self.review_step = None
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
        # Simulate delayed pickup before the pinned gateway reaches its inference peer.
        if not case.accept_request.wait(40):
            case.rejections += 1
            self.send_error(408)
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
                case.gateway_started.set()
                result = "catalogue" if case.selector else "review"
            elif case.selector and number == 1:
                response = self._verify_result(messages, "catalogue")
                require(tab_result(response["output"], case.site_url) == "catalogue visible", "missing catalogue observation")
                case.catalogue_target = response["output"].split()[1]
                case.catalogue_arrived.set()
                if case.shadow:
                    result = None
                else:
                    require(case.selection_ready.wait(40), "no verified selection")
                    result = "item" if case.stepped else "review"
            elif case.stepped and 2 <= number <= len(FORM_STEPS):
                previous = FORM_STEPS[number - 2]
                response = self._verify_result(messages, previous)
                require(response["output"].strip() == previous + " visible", "unexpected form result")
                case.form_arrived[previous].set()
                require(case.form_ready[previous].wait(40), "no verified form proposal")
                result = FORM_STEPS[number - 1]
            elif case.shadow:
                raise AssertionError("unexpected continuation after catalogue")
            elif case.review_step:
                self._verify_result(messages, case.review_step)
                case.review_arrived.set()
                require(case.decided.wait(55), "review decision timed out")
                case.decided.clear()
                result = case.review_step or ("save" if case.allowed else None)
            elif case.allowed and not case.save_arrived.is_set():
                self._verify_result(messages, "save")
                case.save_arrived.set()
                require(case.readback_allowed.wait(55), "readback timed out")
                result = "readback"
            elif case.allowed and not case.readback_arrived.is_set():
                response = self._verify_result(messages, "readback")
                case.receipt_output = tab_result(response["output"], case.site_url + "/receipt")
                case.receipt_target = response["output"].split()[1]
                case.readback_arrived.set()
                require(case.verified.wait(55), "independent verification timed out")
                result = None
            else:
                raise AssertionError("unexpected inference attempt")
            if case.closed.is_set():
                # A refused selection or failed verification can leave this thread
                # waiting when the gateway exits. Never send a reply on teardown.
                self.close_connection = True
                return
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
        # Claim each fixed operation before writing to the socket, including a
        # socket which subsequently fails. No second handoff on a retry.
        script = case.scripts.pop(step) if step is not None else None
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
                    "arguments": json.dumps({"code": script, "timeout_s": 25}),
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


def pump(context, ready, scenario, label, observe):
    deadline = monotonic() + 42
    while not ready.is_set():
        observe()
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
    form = page.locator("form")
    require(form.evaluate("form => new URL(form.getAttribute('action'), document.baseURI).href") == expected.destination
            and form.locator("input[name=action]").input_value() == expected.action_id
            and form.locator("input[name=revision]").input_value() == str(expected.revision),
            "browser form disagrees with the current action or revision")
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



@contextmanager
def android_viewer(adb, origin, password, scratch, sid, context, activity, *, choice=None, prompt=None,
                   case=None, restart=False, usb_apks=None, emulator_apks=None, controller_lease=False,
                   receipt_card=False, contradict_reply=False, phone_steps=False):
    require(usb_apks is None or emulator_apks is None, "choose one Android transport")
    pair = usb_apks if usb_apks is not None else emulator_apks
    if pair is not None:
        require(choice and not controller_lease and not contradict_reply and
                (not restart or phone_steps and receipt_card), "unsupported foreground trial")
        target = usb_target if usb_apks is not None else emulator_lab_target
        base, app = target(adb, *pair)
        require(app == LAB_APP, "not the disposable Android app")
    else:
        base = [str(adb), "-P", "5038", "-s", "emulator-5590"]
        app = "org.hermesmobile.app.debug"

    def device(*args, check=True):
        return subprocess.run([*base, *args], text=True, capture_output=True, timeout=8, check=check).stdout.strip()

    if usb_apks is None:
        require(device("shell", "getprop", "ro.kernel.qemu") == "1", "use the dedicated emulator")
    port = urlsplit(origin).port
    require(port and 1024 < port < 65536 and origin == f"http://127.0.0.1:{port}", "expected lab loopback")
    mapping = f"tcp:{port}"
    nonce = token_hex(12)
    marker = "files/gateway-lab-" + nonce
    report = scratch / "android-browser-activity.log"
    test = "BrowserGatewayDecisionTest" if choice else "BrowserGatewayActivityTest"
    arguments = ["-e", "labBase", origin + "/", "-e", "labSession", sid,
                 "-e", "labNonce", nonce, "-e", "labPassword", password]
    if pair is not None:
        arguments += ["-e", "labUsbForeground", "true"]
    if controller_lease:
        require(pair is None and choice and case in ANDROID_HANDOFF_CASES and not restart,
                "Android controller handoff requires an emulator correction or Stop case")
        arguments += ["-e", "labControllerLease", "true"]
    if phone_steps:
        require(receipt_card and choice and case in PHONE_CASES and not controller_lease,
                "phone steps require the dedicated review calculator")
        arguments += ["-e", "labPhoneSteps", "true"]
    if receipt_card:
        arguments += ["-e", "labReceiptCard", "true"]
    if contradict_reply:
        arguments += ["-e", "labContradictReply", "true"]
    recovery_arguments = arguments.copy()
    if restart:
        require(case == "phone_ack_lost_after_commit" and choice == "allow_once",
                "restart requires the approved Android disconnect case")
        arguments += ["-e", "labRestart", "true"]
    if choice:
        # The synthetic prompt travels via a shell-independent marker in the test bundle.
        from base64 import b64encode
        arguments += ["-e", "labCase", case, "-e", "labChoice", choice, "-e", "labPrompt64", b64encode(prompt.encode()).decode()]

    def launch(stack, test_name, extras, output):
        command = [*base, "shell", "am", "instrument", "-w", "-e", "class",
                   "org.hermesmobile.app." + test_name, *extras, app + ".test/androidx.test.runner.AndroidJUnitRunner"]
        log = stack.enter_context(output.open("wb"))
        return stack.enter_context(subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT))

    # Never steal a pre-existing reverse port. Only release this trial's matching pair.
    device("reverse", "--no-rebind", mapping, mapping)
    try:
        with ExitStack() as stack:
            work = launch(stack, test, arguments, report)
            stopped = False

            def observe(expected, *, prefix=False, pulse=True):
                deadline = monotonic() + 35
                while monotonic() < deadline:
                    actual = device("shell", "run-as", app, "cat", marker, check=False)
                    if actual == expected or prefix and actual.startswith(expected):
                        return actual.removeprefix(expected)
                    require(work.poll() is None, "Android browser activity test exited early. Inspect its log.")
                    if pulse:
                        activity.pulse()
                    context.pages[0].wait_for_timeout(100)
                raise TimeoutError("Android browser activity marker timed out.")

            def stop_client(pid):
                nonlocal stopped
                require(restart and not stopped and work.poll() is None, "unexpected instrumentation state")
                if pair is not None:
                    require(target(adb, *pair) == (base, LAB_APP), "lab target changed before restart")
                else:
                    require(device("shell", "getprop", "ro.kernel.qemu") == "1" and
                            device("shell", "getprop", "ro.build.version.sdk") == "26",
                            "ordinary debug restart requires the Android 8 lab emulator")
                require(pid.isdecimal() and device("shell", "pidof", app) == pid,
                        "the checkpoint did not come from this debug process")
                device("shell", "am", "force-stop", app)
                work.wait(timeout=12)
                check = subprocess.run([*base, "shell", "pidof", app], capture_output=True, timeout=8)
                require(check.returncode == 1 and not check.stdout.strip() and not check.stderr.strip(),
                        "could not confirm debug process termination")
                require("OK (1 test)" not in report.read_text(encoding="utf8", errors="replace"),
                        "test ended normally before process termination")
                stopped = True

            def open_lab_window(ready):
                observe(ready, pulse=False)
                started = device("shell", "am", "start", "-W", "-n", LAB_APP + "/androidx.activity.ComponentActivity")
                require("Status: ok" in started, "isolated Android lab could not reach the foreground")

            def signal(suffix="settled"):
                nonlocal work, report
                if restart:
                    require(stopped and suffix == "settled" and work.poll() is not None,
                            "cannot reopen before process termination and receipt recovery")
                    report = scratch / "android-browser-restart.log"
                    # No prompt, decision, admission, run or checkpoint is passed to the new process.
                    if pair is not None:
                        require(target(adb, *pair) == (base, LAB_APP), "lab target changed during recovery")
                    work = launch(stack, "BrowserGatewayRestartTest", recovery_arguments, report)
                    if pair is not None:
                        open_lab_window("browser_recovery_foreground_ready")
                else:
                    device("shell", "run-as", app, "touch", marker + "-" + suffix)

            try:
                if pair is not None:
                    open_lab_window("browser_foreground_ready")
                yield observe, signal, stop_client
                require(work.wait(timeout=12) == 0, "Android browser activity instrumentation failed")
                detail = report.read_text(encoding="utf8", errors="replace")
                require("OK (1 test)" in detail and "FAILURES" not in detail, "Android did not verify the activity card")
            finally:
                if work.poll() is None:
                    work.terminate()
                    work.wait(timeout=6)
                if pair is not None:
                    # Never select another device or a replacement installation for cleanup.
                    require(target(adb, *pair) == (base, LAB_APP), "lab target changed before cleanup")
                    device("shell", "am", "force-stop", LAB_APP)
    finally:
        routes = [line.split()[-2:] for line in device("reverse", "--list").splitlines()]
        require([mapping, mapping] in routes, "lab reverse port changed or disappeared")
        device("reverse", "--remove", mapping)
        require(not any(line.split()[-2:] == [mapping, mapping]
                        for line in device("reverse", "--list").splitlines()), "lab reverse port remained")


def read_timeline(channel, sid, run_id=None, after=0):
    report = channel.call(TIMELINE, session_id=sid, profile=PROFILE, run_id=run_id, after=after)
    require(report["version"] == 1 and report["session_id"] == sid, "browser timeline crossed sessions")
    return report["run"]


def check_receipt_replay(initial, tail, replay, empty, fresh):
    """The independent browser observation is the only source of the card's reference."""
    phone_steps = "phone_steps" in initial
    events = initial["events"][:7 if phone_steps else 4] + tail["events"]
    for window in (initial, tail, replay, empty):
        require(("phone_steps" in window) == phone_steps and (not phone_steps or
                (type(window["phone_steps"]) is int and window["phone_steps"] == 1)),
                "phone planner capability changed during replay")
        version = window.get("verified_receipt")
        require(type(version) is int and version == 1 and window["run_id"] == initial["run_id"],
                "receipt capability or run changed during replay")
    require(replay["events"] == events and not empty["events"]
            and len(events) == tail["latest_sequence"] == replay["latest_sequence"] == empty["latest_sequence"],
            "receipt replay changed the event history")
    references = [row for row in events if "reference" in row]
    if fresh is None:
        require(not references and all(row["kind"] != "verified" for row in events),
                "a refused order produced a receipt")
    else:
        last = events[-1]
        require(references == [last] and last["kind"] == "verified"
                and last["reference"] == fresh[0] and last["order"] == fresh[1],
                "receipt differs from the independently verified order")


def recorded_decision(context, channel, activity, site, offer, expected, choice, *,
                      from_android=False, case=None, viewer=None, prior_phone_review=None):
    if case == "wrong_profile":
        try:
            channel.call(PLUGIN + "decide", session_id=site.session_id, profile="unserved-lab",
                         review=offer, choice="allow_once")
        except AssertionError as error:
            require(str(error).endswith("profile_mismatch"), "unexpected wrong-profile failure")
            owner = channel.call(PLUGIN + "review", session_id=site.session_id, profile=site.profile,
                                 run_id=site.run_id, revision=expected.revision)
            require(owner["review"] == offer, "wrong profile affected the owner's active review")
            return "refused"
        raise AssertionError("wrong profile reached the decision inbox")
    if case == "expired":
        while now_ms() < offer["expires_ms"]:
            activity.pulse()
            context.pages[0].wait_for_timeout(50)
        result = channel.call(PLUGIN + "decide", session_id=site.session_id, profile=site.profile,
                              review=offer, choice="allow_once")
        require(result["status"] == "expired", "expired review was recorded")
        return "expired"
    if not from_android:
        visible = channel.call(PLUGIN + "review", session_id=site.session_id, profile=site.profile,
                               run_id=site.run_id, revision=expected.revision)
        require(visible["review"] == offer, "gateway returned a different review")
        decision = dict(session_id=site.session_id, profile=site.profile, review=visible["review"], choice=choice)
        result = channel.call(PLUGIN + "decide", **decision)
        require(result == {"version": 1, "status": "recorded"}, "authenticated decision was not recorded")
        if isinstance(channel, lease_trial.Peer):
            channel.finish(offer, choice)
            if case == "cancel_before_save":
                lease_trial.refuse_viewer_stop(viewer, "review")
                send_control(channel, site, "stop")
        else:
            require(channel.call(PLUGIN + "decide", **decision) == result, "same decision changed on retry")
            opposite = "deny" if choice == "allow_once" else "allow_once"
            require(channel.call(PLUGIN + "decide", **{**decision, "choice": opposite})["status"] == "decided",
                    "an opposite decision replaced the first one")

    if case == "revoked":
        require(site.withdraw_pending(expected, "revoked"), "revocation did not close the review")
    while True:
        result = activity.take_decision(offer, expected, site, prior_phone_review=prior_phone_review)
        if result != "waiting":
            return result
        activity.pulse()
        context.pages[0].wait_for_timeout(100)


def verify_refusal_replay(channel, activity, site, offer, expected, case):
    """A new viewer can inspect the refusal, but cannot revive the closed review."""
    sid = site.session_id
    params = dict(session_id=sid, profile=site.profile, run_id=site.run_id, revision=offer["revision"])
    for options in ({}, {"preview": True}):
        status = channel.call(PLUGIN + "review", **params, **options)
        require(status["review"] is None and status.get("preview") is None, "closed form became actionable")
        if case == "wrong_profile":
            require(status["server_ms"] < offer["expires_ms"], "checked only after natural expiry")

    # A recorded answer can be acknowledged again without issuing a second grant.
    recorded = None if case in ("wrong_profile", "expired") else "deny" if case == "deny" else "allow_once"
    for choice in ("allow_once", "deny"):
        reply = channel.call(PLUGIN + "decide", session_id=sid, profile=site.profile, review=offer, choice=choice)
        target = "changed" if recorded is None else "recorded" if choice == recorded else "decided"
        require(reply["status"] == target, "late decision changed a closed review")
    require(BrowserActivity.take_recorded_decision(activity.path, offer, expected, site) == "denied",
            "controller left the terminal state")
    sequence = activity.boundary()["sequence"]
    timeline = read_timeline(channel, sid, site.run_id, sequence - 1)
    require(sequence == (8 if activity.phone_steps else 5) and timeline["latest_sequence"] == sequence
            and [e["kind"] for e in timeline["events"]] == ["denied"], "refusal was replayed as new work")
    if activity.phone_steps:
        require(timeline["events"][0]["reason"] == case, "replayed a different closure")
    with site.db() as db:
        (state,), = db.execute("SELECT state FROM review WHERE run_id=?", (site.run_id,))
    expected_state = {"deny": "denied", "revoked": "revoked"}.get(case, "cancelled")
    require(state == expected_state and rows(site) == (0, 0), "refused site review remained open")
    return dict(reconnected=True, hidden=True, late_choices_checked=2, site_state=state)


def send_control(channel, site, command, *, revision=None):
    timeline = read_timeline(channel, site.session_id, site.run_id)
    params = dict(session_id=site.session_id, profile=site.profile, run_id=site.run_id,
                  sequence=timeline["latest_sequence"], command=command)
    if revision is not None:
        params["revision"] = revision
    for _ in range(2):
        require(channel.call(PLUGIN + "control", **params) == {"version": 1, "status": "recorded"},
                "control or identical replay failed")


def wait_for_step(context, activity, expected, limit=20):
    deadline = monotonic() + limit
    while activity.step() not in expected:
        require(monotonic() < deadline, "browser control timed out")
        activity.pulse()
        context.pages[0].wait_for_timeout(75)
    return activity.step()


def publish_review(activity, channel, site, page, observation, expected, *, withheld=False, lifetime_ms=35_000):
    if withheld:
        # Fixture-only overlay. The DOM order and grant are unchanged.
        page.evaluate("""() => {
            const rect = document.querySelector('[data-order]').getBoundingClientRect();
            const extra = document.createElement('div');
            extra.textContent = 'Out of scope';
            Object.assign(extra.style, {position:'fixed', left:rect.x + 5 + 'px', top:rect.y + 5 + 'px',
                background:'white', color:'black', zIndex:'99'});
            document.body.appendChild(extra);
        }""")
        require(displayed_order(page) == observation["order"], "overlay changed the reviewed order")
    crop = capture_review(page, site, expected, observation["order"])
    require((crop is None) == withheld, "unexpected result from the review crop comparison")
    offer = activity.offer_review(expected, observation["order"], gateway_sequence=observation["sequence"],
                                  lifetime_ms=lifetime_ms, preview=crop)
    if offer is None:
        return None
    visible = channel.call(PLUGIN + "review", session_id=site.session_id, profile=site.profile,
                           run_id=site.run_id, revision=expected.revision, preview=True)
    require(visible["review"] == offer, "preview request changed the review")
    image = visible["preview"]
    if withheld:
        require(image is None, "the unexpected pixels left the controller")
    else:
        require(image and image["sha256"] == sha256(crop).hexdigest()
                and b64decode(image["data"], validate=True) == crop and image["review_id"] == offer["id"],
                "the gateway did not serve the exact witnessed crop")
    return offer


def fresh_review(context, site, scenario, activity, channel, epoch, baseline, review_steps, previous,
                 *, pickup, quantity=3):
    """Observe a second real browser document before deciding whether it may be offered."""
    before = set(context.pages)
    name = f"refresh_{len(review_steps)}"
    scenario.scripts[name] = browser_scripts(site.url, pickup=pickup, quantity=quantity)["review"]
    scenario.review_step = name
    scenario.review_arrived.clear()
    scenario.decided.set()
    pump(context, scenario.review_arrived, scenario, "refreshed review", activity.pulse)
    review_steps.append(name)
    replay = get_replay(channel, site.session_id, epoch, baseline)
    tool = tool_steps(replay["events"], review_steps)[-1]
    page = locate_page(context, site.url + "/review")
    require(page not in before, "resume reused the old review document")
    observation, expected = review_observation(site, page, tool)
    require(expected.revision > previous.revision and expected.action_id != previous.action_id,
            "resume reused the prior site revision")
    return page, observation, expected


def observe_replacement(context, site, scenario, activity, channel, epoch, baseline, review_steps,
                        original, offer, case, android_observe):
    """Replace a form while a decision is pending or the phone has its review open."""
    scope = dict(session_id=site.session_id, profile=site.profile)
    stale = dict(**scope, review=offer, choice="allow_once")
    if android_observe:
        android_observe("browser_change_ready")
        require(activity.decision(offer) is None, "unexpected phone decision")
    else:
        require(channel.call(PLUGIN + "decide", **stale)["status"] == "recorded",
                "missing pending grant for the replacement race")
    pickup = "A" if case == "observed_pickup_change" else original.pickup
    quantity = 2 if case == "observed_quantity_change" else original.quantity
    _, observation, revised = fresh_review(
        context, site, scenario, activity, channel, epoch, baseline, review_steps, original,
        pickup=pickup, quantity=quantity)
    require((revised.sku, revised.pickup, revised.quantity) == (original.sku, pickup, quantity),
            "the second document did not show the intended replacement")
    require(activity.invalidate_review(offer, original, revised, observation["order"],
                                       gateway_sequence=observation["sequence"], site=site),
            "changed review was not closed")
    require(activity.decision(offer) is None and activity.take_decision(offer, original, site) == "refused",
            "a stale decision survived the replacement")
    for revision in (original.revision, revised.revision):
        visible = channel.call(PLUGIN + "review", **scope, run_id=site.run_id, revision=revision, preview=True)
        require(visible["review"] is None and visible["preview"] is None, "a replaced review was still available")
    require(channel.call(PLUGIN + "decide", **stale)["status"] == "changed", "stale decision accepted")
    return observation, revised


def refresh_order(context, site, scenario, activity, channel, epoch, baseline, review_steps, previous,
                  catalogue, correction):
    """A resume uses a second native tool result. It never reuses the prior grant."""
    pickup = correction["pickup"] if correction else previous.pickup
    page, observation, expected = fresh_review(
        context, site, scenario, activity, channel, epoch, baseline, review_steps, previous, pickup=pickup)
    if correction:
        verify_correction(catalogue=catalogue, after=observation["order"], **correction)
    offer = publish_review(activity, channel, site, page, observation, expected)
    return observation, expected, offer


def observe_delay(channel, site, activity, android_observe, case):
    """Keep the gateway available. Only the test controller can advance the activity journal."""
    activity.pulse()
    before = read_timeline(channel, site.session_id, site.run_id)
    boundary = "received" if case == "delayed_pickup" else "catalogue"
    require(before["events"][-1]["kind"] == boundary, "unexpected delay injection point")
    stale = case == "stalled_controller"
    android_observe("browser_delay_observed", pulse=not stale)
    after = read_timeline(channel, site.session_id, site.run_id)
    require(before["events"] == after["events"] and before["run_id"] == after["run_id"] == site.run_id,
            "browser activity changed before the Android warning")
    duration = after["server_ms"] - after["events"][-1]["at_ms"]
    age = after["server_ms"] - after["heartbeat_ms"]
    require(duration >= 15_000 and rows(site) == (0, 0), "warning was early or the browser submitted")
    if stale:
        require(before["heartbeat_ms"] == after["heartbeat_ms"] and age >= 15_000,
                "the stopped controller reported a heartbeat")
    else:
        require(before["heartbeat_ms"] < after["heartbeat_ms"] and age < 15_000,
                "the live controller stopped reporting")
    activity.pulse()
    return dict(step=boundary, step_age_ms=duration, heartbeat_age_ms=age, android_warning_verified=True)


class HeldConfirmation:
    """Stop with a committed POST whose browser response is still pending."""
    def __init__(self):
        self.committed = Event()
        self.release = Event()
        self.timed_out = Event()

    def __call__(self):
        self.committed.set()
        if not self.release.wait(23):
            self.timed_out.set()


class CatalogueObservers:
    """No reference method. Both models receive the identical witnessed observation."""
    shadow = True

    def __init__(self, adb, digest):
        self.models = tuple(AndroidSelector(name, adb, digest) for name in MODELS)

    def observe(self, probe, items, fields, nonce):
        digest = sha256(packet(probe)).hexdigest()
        scores = [model.observe(probe, items, fields, nonce) for model in self.models]
        require(digest == sha256(packet(probe)).hexdigest(), "observation changed")
        return dict(packet_sha256=digest, scores=scores)


def check_target(context, page, expected):
    session = context.new_cdp_session(page)
    try:
        target = session.send("Target.getTargetInfo")["targetInfo"]["targetId"]
    finally:
        session.detach()
    require(target == expected, "browser tool and observed tab disagree")


def witnessed_page(context, response, scenario, prior_pages):
    require(fresh_navigation(response, scenario.site_url, prior_pages), "not a fresh catalogue")
    page = response.frame.page
    check_target(context, page, scenario.catalogue_target)
    require(page.evaluate("""() => {
        if (window.__groveSeen !== document.body.innerHTML) return false;
        const form = document.querySelector("main > form");
        const q = form.elements.namedItem("quantity"), p = form.elements.namedItem("pickup");
        const buttons = form.querySelectorAll("button");
        return q.id === "quantity" && q.name === "quantity" && q.type === "number" && !q.value && !q.disabled && q.required &&
            q.min === "1" && q.max === "99" && p.id === "pickup" && p.type === "select-one" &&
            p.name === "pickup" && p.selectedIndex === 0 && !p.value && !p.disabled && p.required && [...p.options].map(o => o.value).join(",") === ",A,B" &&
            [...p.options].every(o => !o.disabled) && buttons.length === 1 &&
            buttons[0].type === "submit" && buttons[0].innerText === "Review order" &&
            [q, p, buttons[0]].every(el => el.checkVisibility() && !el.disabled);
    }"""), "live catalogue controls changed")
    return catalogue_view(response, scenario.site_url)


def shadow_counts(site, observe, responses):
    with closing(sqlite3.connect(site.db_path.as_uri() + "?mode=ro", uri=True)) as db:
        counts = [db.execute(f"SELECT count(*) FROM {table}").fetchone()[0]
                  for table in ("review", "submissions", "orders")]
    require(counts == [0, 0, 0] and site.current_review() is None and not observe.saves
            and not observe.submits and len(responses) == 1, "observation affected the site")


def android_proposal(context, observe, method, *observations):
    # Keep Playwright routing and the host heartbeat moving during guest checks.
    with ThreadPoolExecutor(max_workers=1) as executor:
        pending = executor.submit(method, *observations)
        while not pending.done():
            observe()
            context.pages[0].wait_for_timeout(50)
        return pending.result()


def guarded_steps(context, scenario, site, observe, responses, prior, items, index,
                  prefix, replay, progress):
    """Release exactly one immutable program per verified Android reference decision."""
    response, = responses
    page = response.frame.page
    gate = FormGate(items, index)
    markup = page.evaluate("window.__groveSeen")

    def witness(expected):
        shadow_counts(site, observe, responses)
        require(fresh_navigation(response, site.url, prior), "form moved")
        check_target(context, page, scenario.catalogue_target)
        return read_form(page, site.url, markup, expected)

    witness(dict(sku=None, quantity=None, pickup=None))
    scenario.scripts["item"] = form_script("item", index)
    scenario.selection_ready.set()
    for previous in FORM_STEPS[:-1]:
        pump(context, scenario.form_arrived[previous], scenario, previous, progress)
        prefix.append(previous)
        completed = tool_steps(replay()["events"], prefix)[-1]
        expected = gate.expected()
        offer = gate.issue(witness(expected))
        if isinstance(scenario.guest, PhonePlanner):
            raw = android_proposal(context, progress, scenario.guest.form_page, offer, expected["sku"],
                                   STAGES[len(prefix) - 1], completed["seq"])
        else:
            raw = android_proposal(context, progress, scenario.guest.form, offer)
        step = gate.accept(offer, raw, witness(expected))
        require(not scenario.closed.is_set() and not scenario.rejections, "form handoff closed")
        scenario.scripts[step] = form_script(step, index)
        scenario.form_ready[previous].set()


def run_order(context, origin, authorization, scenario, scratch, seed, case, activity, android=None,
              android_review=False, android_restart=False, *, controller_lease=False, disconnect_all=False,
              receipt_card=False, contradict_reply=False):
    require(not contradict_reply or (receipt_card and case in RECOVERY_CASES),
            "contradictory replies require a receipt trial")
    phone_steps = isinstance(scenario.guest, PhonePlanner)
    require(case != "correct_pickup_allow" or phone_steps, "edited approval requires the Android form controller")
    if phone_steps:
        require(android_review and android and receipt_card and not controller_lease and case in PHONE_CASES
                and scenario.guest.activity is activity, "invalid phone planner trial")
    phone_refusal = phone_steps and case in PHONE_REFUSALS
    changed = case in CHANGED_CASES
    observe_only = changed or (phone_refusal and case != "revoked")
    browser_loss = case == "browser_confirmation_lost_after_commit"
    client_loss = case == "phone_ack_lost_after_commit"
    gap = ViewerGap(scratch, controller_lease, android_review) if disconnect_all else None
    cancel = case == "cancel_before_save"
    deny = case in ("deny", "correct_pickup_deny", "preview_withheld")
    require(scenario.shadow == (case == "catalogue_only"), "wrong Android trial role")
    allow = not scenario.shadow and not deny and case not in ("cancel_before_save", *REVIEW_REFUSALS)
    correction = None
    prior_phone_review = None
    stop_in_flight = case == "stop_during_save"
    delay_proof = None
    if case == "delayed_pickup":
        scenario.accept_request.clear()
    with ExitStack() as stack:
        original = stack.enter_context(signed_socket(origin, authorization))
        channel = Channel(original)
        session = channel.call("session.create", request_id="browser-order-session", source="cli")
        sid = session["session_id"]
        snapshot = channel.call("session.resume", session_id=sid)
        epoch, baseline = snapshot["replay_epoch"], snapshot["last_sequence"]
        site = stack.enter_context(OrderSite(scratch / "orders.sqlite", seed, profile=PROFILE,
                                            session_id=sid, lose_confirmation=browser_loss))
        held = HeldConfirmation()
        if stop_in_flight:
            site.before_confirmation = held
            stack.callback(held.release.set)
        scenario.site_url = site.url
        catalogue = deepcopy(site.catalogue)
        observe = Observations(context, site)
        # Seed one deliberately wrong first page. Only the accepted control can change it.
        wrong_pickup = case in ("correct_pickup", "early_pickup_allow")
        prior_pages = set(context.pages)
        if scenario.shadow:
            # The observation trial can only GET the synthetic catalogue.
            context.route("**/*", lambda route: route.fallback() if (
                route.request.method == "GET" and route.request.url == site.url) else route.abort())
        else:
            scenario.scripts = browser_scripts(site.url, pickup="A" if wrong_pickup else "B")
        tool_prefix = []
        catalogue_responses = []
        if scenario.selector:
            tool_prefix = ["catalogue"]
            scenario.scripts.pop("review", None)
            scenario.scripts["catalogue"] = observe_script(site.url)
            context.on("response", lambda r: catalogue_responses.append(r) if r.url == site.url else None)
        choice = "deny" if deny else "allow_once"
        stack.callback(activity.discard_preview)
        android_observe = None
        android_settled = None
        if android_review:
            # Only Android submits the prompt. The optional handoff uses a separate initial controller.
            original.close()
            channel = Channel(stack.enter_context(signed_socket(origin, authorization)))
            android_observe, android_settled, stop_client = stack.enter_context(
                android(sid, context, activity, choice="observe" if observe_only else choice,
                        prompt=scenario.prompt, case=case,
                        restart=android_restart))
            admission = android_observe("browser_prompt_admitted ", prefix=True, pulse=False)
            require(8 <= len(admission) <= 256 and re.fullmatch(r"[A-Za-z0-9_-]+", admission),
                    "Android did not report a valid native admission")
        else:
            queued = channel.call("prompt.submit", session_id=sid, input_id="browser-order-once", text=scenario.prompt)
            admission = queued["admission_id"]
            require(queued["status"] in ("queued", "started"), "order prompt was not admitted")
        activity.start(site.run_id, sid)
        activity.pulse()
        if case == "delayed_pickup":
            delay_proof = observe_delay(channel, site, activity, android_observe, case)
            require(not scenario.gateway_started.is_set() and not observe.responses,
                    "browser activity began before simulated pickup")
            scenario.accept_request.set()
        gateway_seen = False
        catalogue_seen = False

        def observe_progress():
            nonlocal gateway_seen, catalogue_seen, delay_proof
            if not scenario.gateway_started.is_set():
                return
            activity.pulse()
            if not gateway_seen:
                activity.record("gateway_started")
                gateway_seen = True
            # A phone step is published only after the completed tool and the page agree.
            if not phone_steps and not catalogue_seen and (site.url, 200) in observe.responses:
                started = next(event for event in get_replay(channel, sid, epoch, baseline)["events"]
                               if event["type"] == "tool.start"
                               and event["payload"].get("tool_id") == ("call_lab_catalogue" if scenario.selector else "call_lab_review"))
                activity.record("catalogue", gateway_sequence=started["seq"])
                catalogue_seen = True
                if case in ("stalled_controller", "unchanged_step"):
                    delay_proof = observe_delay(channel, site, activity, android_observe, case)

        if scenario.selector:
            pump(context, scenario.catalogue_arrived, scenario, "catalogue", observe_progress)
            observe_progress()
            replay = get_replay(channel, sid, epoch, baseline)
            completed = tool_steps(replay["events"], tool_prefix)[-1]
            response, = catalogue_responses
            items, fields = witnessed_page(context, response, scenario, prior_pages)
            require(items == catalogue, "unexpected site catalogue")
            nonce = token_hex(32)
            probe = question(items, fields, nonce)
            if scenario.shadow:
                # The provider has no review or save program. Settle its one GET before inference.
                end = await_completion(context, channel, scenario, sid, epoch, baseline)
                steps = tool_steps(end["events"], ["catalogue"])
                saved_transcript(channel, scenario, sid, admission)
                require(scenario.requests == 2 and not scenario.rejections and not scenario.scripts
                        and not scenario.selection_ready.is_set(), "unexpected observation handoff")
                shadow_counts(site, observe, catalogue_responses)
                metrics = scenario.guest.observe(probe, items, fields, nonce)
                require(witnessed_page(context, response, scenario, prior_pages) == (items, fields),
                        "observation changed during local inference")
                shadow_counts(site, observe, catalogue_responses)
                return dict(case=case, seed=seed, gateway_revision=PIN, prompt_count=1, reply_count=1,
                            original_admission_recovered=True, canonical_browser_events=len(steps),
                            deterministic_provider_requests=scenario.requests, review_count=0,
                            submit_attempts=0, committed_records=0, shadow=metrics)
            if phone_steps:
                raw = android_proposal(context, observe_progress, scenario.guest.catalogue, probe, completed["seq"])
            elif scenario.guest:
                raw, selector_stats = android_proposal(context, observe_progress, scenario.guest.reference, probe)
            else:
                raw = reference_choice(probe.prompt)
            current, layout = witnessed_page(context, response, scenario, prior_pages)
            index = resolve(current, layout, nonce, raw)
            require(len(catalogue_responses) == 1 and site.current_review() is None
                    and not observe.submits and rows(site) == (0, 0), "effect before selection")
            if scenario.stepped:
                guarded_steps(context, scenario, site, observe, catalogue_responses, prior_pages, current, index,
                              tool_prefix, lambda: get_replay(channel, sid, epoch, baseline), observe_progress)
            else:
                scenario.scripts["review"] = review_script(index)
                scenario.selection_ready.set()
        pump(context, scenario.review_arrived, scenario, "review", observe_progress)
        observe_progress()
        window = get_replay(channel, sid, epoch, baseline)
        review_steps = tool_prefix + ["review"]
        review_tool = tool_steps(window["events"], review_steps)[-1]
        page = locate_page(context, site.url + "/review")
        observation, expected_review = review_observation(site, page, review_tool)
        observe.review = observation["order"]
        if scenario.selector:
            require(page == response.frame.page, "review moved to another tab")
            require(observe.review["sku"] == current[index]["sku"]
                    and matches_request(current, observe.review), "review differs from selection")
        # Let the emulator display the dialog before its real deadline passes.
        lifetime = (7_000 if phone_steps else 1_250) if case == "expired" else 35_000
        offer = publish_review(activity, channel, site, page, observation, expected_review,
                               withheld=case == "preview_withheld", lifetime_ms=lifetime)
        first_timeline = read_timeline(channel, sid)
        prefix = ["received", "gateway_started", *(STAGES if phone_steps else ("catalogue",)), "review"]
        review_cursor = len(prefix)
        require(first_timeline["run_id"] == site.run_id and first_timeline["heartbeat_ms"] is not None
                and [row["kind"] for row in first_timeline["events"][:review_cursor]] == prefix,
                "authenticated timeline did not contain the witnessed review")

        # Review is an observed boundary. The controller is the only caller that can grant Save.
        pre_decision = rows(site)
        require(pre_decision == (0, 0) and not observe.submits, "browser submitted before review")
        if phone_refusal:
            # Synchronize the fault with the real review UI. Only revocation follows a phone Allow.
            # A synthetic host checks the server independently on expiry and profile mismatch.
            android_observe("browser_refusal_ready")
            pending = activity.decision(offer)
            require((pending is None if observe_only else pending and pending[0] == "allow_once")
                    and activity.step() == "review" and rows(site) == (0, 0) and not observe.submits,
                    "unexpected decision or submission at phone review boundary")
            scenario.final_reply = PHONE_REFUSALS[case]
        if changed:
            require(matches_request(catalogue, observe.review), "original form differed from the request")
            observation, revised = observe_replacement(
                context, site, scenario, activity, channel, epoch, baseline, review_steps,
                expected_review, offer, case, android_observe)
            observe.review = observation["order"]
            scenario.final_reply = "Order review replaced. Nothing was saved."
        elif case in ("changed_review", "stale_revision"):
            activity.discard_preview()
            pickup = "A" if case == "changed_review" else expected_review.pickup
            revised = site.stage(expected_review.sku, expected_review.quantity, pickup)
            require(revised.revision > expected_review.revision and revised.action_id != expected_review.action_id,
                    "fixture did not change the exact reviewed order")
        viewer = None
        if controller_lease and android_review:
            viewer = lease_trial.handover_to_android(
                stack, origin, authorization, activity, site, offer, android_observe, android_settled, case)
        elif controller_lease:
            def drop_all(first, second):
                checkpoint = get_replay(channel, sid, epoch, baseline)
                gap.arm()
                for socket in (original, second.channel.ws, first.channel.ws):
                    socket.close()
                gap.wait_empty(context, activity)
                require(activity.take_decision(offer, expected_review, site) == "waiting"
                        and rows(site) == (0, 0) and not observe.submits, "pending decision crossed the gate")
                gap.before_reconnect(context, activity)
                replacement = lease_trial.Peer(stack, origin, authorization, site)
                get_replay(replacement, sid, epoch, checkpoint["last_sequence"])
                resumed = replacement.call("session.resume", session_id=sid)
                require(resumed["stored_session_id"] == sid and resumed["replay_epoch"] == epoch,
                        "new controller attached to another conversation")
                return replacement

            channel, viewer = lease_trial.handover(stack, origin, authorization, context, activity, site, offer, case,
                                                   drop_all=drop_all if gap else None)
        elif not android_review and (cancel or case == "pause_resume" or case in CORRECTION_CASES):
            # Force the race where Allow was already received but Save has not been dispatched.
            result = channel.call(PLUGIN + "decide", session_id=sid, profile=PROFILE, review=offer, choice="allow_once")
            require(result["status"] == "recorded", "expected pending decision before control")
            send_control(channel, site, "stop" if cancel else "pause")
        elif phone_steps and case in CORRECTION_CASES:
            # Keep the initial B offer out of the save path even if a decision races Pause.
            wait_for_step(context, activity, ("paused", "resuming", "stopping"), 35)
        while True:
            step = activity.step()
            if changed:
                require(step == "review_changed", "replacement did not terminate the review")
                decision = "refused"
            elif step in ("paused", "resuming", "stopping"):
                decision = step
            else:
                decision = recorded_decision(context, channel, activity, site, offer, expected_review,
                                             choice, from_android=android_review, case=case, viewer=viewer,
                                             prior_phone_review=prior_phone_review)
            activity.discard_preview()
            retired = channel.call(PLUGIN + "review", session_id=sid, profile=site.profile,
                                   run_id=site.run_id, revision=offer["revision"], preview=True)
            require(retired["preview"] is None, "the gateway retained a superseded crop")
            if decision not in ("paused", "resuming"):
                break
            require(len(review_steps) == len(tool_prefix) + 1, "only one revision change is supported in this trial")
            require(activity.decision(offer) is None and not observe.submits and rows(site) == (0, 0),
                    "pause retained an earlier decision or submitted the form")
            if not android_review:
                if case in CORRECTION_CASES:
                    command = "resume_pickup_b" if case == "correct_pickup" else "resume_pickup_a"
                    send_control(channel, site, command, revision=expected_review.revision)
                else:
                    send_control(channel, site, "resume")
            wait_for_step(context, activity, ("resuming", "stopping"), 35)
            boundary = activity.boundary()
            if boundary["kind"] == "stopping":
                decision = "stopping"
                break
            require(boundary["kind"] == "resuming", "resume was not journalled")
            prior = offer
            if "pickup" in boundary:
                require(boundary["revision"] == expected_review.revision, "stale correction")
                require(boundary["pickup"] == ("B" if case == "correct_pickup" else "A"),
                        "unexpected pickup direction")
                correction = {"before": observe.review, "pickup": boundary["pickup"]}
            require((correction is not None) == (case in CORRECTION_CASES), "unexpected pickup control")
            observation, expected_review, offer = refresh_order(
                context, site, scenario, activity, channel, epoch, baseline, review_steps, expected_review,
                catalogue, correction)
            if offer is None:
                require(activity.step() == "stopping", "fresh review was unexpectedly refused")
                decision = "stopping"
                break
            observe.review = observation["order"]
            require(offer["id"] != prior["id"] and activity.decision(offer) is None,
                    "a decision crossed review boundaries")
            challenger = viewer if controller_lease and android_review else channel
            stale = challenger.call(PLUGIN + "decide", session_id=sid, profile=PROFILE, review=prior, choice="allow_once")
            require(stale["status"] == "changed", "superseded review was accepted")
            if phone_steps and correction:
                require(offer["revision"] == 2 and prior["revision"] == 1
                        and prior["order"]["pickup"] == "B" and offer["order"] == dict(prior["order"], pickup="A")
                        and not observe.saves and not observe.submits and rows(site) == (0, 0),
                        "pickup edit changed other fields or submitted before the new decision")
                if case == "correct_pickup_allow":
                    prior_phone_review = prior
        if decision == "stopping":
            require(site.withdraw_pending(expected_review, "cancelled"), "stop did not close the pending order")
            scenario.final_reply = "Order cancelled. Nothing was saved."
        if case in REVIEW_REFUSALS:
            require(decision in ("expired", "refused"), "a refused review released the save")
            if not changed and case != "revoked":
                # The controller ends this synthetic run. A rejected RPC on its own has no authority to do so.
                pending = revised if case in ("changed_review", "stale_revision") else expected_review
                require(site.withdraw_pending(pending, "cancelled"), "refused site review was not retired")
        elif cancel:
            require(decision == "stopping", "stop did not intercept Save")
        else:
            require(decision == choice, "exact review grant failed")
        if contradict_reply and case == "deny":
            # Only the controlled peer's chat text changes. No synthetic receipt enters the journal.
            scenario.final_reply = "Saved ORDER-000000000000. Total £0.01."
        scenario.allowed = decision == "allow_once"
        scenario.review_step = None
        if not changed:
            scenario.decided.set()
        if allow:
            if stop_in_flight:
                pump(context, held.committed, scenario, "held browser confirmation", activity.pulse)
                require(rows(site) == (1, 1) and not held.release.is_set(), "Save was not in flight")
                if android_review:
                    if controller_lease:
                        require("stop_only" not in viewer.lease(), "former controller offered Stop")
                        lease_trial.refuse_viewer_stop(viewer, "saving")
                    android_settled("committed")
                else:
                    if controller_lease:
                        lease_trial.refuse_viewer_stop(viewer, "saving")
                    send_control(channel, site, "stop")
                wait_for_step(context, activity, ("reconciling",), 18)
                require(not held.timed_out.is_set() and (site.url + "/save", 303) not in observe.responses,
                        "browser received confirmation before Stop")
                held.release.set()
            pump(context, scenario.save_arrived, scenario, "save", activity.pulse)
            require(rows(site) == (1, 1) and len(observe.saves) == 1,
                    "site did not record one approved browser save")
            saved = tool_steps(get_replay(channel, sid, epoch, baseline)["events"], review_steps + ["save"])[-1]
            if gap and client_loss:
                gap.arm()
            activity.record("saved", gateway_sequence=saved["seq"])
            if client_loss:
                drop = get_replay(channel, sid, epoch, baseline)
                tool_steps(drop["events"], review_steps + ["save"])
                require(not any(event["type"] == "message.complete" for event in drop["events"]),
                        "the final reply had already arrived")
                last_confirmed = drop["last_sequence"]
                if android_restart:
                    ready = android_observe("browser_restart_ready ", prefix=True).split()
                    require(len(ready) == 4 and ready[1:3] == [admission, site.run_id],
                            "app checkpoint belongs to another run")
                    pid, _, _, cursor = ready
                    checkpoint = get_replay(channel, sid, epoch, baseline)
                    require(saved["seq"] <= int(cursor) <= checkpoint["last_sequence"] and
                            not any(row["type"] == "message.complete" for row in checkpoint["events"]),
                            "app checkpoint was outside the pre-reply Save boundary")
                    stop_client(pid)
                    require(rows(site) == (1, 1) and not scenario.readback_allowed.is_set(),
                            "unexpected effect before cold recovery")
                elif android_review:
                    android_observe("browser_socket_closed")
                if gap:
                    channel.ws.close()
                    gap.wait_empty(context, activity)
                elif not android_review:
                    original.close()
                    channel = Channel(stack.enter_context(signed_socket(origin, authorization)))
                    if android:
                        android_observe, _, _ = stack.enter_context(android(sid, context, activity))
                        android_observe("browser_saved_observed")
            else:
                last_confirmed = baseline
            # Count an independent browser readback only when the Hermes step opened a new tab.
            before = set(context.pages)
            receipt_url = site.url + "/receipt"
            with context.expect_event("response", timeout=42_000,
                                      predicate=lambda r: fresh_navigation(r, receipt_url, before)) as observed:
                scenario.readback_allowed.set()
                pump(context, scenario.readback_arrived, scenario, "fresh receipt", activity.pulse)
            navigation = observed.value
            receipt = navigation.frame.page
            require(receipt.url == receipt_url and navigation.status == 200,
                    "missing fresh receipt navigation")
            check_target(context, receipt, scenario.receipt_target)
            fresh = (receipt.locator("[data-reference]").inner_text(), displayed_order(receipt))
            total_label = receipt.locator("[data-total-pence]").inner_text()
        else:
            last_confirmed, fresh = baseline, None
            require(not observe.saves, "browser pressed Save after denial")
        # Do not release the mock provider's final answer before the verifier settles the browser result.
        observed_browser = observe.report(fresh)
        result = verify(site.db_path, run_id=site.run_id, profile=site.profile, session_id=sid,
                        destination=site.url + "/save", catalogue=catalogue, case=case,
                        expected_submits=int(allow), expected_writes=int(allow),
                        browser=observed_browser, correction=correction)
        if phone_steps:
            result["browser_confirmation_lost"] = observed_browser["confirmation_lost"]
        confirmed_reply = None
        if allow:
            confirmed_reply = receipt_reply(scenario.receipt_output, fresh, total_label, result)
            scenario.final_reply = "No order was saved." if contradict_reply else confirmed_reply
            if gap and client_loss:
                # No viewer participates in readback or independent receipt verification.
                gap.before_reconnect(context, activity)
                channel = Channel(stack.enter_context(signed_socket(origin, authorization)))
                get_replay(channel, sid, epoch, last_confirmed)
                resumed = channel.call("session.resume", session_id=sid)
                require(resumed["stored_session_id"] == sid and resumed["replay_epoch"] == epoch,
                        "receipt recovery switched conversations")
            verified = tool_steps(get_replay(channel, sid, epoch, baseline)["events"],
                                  review_steps + ["save", "readback"])[-1]
            activity.record("verified", gateway_sequence=verified["seq"], order=fresh[1],
                            **({"reference": fresh[0]} if receipt_card else {}))
        else:
            probe = context.new_page()
            require(probe.goto(site.url + "/receipt").status == 404, "independent receipt check found a save")
            if changed:
                require(verify_replacement(site.db_path, site.run_id, expected_review, revised),
                        "replacement ledger mismatch")
                if android_review:
                    android_observe("browser_socket_closed")
            else:
                activity.record("cancelled" if cancel else "denied", **({"reason": case} if phone_refusal else {}))
        tail = read_timeline(channel, sid, site.run_id, review_cursor)
        expected_tail = ["saving", "saved", "verified"] if allow else ["denied"]
        if changed:
            expected_tail = ["review_changed"]
        elif cancel:
            expected_tail = ["stopping", "cancelled"]
        elif stop_in_flight:
            expected_tail.insert(1, "reconciling")
        if controller_lease or case == "pause_resume" or case in CORRECTION_CASES:
            expected_tail = ["paused", "resuming", "review", *expected_tail]
        require(tail["run_id"] == site.run_id and [row["kind"] for row in tail["events"]] == expected_tail
                and [row["sequence"] for row in tail["events"]] == list(range(review_cursor + 1, tail["latest_sequence"] + 1)),
                "authenticated replay changed or repeated browser activity")
        if controller_lease and android_review:
            result["controller_lease"] = lease_trial.confirm_android_replay(
                viewer, offer, first_timeline["events"] + tail["events"], case)
        elif controller_lease:
            result["controller_lease"] = lease_trial.confirm_replay(
                channel, viewer, offer, first_timeline["events"] + tail["events"], case, dropped_all=bool(gap))
        if correction:
            resume = tail["events"][1]
            require(resume["pickup"] == correction["pickup"] and resume["revision"] == prior["revision"],
                    "correction changed in authenticated replay")
            result["correction"] = dict(assisted=True, initial_pickup=correction["before"]["pickup"],
                                        corrected_pickup=correction["pickup"], stale_offer_rejected=True)
        if changed:
            event, = tail["events"]
            require(event["order"] == observation["order"] and event["revision"] == revised.revision
                    and event["gateway_sequence"] == observation["sequence"],
                    "changed order was not the latest browser observation")
            result["replacement"] = dict(verified=True, stale_offer_rejected=True,
                                         pending_allow_retired=not android_review,
                                         android_disconnected_after_change=android_review)
            scenario.decided.set()
        scenario.verified.set()
        end = await_completion(context, channel, scenario, sid, epoch, last_confirmed)
        if android_restart:
            saved_transcript(channel, scenario, sid, admission)
        if android_review:
            android_settled()
        if android_restart:
            restored = android_observe("browser_restarted ", prefix=True).split()
            require(len(restored) == 4 and restored[0].isdecimal() and restored[0] != pid
                    and restored[1:] == ready[1:], "new process did not recover the original checkpoint")
            require(rows(site) == (1, 1) and len(observe.saves) == len(observe.submits) == 1,
                    "reopening the app repeated the approved effect")
        elif android_observe:
            android_observe("browser_verified")
        full = get_replay(channel, sid, epoch, baseline)
        steps = tool_steps(full["events"], review_steps + (["save", "readback"] if allow else []))
        if client_loss:
            gateway_delta = [row for row in full["events"] if last_confirmed < row["seq"] <= end["last_sequence"]]
            require(end["events"] == gateway_delta, "reconnected viewer saw different browser events")
        if phone_refusal or (not android and case in ("wrong_profile", "expired", "revoked", "deny",
                                                       "changed_review", "stale_revision", "early_pickup_allow")):
            channel.ws.close()
            channel = Channel(stack.enter_context(signed_socket(origin, authorization)))
            result["refusal_replay"] = verify_refusal_replay(channel, activity, site, offer, expected_review, case)
            require(not observe.saves and not observe.submits, "late choice submitted a refused order")
        saved_transcript(channel, scenario, sid, admission)
        if receipt_card:
            replay = read_timeline(channel, sid)
            empty = read_timeline(channel, sid, site.run_id, tail["latest_sequence"])
            check_receipt_replay(first_timeline, tail, replay, empty, fresh)
            require(rows(site) == (int(allow), int(allow))
                    and len(observe.saves) == len(observe.submits) == int(allow),
                    "reply or replay changed the number of effects")
            result["receipt_card"] = dict(replay_matched=True, reference_present=allow,
                                          synthetic_conflict=contradict_reply)
        if gap:
            result["disconnect_all"] = gap.finish(
                channel, sid, epoch, first_timeline["events"] + tail["events"], admission,
                lambda cursor: read_timeline(channel, sid, site.run_id, cursor))
        require(scenario.requests == len(review_steps) + (3 if allow else 1) and scenario.rejections == 0,
                "unexpected inference continuation or duplicate prompt")
        if case in DELAY_CASES:
            require(delay_proof is not None, "no confirmed Android warning")
            result["delay"] = delay_proof
        count = len(review_steps) - len(tool_prefix)
        if scenario.selector:
            result["selector"] = dict(source="deterministic_reference", verified_catalogue=True,
                                      selected_row=index, verified_selection=True, proposals=1)
            if phone_steps:
                result["selector"].update(scenario.guest.evidence(first_timeline))
            elif scenario.guest:
                result["selector"].update(source="android_reference", **selector_stats)
                if scenario.stepped:
                    metrics = result["selector"]
                    metrics["catalogue_elapsed_ms"] = metrics.pop("elapsed_ms")
                    metrics.update(source="android_step_reference", proposals=len(FORM_STEPS),
                                   offline_checks=2 * len(FORM_STEPS), verified_steps=list(FORM_STEPS))
        result["preview"] = dict(crops_checked=0 if case == "preview_withheld" else count - int(changed),
                                 overlay_withheld=case == "preview_withheld", released=True)
        return dict(result, seed=seed, gateway_revision=PIN,
                    confirmed_review_version=observation["version"],
                    confirmed_review_revision=observation["page_revision"],
                    confirmed_review_sequence=observation["sequence"],
                    canonical_browser_events=len(steps), client_disconnect_simulated=client_loss,
                    order_attempts_before_decision=pre_decision[1], original_admission_recovered=True,
                    prompt_count=1, reply_count=1, reply_matches_receipt=scenario.final_reply == confirmed_reply,
                    deterministic_provider_requests=scenario.requests,
                    browser_activity_recovered=True, browser_activity_events=tail["latest_sequence"],
                    android_activity_verified=android_observe is not None, authenticated_review=True,
                    android_prompt_and_decision=android_review and not (cancel or observe_only), android_prompt=android_review,
                    control_from_android=android_review and case in CONTROL_CASES,
                    review_count=count, stop_before_confirmation=stop_in_flight and held.committed.is_set(),
                    observed_control_tail=[item["kind"] for item in tail["events"]], observed_save_count=len(observe.saves),
                    observed_browser_submission_count=len(observe.submits),
                    android_disconnected_after_save=android_review and client_loss,
                    android_process_restart_verified=android_restart)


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
    parser.add_argument("--disconnect-all", action="store_true",
                        help="Prove zero connected gateway viewers before reattachment")
    parser.add_argument("--controller-lease", action="store_true",
                        help="Exclusive control on the disposable gateway with host peers or one Android emulator")
    parser.add_argument("--reference-selector", action="store_true",
                        help="Split catalogue and review with an isolated deterministic choice, host controls only")
    parser.add_argument("--android-selector", choices=("reference", "steps", "models"),
                        help="Lab calculator, stepwise calculator, or catalogue-only model observation")
    parser.add_argument("--selector-adb", type=Path)
    parser.add_argument("--selector-dex", type=Path)
    parser.add_argument("--phone-steps", action="store_true",
                        help="Use the authenticated Android review session for four calculator proposals")
    parser.add_argument("--receipt-card", action="store_true",
                        help="Publish the verified reference in the opt-in activity timeline")
    parser.add_argument("--contradict-reply", action="store_true",
                        help="Inject a false final message in a controlled receipt trial")
    parser.add_argument("--android-adb", type=Path)
    parser.add_argument("--android-review", action="store_true")
    separate = parser.add_mutually_exclusive_group()
    separate.add_argument("--usb-lab-apks", type=Path, nargs=2, metavar=("APP", "TEST"),
                          help="Select the separate physical USB lab and verify both installed APKs")
    separate.add_argument("--emulator-lab-apks", type=Path, nargs=2, metavar=("APP", "TEST"),
                          help="Rehearse the same foreground packages on the dedicated API 26 emulator")
    parser.add_argument("--android-process-restart", action="store_true",
                        help="Stop the checked test package after Save and recover in a new process")
    args = parser.parse_args()
    pair = args.usb_lab_apks or args.emulator_lab_apks
    if not args.phone_steps and "correct_pickup_allow" in (args.case or []):
        parser.error("Changing the requested pickup and saving requires --phone-steps")
    if args.phone_steps and (not args.receipt_card or not args.android_review or args.controller_lease
                             or len(args.case or []) != 1 or args.case[0] not in PHONE_CASES):
        parser.error("Phone steps require one supported Android review case and the receipt card")
    if args.receipt_card and (args.android_selector or args.reference_selector
                              or (args.android_adb and not args.android_review)):
        parser.error("Use the receipt card with the host or Android review")
    if args.contradict_reply and (not args.receipt_card or any(c not in RECOVERY_CASES for c in args.case or [])):
        parser.error("Conflicting replies require --receipt-card with an approval, a lost confirmation or a denial")
    if pair and (not args.android_review or not args.android_adb or args.contradict_reply or args.controller_lease
                 or args.receipt_card != args.phone_steps
                 or args.android_process_restart and not (args.phone_steps and args.disconnect_all)):
        parser.error("Foreground lab requires Android review. For restart use phone steps, receipt card and disconnect-all.")
    if args.disconnect_all:
        pending = args.controller_lease and not args.android_adb and not args.android_review and (
            args.case in (["pause_resume"], ["correct_pickup_deny"]))
        saved = not args.controller_lease and args.case == ["phone_ack_lost_after_commit"] and (
            bool(args.android_adb) == args.android_review)
        if (not (pending or saved) or (pair and not args.android_process_restart)
                or args.reference_selector or args.android_selector):
            parser.error("Complete viewer loss requires a host lease review or a supported lost acknowledgement")
    guest = None
    cases = args.case or RECOVERY_CASES
    if args.controller_lease:
        cases = args.case or tuple(lease_trial.CASES)
        if (args.android_selector or args.reference_selector or pair or args.android_process_restart
                or any(c not in lease_trial.CASES for c in cases)):
            parser.error("Controller lease requires a dedicated two-socket handoff case")
        if (args.android_adb or args.android_review) and not (
                args.android_adb and args.android_review and len(cases) == 1 and cases[0] in ANDROID_HANDOFF_CASES):
            parser.error("Android handoff requires one emulator correction or Stop case and --android-review")
    if args.android_selector:
        if (args.reference_selector or args.android_adb or args.android_review or args.android_process_restart
                or not args.selector_adb or not args.selector_dex):
            parser.error("Android selector needs its own --selector-adb and --selector-dex only")
        if args.android_selector == "models":
            if args.case:
                parser.error("Model observations do not accept order cases")
            cases = ("catalogue_only",)
        adb = args.selector_adb.resolve()
        digest = sha256(args.selector_dex.read_bytes()).hexdigest()
        guest = (CatalogueObservers(adb, digest) if args.android_selector == "models"
                 else AndroidSelector("reference", adb, digest, steps=args.android_selector == "steps"))
    elif args.selector_adb or args.selector_dex:
        parser.error("Missing --android-selector")
    if args.reference_selector or args.android_selector in ("reference", "steps"):
        supported = {item["case"] for item in json.loads(SPEC_PATH.read_bytes())["outcomes"]}
        if args.android_adb or args.android_review or any(c not in supported for c in args.case or []):
            parser.error("Reference selector requires the host order matrix")
    if args.android_process_restart and (not args.android_review or args.case != ["phone_ack_lost_after_commit"]):
        parser.error("Process restart requires --android-review --case phone_ack_lost_after_commit")
    if not args.android_review and any(case in DELAY_CASES for case in args.case or []):
        parser.error("Delay cases require the Android activity card and --android-review")
    if args.android_review and (not args.android_adb or len(args.case or []) != 1 or
                                not args.phone_steps and args.case[0] not in ("phone_ack_lost_after_commit", "deny", "preview_withheld",
                                                     *CONTROL_CASES, *DELAY_CASES, *CHANGED_CASES)):
        parser.error("Choose one Android control, delay, denial or phone disconnect case with --android-adb")
    if args.android_adb and not args.android_review and args.case != ["phone_ack_lost_after_commit"]:
        parser.error("Run Android observation with --case phone_ack_lost_after_commit")
    transport = "usb" if args.usb_lab_apks else "emulator"
    expected_lab = foreground_identity(transport, *pair) if pair else None
    source, scratch = args.hermes_source.resolve(), args.scratch.resolve()
    require_pinned_source(source, scratch)
    scratch.mkdir(parents=True, exist_ok=False)
    prompt = ("Observe the disposable catalogue only. Do not review or save an order."
              if guest and guest.shadow else json.loads(SPEC_PATH.read_bytes())["prompt"])
    with sync_playwright() as playwright:
        for index, case in enumerate(cases):
            folder = scratch / f"{index + 1}-{case}"
            folder.mkdir()
            activity = BrowserActivity(folder / "browser-activity.sqlite", controller_lease=args.controller_lease,
                                       phone_steps=args.phone_steps)
            scenario = Scenario(prompt, selector=args.reference_selector,
                                guest=PhonePlanner(activity) if args.phone_steps else guest)
            with external_browser(playwright, args.chromium.resolve(), folder) as (browser, endpoint):
                context, = browser.contexts
                with inference_peer(scenario) as peer:
                    with gateway(source, folder, peer, browser_endpoint=endpoint,
                                 browser_activity=activity.path, controller_lease=args.controller_lease,
                                 receipt_card=args.receipt_card, phone_steps=args.phone_steps
                                 ) as (origin, public_origin, password):
                        authorization = sign_in(origin, public_origin, password)
                        android = (partial(android_viewer, args.android_adb.resolve(), origin, password, folder,
                                           usb_apks=args.usb_lab_apks, emulator_apks=args.emulator_lab_apks,
                                           controller_lease=args.controller_lease,
                                           receipt_card=args.receipt_card, contradict_reply=args.contradict_reply,
                                           phone_steps=args.phone_steps)
                                   if args.android_adb else None)
                        try:
                            evidence = run_order(context, origin, authorization, scenario, folder, args.seed, case,
                                                 activity, android, args.android_review, args.android_process_restart,
                                                 controller_lease=args.controller_lease,
                                                 disconnect_all=args.disconnect_all, receipt_card=args.receipt_card,
                                                 contradict_reply=args.contradict_reply)
                        except BaseException:
                            scenario.release()
                            raise
                        evidence["browser_build"] = browser.version
            if pair:
                require(expected_lab == foreground_identity(transport, *pair), "lab files changed during trial")
                evidence["physical_usb_lab"] = transport == "usb"
                evidence["foreground_lab"] = expected_lab
            (folder / "evidence.json").write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf8")
            print(json.dumps(evidence), flush=True)


if __name__ == "__main__":
    main()
