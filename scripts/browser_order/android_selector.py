"""Offline API 26 selectors. Only the deterministic reference can propose form steps."""
from dataclasses import dataclass
from hashlib import sha256
from pathlib import Path
import re
import subprocess
from time import monotonic

from planner_action import strict_object
from planner_constrained import action, question
from planner_selection import grade, resolve
from planner_suite import compact


DEX = "/data/local/tmp/grove-selection/controller.dex"
FORM_DEX = "/data/local/tmp/grove-selection/steps.dex"
MODELS = ("qwen", "lfm3")


def decode(probe, mode, payload):
    if type(payload) is not bytes or len(payload) > 8192:
        raise ValueError("unexpected Android reply")
    row = strict_object(payload.decode("utf8"), 8192)
    if row.get("id") != probe.revision or row.get("mode") != mode:
        raise ValueError("wrong Android observation")
    if mode == "reference":
        index = row.get("index")
        if (row.keys() != {"mode", "id", "index"} or type(index) is not int
                or not 0 <= index < len(probe.controls)):
            raise ValueError("invalid reference position")
        return compact(dict(op="choose", revision=probe.revision, element=list(probe.controls)[index])), {}
    if (mode not in MODELS or row.keys() != {"mode", "id", "status", "output", "input_tokens",
                                             "output_tokens", "latency_ms"} or row["status"] != "ok"
            or type(row["output"]) is not str):
        raise ValueError("invalid model observation")
    stats = {}
    for key, low, high in (("input_tokens", 1, 1024), ("output_tokens", 1, 128), ("latency_ms", 0, 180000)):
        value = row[key]
        if type(value) is not int or not low <= value <= high:
            raise ValueError("invalid model measurements")
        stats[key] = value
    return action(probe, row["output"]), stats


def packet(probe):
    prompt = question(probe)["prompt"]
    digest = sha256(prompt.encode("ascii")).hexdigest()
    return (digest + "\n" + prompt.splitlines()[-1] + "\n").encode("ascii")


def check_routes(routes):
    # Android also reports unreachable defaults and local host routes for down links.
    if not any(" dev lo " in line for line in routes.splitlines()):
        raise ValueError("no loopback route evidence")
    for line in routes.splitlines():
        if line.startswith(("local ", "unreachable ", "broadcast ")):
            continue
        if " dev lo " not in line or line.startswith("default "):
            raise ValueError("unexpected emulator route")


@dataclass(frozen=True)
class AndroidSelector:
    mode: str
    adb: Path
    dex_sha256: str
    steps: bool = False

    def __post_init__(self):
        if type(self.steps) is not bool or (self.steps and self.mode != "reference"):
            raise ValueError("form requires the deterministic selector")
        if self.mode not in ("reference", *MODELS) or not re.fullmatch("[a-f0-9]{64}", self.dex_sha256):
            raise ValueError("unexpected lab configuration")

    @property
    def shadow(self):
        return self.mode in MODELS

    def _launch(self, data, *, form=False):
        if form and (not self.steps or self.shadow):
            raise ValueError("form proposals disabled")
        dex = FORM_DEX if self.steps else DEX
        start = monotonic()
        deadline = start + (240 if self.shadow else 30)
        base = [str(self.adb), "-H", "127.0.0.1", "-P", "5072", "-s", "emulator-5578"]

        def read(*args, data=b"", timeout=5):
            remaining = min(timeout, deadline - monotonic())
            if remaining <= 0:
                raise TimeoutError("emulator deadline")
            result = subprocess.run([*base, *args], input=data, capture_output=True, timeout=remaining)
            if result.returncode or len(result.stdout) > 65536:
                raise ValueError("emulator operation failed")
            return result.stdout

        def text(*args):
            return read(*args).decode("utf8").strip()

        def check():
            if (text("emu", "avd", "name").split() != ["grove_selector_26", "OK"]
                    or text("shell", "getprop", "ro.kernel.qemu") != "1"
                    or text("shell", "id", "-u") != "2000"
                    or text("shell", "getprop", "ro.product.cpu.abi") != "x86_64"
                    or text("shell", "getprop", "ro.build.version.sdk") != "26"
                    or text("reverse", "--list")
                    or text("shell", "sha256sum", dex).split() != [self.dex_sha256, dex]):
                raise ValueError("unexpected selector guest or build")
            for setting, expected in (("wifi_on", "0"), ("mobile_data", "0"), ("airplane_mode_on", "1")):
                if text("shell", "settings", "get", "global", setting) != expected:
                    raise ValueError("emulator radios enabled")
            if (text("shell", "cat", "/sys/class/net/radio0/operstate") != "down"
                    or not re.search(r"gsm data state:\s+unregistered", text("emu", "gsm", "status"))):
                raise ValueError("emulator data link enabled")
            for family in ("-4", "-6"):
                check_routes(text("shell", "ip", family, "route", "show", "table", "all"))

        check()
        entry = (["org.hermesmobile.app.local.FormPlanner"] if form
                 else ["org.hermesmobile.app.local.AndroidCatalogue", self.mode])
        payload = read("shell", "-T", "CLASSPATH=" + dex, "/system/bin/app_process64", "/system/bin",
                       *entry, data=data, timeout=210)
        check()
        return payload, int((monotonic() - start) * 1000)

    def form(self, offer):
        if not self.steps or self.shadow:
            raise ValueError("form proposals disabled")
        payload, _ = self._launch(offer.packet(), form=True)
        if len(payload) > 1024 or not payload.isascii():
            raise ValueError("unexpected form reply")
        return payload.decode("ascii")

    def _exchange(self, probe):
        payload, elapsed = self._launch(packet(probe))
        proposal, metrics = decode(probe, self.mode, payload)
        return proposal, dict(metrics, mode=self.mode, dex_sha256=self.dex_sha256, offline_checks=2,
                              elapsed_ms=elapsed)

    def reference(self, probe):
        if self.shadow:
            raise ValueError("model cannot select a browser action")
        return self._exchange(probe)

    def observe(self, probe, items, fields, nonce):
        if not self.shadow:
            raise ValueError("not a model trial")
        raw, stats = self._exchange(probe)
        verdict = grade(probe, raw)
        # Grade after the completed browser turn. No proposed action leaves this method.
        try:
            resolve(items, fields, nonce, raw)
        except ValueError:
            accepted = False
        else:
            accepted = True
        if accepted != (verdict == "correct" and probe.expected["op"] == "choose"):
            raise ValueError("independent selection disagrees")
        return dict(stats, verdict=verdict, would_pass=accepted, dispatched=False)
