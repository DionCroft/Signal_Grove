"""Verify a pinned Hermes gateway over real HTTP and WebSockets using synthetic data."""
import argparse
from base64 import urlsafe_b64encode
from contextlib import contextmanager
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
from secrets import token_hex, token_urlsafe
import signal
from shutil import copytree
import socket
import subprocess
import sys
from threading import Event, Thread
from time import monotonic, sleep
from urllib.parse import parse_qs, urlsplit

import httpx
from websockets.sync.client import connect

PIN = "77f21ebb8e2760abbf0bde8f6ecbba5499aa883a"
PROFILE = "default"
PROMPT = "Signal Grove browser lab continuity probe"
PARTIAL = "Synthetic progress before reconnect."
FINAL = PARTIAL + " Synthetic result after reconnect."
MODEL = "signal-grove-loopback-fixture"


def require(condition, description):
    if not condition:
        raise AssertionError(description)


class Provider(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        if self.path != "/v1/models":
            self.send_error(404)
            return
        body = json.dumps({"object": "list", "data": [{"id": MODEL, "object": "model"}]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        if self.path != "/v1/chat/completions":
            self.send_error(404)
            return
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if (body.get("model") != MODEL or body.get("stream") is not True
                or not any(m.get("content") == PROMPT and m.get("role") == "user"
                           for m in body["messages"])):
            self.server.unexpected += 1
            self.send_error(400)
            return
        self.server.accepted += 1
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        self._delta({"role": "assistant", "content": PARTIAL})
        if not self.server.finish.wait(75):
            return
        self._delta({"content": FINAL[len(PARTIAL):]})
        self._delta({}, "stop")
        self.wfile.write(b"data: [DONE]\n\n")

    def _delta(self, delta, finish_reason=None):
        chunk = {"id": "chatcmpl-fixture", "created": 1, "model": MODEL,
                 "object": "chat.completion.chunk", "choices": [
                     {"index": 0, "delta": delta, "finish_reason": finish_reason}
                 ]}
        self.wfile.write(("data: " + json.dumps(chunk) + "\n\n").encode())
        self.wfile.flush()


@contextmanager
def provider():
    server = ThreadingHTTPServer(("127.0.0.1", 0), Provider)
    server.accepted = 0
    server.unexpected = 0
    server.finish = Event()
    thread = Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield server
    finally:
        server.finish.set()
        server.shutdown()
        server.server_close()
        thread.join()


def gateway_environment(scratch, home, url, password):
    env = {key: os.environ[key] for key in
           ("PATH", "SystemRoot", "SystemDrive", "WINDIR", "COMSPEC", "PATHEXT", "OS", "LANG")
           if key in os.environ}
    user = scratch / "user"
    user.mkdir()
    return dict(env, HOME=str(user), USERPROFILE=str(user), APPDATA=str(user),
                LOCALAPPDATA=str(user), XDG_CONFIG_HOME=str(user), XDG_CACHE_HOME=str(user),
                TMPDIR=str(scratch), TEMP=str(scratch), TMP=str(scratch), HERMES_HOME=str(home),
                PYTHONDONTWRITEBYTECODE="1", PYTHONUTF8="1", PYTHONUNBUFFERED="1",
                OPENAI_API_KEY="loopback-model-fixture", OPENAI_BASE_URL=url,
                HERMES_DASHBOARD_BASIC_AUTH_PASSWORD=password,
                HERMES_DASHBOARD_BASIC_AUTH_SECRET=token_urlsafe(40))


@contextmanager
def gateway(source, scratch, peer, *, browser_endpoint=None, browser_activity=None, controller_lease=False,
            receipt_card=False, phone_steps=False):
    home = scratch / "hermes-home"
    home.mkdir()
    password = token_urlsafe(24)
    with socket.socket() as reserve:
        reserve.bind(("127.0.0.1", 0))
        port = reserve.getsockname()[1]
    origin = f"http://127.0.0.1:{port}"
    model_url = f"http://127.0.0.1:{peer.server_port}/v1"
    public_origin = f"http://hermes-webapp.test:{port}"
    config = {
        "gateway": {"multiplex_profiles": False},
        "webapp": {"enabled": True, "host": "127.0.0.1", "port": port, "public_url": public_origin},
        "dashboard": {"basic_auth": {"username": "owner"}},
        "model": {"provider": "custom", "default": MODEL, "base_url": model_url},
        "auxiliary": {"title_generation": {"enabled": False}},
        "terminal": {"cwd": str(scratch)},
        "display": {"busy_input_mode": "queue"},
        "security": {"allow_lazy_installs": False},
    }
    env = gateway_environment(scratch, home, model_url, password)
    if browser_endpoint is not None:
        require(re.fullmatch(r"http://127\.0\.0\.1:[0-9]+", browser_endpoint),
                "lab browser endpoint must use loopback")
        config.update(browser={"cloud_provider": "local", "allow_private_urls": True},
                      approvals={"mode": "off"}, platform_toolsets={"cli": ["browser", "terminal"]})
        env.update(BU_CDP_URL=browser_endpoint, BH_UPDATE_CHECK="0", ANONYMIZED_TELEMETRY="false")
    if browser_activity is not None:
        require(browser_endpoint is not None and browser_activity == scratch / "browser-activity.sqlite",
                "browser activity requires the isolated fixture directory")
        name = "signal-grove-browser-lab"
        copytree(Path(__file__).with_name("plugin"), home / "plugins" / name)
        config["plugins"] = {"enabled": [name]}
        env["SIGNAL_GROVE_BROWSER_LAB_DB"] = str(browser_activity)
        if receipt_card:
            env["SIGNAL_GROVE_BROWSER_LAB_RECEIPT"] = "1"
        if phone_steps:
            require(receipt_card and not controller_lease, "phone planner needs its own receipt trial")
            env["SIGNAL_GROVE_BROWSER_LAB_PHONE_STEPS"] = "1"
    (home / "config.yaml").write_text(json.dumps(config), encoding="utf-8")
    options = dict(creationflags=subprocess.CREATE_NEW_PROCESS_GROUP) if os.name == "nt" else dict(start_new_session=True)
    with (scratch / "gateway.log").open("wb") as log:
        command = [sys.executable, "-B", "-m", "gateway.run"]
        if controller_lease:
            require(browser_activity is not None, "exclusive control requires the isolated browser lab")
            env["SIGNAL_GROVE_BROWSER_LAB_LEASE"] = "1"
            adapter = str(Path(__file__).resolve().with_name("lease_bootstrap.py"))
            command = [sys.executable, "-B", "-c", "import runpy, sys; "
                       "runpy.run_path(sys.argv.pop(1), run_name='__main__')", adapter]
        with subprocess.Popen(command, cwd=source, env=env,
                              stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT, **options) as process:
            try:
                with httpx.Client(base_url=origin, trust_env=False, timeout=1.5) as transport:
                    deadline = monotonic() + 100
                    while monotonic() < deadline and process.poll() is None:
                        try:
                            status = transport.get("/api/auth/me").status_code
                            if status == 401:
                                break
                        except httpx.TransportError:
                            pass
                        sleep(.15)
                    else:
                        raise RuntimeError("The gated Webapp never became ready. Inspect gateway.log.")
                yield origin, public_origin, password
            finally:
                if process.poll() is None:
                    process.send_signal(signal.CTRL_BREAK_EVENT if os.name == "nt" else signal.SIGINT)
                    try:
                        process.wait(timeout=16)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=5)


def b64(value):
    return urlsafe_b64encode(value).rstrip(b"=").decode("ascii")


class BrowserCallback(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        received = urlsplit(self.path)
        if received.path == "/callback":
            self.server.reply = parse_qs(received.query)
            self.send_response(200)
        else:
            self.send_response(404)
        self.end_headers()


def sign_in(origin, public_origin, password):
    # Match the native app's authorization, password page and loopback exchange.
    with ThreadingHTTPServer(("127.0.0.1", 0), BrowserCallback) as receiver:
        receiver.timeout = 4
        redirect_uri = f"http://127.0.0.1:{receiver.server_port}/callback"
        verifier, state = token_urlsafe(48), token_urlsafe(24)
        params = {"provider": "basic", "code_challenge": b64(sha256(verifier.encode()).digest()),
                  "code_challenge_method": "S256", "redirect_uri": redirect_uri, "state": state}
        with httpx.Client(base_url=origin, trust_env=False, follow_redirects=False) as browser:
            start = browser.get("/auth/native/authorize", params=params)
            require(start.status_code == 302, f"native authorize returned {start.status_code}")
            landing = start.headers["Location"]
            target = urlsplit(landing)
            if target.netloc:
                require(landing.startswith(public_origin + "/auth/native/authorize"),
                        "unexpected cross-origin authorization")
                # Loopback transport for the fixture's reserved .test hostname.
                # The browser stores cookies under the host on both login legs.
                browser.headers["Host"] = urlsplit(public_origin).netloc
                start = browser.get(landing.removeprefix(public_origin))
                require(start.status_code == 302, "canonical authorization did not redirect")
                landing = start.headers["Location"]
            require(landing == "/login", "expected the local password page")
            require(browser.get(landing).status_code == 200, "no password page")
            signed_in = browser.post("/auth/password-login", json={
                "provider": "basic", "username": "owner", "password": password,
            })
            require(signed_in.status_code == 200, f"password sign-in returned {signed_in.status_code}")
            callback = signed_in.json()["next"]
            require(callback.startswith(redirect_uri + "?"), "unexpected browser return")
            waiter = Thread(target=receiver.handle_request)
            waiter.start()
            with httpx.Client(trust_env=False) as callback_client:
                require(callback_client.get(callback).status_code == 200, "no loopback return")
            waiter.join(timeout=5)
            code, = receiver.reply["code"]
            require(receiver.reply.get("state") == [state], "native state changed")

    with httpx.Client(base_url=origin, trust_env=False) as native:
        exchange = {"code": code, "code_verifier": verifier, "redirect_uri": redirect_uri}
        minted = native.post("/auth/native/token", json=exchange)
        require(minted.status_code == 200, f"native exchange returned {minted.status_code}")
        tokens = minted.json()
        require(native.post("/auth/native/token", json=exchange).status_code == 400,
                "one-time code accepted twice")
        require(native.get("/api/auth/me").status_code == 401, "anonymous identity was available")
        authorization = {"Authorization": "Bearer " + tokens["access_token"]}
        identity = native.get("/api/auth/me", headers=authorization)
        require(identity.status_code == 200, f"identity returned {identity.status_code}")
        require(identity.json().get("provider") == "basic", "wrong native provider")
    return authorization


def socket_ticket(origin, authorization):
    with httpx.Client(base_url=origin, trust_env=False, headers=authorization) as native:
        ticket = native.post("/api/webapp/socket-ticket", params={"socket": "gateway", "profile": PROFILE},
                             json={})
        require(ticket.status_code == 200, f"socket ticket returned {ticket.status_code}")
        return ticket.json()["ticket"]


@contextmanager
def signed_socket(origin, authorization):
    ticket = socket_ticket(origin, authorization)
    uri = origin.replace("http:", "ws:", 1) + "/api/ws"
    with connect(uri, subprotocols=["hermes-gateway-v1", f"hermes-gateway-ticket.{ticket}"],
                 proxy=None, open_timeout=12, close_timeout=2) as ws:
        require(ws.subprotocol == "hermes-gateway-v1", "incorrect negotiated protocol")
        yield ws


class Channel:
    def __init__(self, ws):
        self.ws = ws
        self.count = 0
        self.notifications = []

    def call(self, method, **params):
        self.count += 1
        key = str(self.count)
        self.ws.send(json.dumps({"jsonrpc": "2.0", "id": key, "method": method, "params": params}))
        deadline = monotonic() + 30
        while monotonic() < deadline:
            frame = json.loads(self.ws.recv(timeout=max(.1, deadline - monotonic())))
            if frame.get("id") == key:
                require("result" in frame, f"{method} refused: {frame.get('error', {}).get('message')}")
                return frame["result"]
            self.notifications.append(frame)
        raise TimeoutError(method)

    def read_until(self, predicate):
        deadline = monotonic() + 35
        while monotonic() < deadline:
            frame = json.loads(self.ws.recv(timeout=max(.1, deadline - monotonic())))
            if predicate(frame):
                return frame
        raise TimeoutError("no matching live event")


def prove(origin, authorization, peer):
    with signed_socket(origin, authorization) as first:
        channel = Channel(first)
        runtime = channel.call("runtime.describe")
        capabilities = runtime.get("capabilities", [])
        require({"durable-admission-v1", "event-replay-v1"}.issubset(capabilities),
                "runtime did not negotiate the expected capabilities")
        created = channel.call("session.create", request_id="browser-lab-session", source="cli")
        sid = created["session_id"]
        start = channel.call("session.resume", session_id=sid)
        require(start["stored_session_id"] == sid, "wrong initial session")
        queued = channel.call("prompt.submit", session_id=sid, input_id="browser-lab-once", text=PROMPT)
        require(queued["status"] in ("queued", "started"), "prompt was not admitted")
        admission = queued["admission_id"]
        delta = channel.read_until(lambda frame: PARTIAL in json.dumps(frame))
        cursor = channel.call("session.events.since", session_id=sid, replay_epoch=start["replay_epoch"],
                              last_sequence=start["last_sequence"])
        require(not cursor.get("snapshot_required"), "live cursor required a new snapshot")
        visible = [item for item in cursor["events"] if item.get("type") == "message.delta"
                   and PARTIAL in json.dumps(item)]
        require(len(visible) == 1, "expected one partial event")
        require(visible[0]["seq"] > start["last_sequence"], "invalid event sequence")
        require(delta and peer.accepted == 1, "wrong provider admission")
        last_seen = cursor["last_sequence"]

    peer.finish.set()
    with signed_socket(origin, authorization) as second:
        channel = Channel(second)
        until = monotonic() + 28
        args = dict(session_id=sid, replay_epoch=start["replay_epoch"], last_sequence=last_seen)
        while monotonic() < until:
            replay = channel.call("session.events.since", **args)
            require(not replay["snapshot_required"], "resume unexpectedly required a new snapshot")
            complete = [event for event in replay["events"] if event["type"] == "message.complete"]
            if complete:
                break
            sleep(.1)
        else:
            raise AssertionError("no completion after reconnect")
        require(len(complete) == 1 and complete[0]["payload"]["text"] == FINAL,
                "wrong terminal event or reply")
        seqs = [event["seq"] for event in replay["events"]]
        require(all(i > last_seen for i in seqs) and seqs == sorted(set(seqs)), "overlap or unordered events")
        resumed = channel.call("session.resume", session_id=sid)
        require(resumed["stored_session_id"] == sid, "wrong resumed session")
        require(resumed["replay_epoch"] == start["replay_epoch"], "epoch changed")
        rows = resumed["messages"]
        for role, expected in (("user", PROMPT), ("assistant", FINAL)):
            require(sum(row.get("role") == role and row.get("content") == expected for row in rows) == 1,
                    f"missing or duplicate {role} row")
        receipt = channel.call("prompt.receipt", session_id=sid, admission_id=admission, include_result=True)
        require(receipt.get("admission_id") == admission, "wrong prompt receipt")
    require(peer.accepted == 1 and peer.unexpected == 0, "unexpected provider calls")
    return {
        "upstream_revision": PIN, "native_password_pkce": True, "code_reuse_rejected": True,
        "anonymous_identity_denied": True, "selected_profile": PROFILE,
        "canonical_event_replay_advertised": True,
        "exact_reconnect_advertised": "session-reconnect-exact-v1" in capabilities,
        "negotiated_protocol": "hermes-gateway-v1", "provider_admissions": peer.accepted,
        "original_session_retained": True, "ordered_replay_after_disconnect": True,
        "stored_prompt_count": 1, "stored_reply_count": 1, "receipt_matches": True,
        "tail_event_count": len(seqs),
    }


def prove_android(origin, authorization, password, peer, adb, serial, scratch):
    require(serial == "emulator-5590", "use the dedicated disposable emulator")
    base = [str(adb.resolve()), "-P", "5038", "-s", serial]
    def device(*args, **kwargs):
        return subprocess.run([*base, *args], capture_output=True, text=True,
                              timeout=12, **kwargs)
    require(device("get-state", check=True).stdout.strip() == "device", "emulator unavailable")
    require(device("shell", "getprop", "ro.kernel.qemu", check=True).stdout.strip() == "1",
            "USB device is not an emulator")
    with signed_socket(origin, authorization) as ws:
        sid = Channel(ws).call("session.create", request_id="browser-android-lab", source="cli")["session_id"]
    port = urlsplit(origin).port
    require(port is not None, "lab port missing")
    mapping = f"tcp:{port}"
    device("reverse", mapping, mapping, check=True)
    nonce = token_hex(12)
    package = "org.hermesmobile.app.debug"
    rel = f"files/gateway-lab-{nonce}"
    method = "org.hermesmobile.app.BrowserGatewayWireTest"
    command = [*base, "shell", "am", "instrument", "-w", "-e", "class", method,
               "-e", "labBase", origin + "/", "-e", "labSession", sid,
               "-e", "labNonce", nonce, "-e", "labPassword", password,
               package + ".test/androidx.test.runner.AndroidJUnitRunner"]
    report_path = scratch / "android-instrumentation.log"
    try:
        with report_path.open("wb") as log, subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT) as job:
            try:
                deadline = monotonic() + 110
                while monotonic() < deadline and job.poll() is None:
                    phase = device("shell", "run-as", package, "cat", rel).stdout.strip()
                    if phase.startswith("socket_closed "):
                        admission = phase.removeprefix("socket_closed ")
                        require(8 <= len(admission) <= 256 and all(c.isalnum() or c in "_-" for c in admission),
                                "unexpected admission identifier")
                        require(peer.accepted == 1, "Android did not open exactly one model stream")
                        break
                    sleep(.1)
                else:
                    raise AssertionError("Android did not reach the reconnect point. Inspect the test log.")
                peer.finish.set()
                # Hold review until the run settles so the fixture never races the
                # app's normal protection against opening a changed review.
                with signed_socket(origin, authorization) as observer:
                    channel = Channel(observer)
                    until = monotonic() + 24
                    while monotonic() < until:
                        receipt = channel.call("prompt.receipt", session_id=sid, admission_id=admission,
                                               include_result=True)
                        if receipt.get("status") == "terminal":
                            require(receipt.get("result", {}).get("final_response") == FINAL, "wrong saved reply")
                            break
                        sleep(.1)
                    else:
                        raise AssertionError("gateway did not settle the original prompt")
                device("shell", "run-as", package, "touch", rel + "-settled", check=True)
                require(job.wait(timeout=80) == 0, "Android instrumentation command failed")
                require(device("shell", "run-as", package, "cat", rel).stdout.strip() == "verified",
                        "Android did not verify the receipt. Inspect the test log.")
                detail = report_path.read_text(encoding="utf-8", errors="replace")
                require("OK (1 test)" in detail and "FAILURES" not in detail, "instrumentation did not pass")
            finally:
                if job.poll() is None:
                    job.terminate()
                    job.wait(timeout=6)
    finally:
        peer.finish.set()
        device("reverse", "--remove", mapping, check=True)
    require(peer.accepted == 1 and peer.unexpected == 0, "Android caused another admission")
    with signed_socket(origin, authorization) as ws:
        messages = Channel(ws).call("session.resume", session_id=sid)["messages"]
        for role, expected in (("user", PROMPT), ("assistant", FINAL)):
            require(sum(row.get("role") == role and row.get("content") == expected for row in messages) == 1,
                    f"Android run persisted an unexpected number of {role} rows")
    return {
        "upstream_revision": PIN, "android_client": True,
        "android_api": int(device("shell", "getprop", "ro.build.version.sdk", check=True).stdout.strip()),
        "provider_admissions": peer.accepted, "stored_prompt_count": 1, "stored_reply_count": 1,
        "native_password_pkce": True, "checkpoint_reopened": True, "receipt_matches": True,
    }


def require_pinned_source(source, scratch):
    if os.name == "nt" and any(item.drive.upper() != "E:" for item in (source, scratch)):
        raise ValueError("Windows source and scratch must use E:")
    revision = subprocess.check_output(["git", "-C", str(source), "rev-parse", "HEAD"], text=True).strip()
    require(revision == PIN, "unexpected Hermes source")
    require(not subprocess.check_output(["git", "-C", str(source), "status", "--porcelain"], text=True).strip(),
            "Hermes source is dirty")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hermes-source", required=True, type=Path)
    parser.add_argument("--scratch", required=True, type=Path)
    parser.add_argument("--android-adb", type=Path)
    parser.add_argument("--android-serial", default="emulator-5590")
    args = parser.parse_args()
    source, scratch = args.hermes_source.resolve(), args.scratch.resolve()
    require_pinned_source(source, scratch)
    scratch.mkdir(parents=True, exist_ok=False)
    with provider() as peer:
        with gateway(source, scratch, peer) as (origin, public_origin, password):
            authorization = sign_in(origin, public_origin, password)
            report = (prove_android(origin, authorization, password, peer, args.android_adb,
                                    args.android_serial, scratch) if args.android_adb
                      else prove(origin, authorization, peer))
    print(json.dumps(report, indent=2))
    (scratch / "evidence.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf8")


if __name__ == "__main__":
    main()
