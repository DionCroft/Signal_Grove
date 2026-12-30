"""Synthetic authority and worker tests. No imported Hermes runtime, gateway or sockets."""
import asyncio
import json
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import lease_bootstrap as bootstrap


class Socket:
    pass


def peer(key="socket-1"):
    ws = Socket()
    ws.closed = False
    ws.auth_identity = {"user_id": "synthetic-user"}
    actor = SimpleNamespace(transport_id=key, profile_id="fixture-home",
                            capabilities=frozenset(("session:control", "session:approve")))
    authority = SimpleNamespace(events={key: ws}, profile_id=actor.profile_id)
    ws.authority_connection = SimpleNamespace(transport=ws, actor=actor, authority=authority)
    return ws.authority_connection


class BindingTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        modules = patch.dict(sys.modules, {"tui_gateway.ws": SimpleNamespace(WSTransport=Socket)})
        modules.start()
        self.addCleanup(modules.stop)
        self._reset_peer()
        self.method = "plugin.signal-grove-browser-lab.lease"
        self.handler = Mock(return_value={"status": "ok"})
        self.forwarded = []

        async def authority(connection, ref, method, handler, params):
            self.forwarded.append((connection, ref, method, handler, params))
            return await asyncio.to_thread(handler, dict(params), session_id=ref.session_id)

        self.dispatch = bootstrap.scoped(authority)

    async def invoke(self):
        return await self.dispatch(self.connection, self.ref, self.method, self.handler, self.params)

    async def test_mutations_receive_the_registered_socket_only_in_the_worker(self):
        for verb in ("lease", "control", "decide"):
            self.method = "plugin.signal-grove-browser-lab." + verb
            self.assertEqual(await self.invoke(), {"status": "ok"})
            conn, ref, method, _, params = self.forwarded[-1]
            self.assertIs(conn, self.connection)
            self.assertIs(ref, self.ref)
            self.assertEqual(method, self.method)
            self.assertIs(params, self.params)
            self.assertNotIn("caller", self.params)
            self.handler.assert_called_with(self.params, session_id="trial", caller=conn.transport)

    async def test_same_principal_and_run_still_get_two_callers(self):
        second = peer("socket-2")
        second.authority = self.connection.authority
        second.authority.events[second.actor.transport_id] = second.transport
        await asyncio.gather(self.invoke(), self.dispatch(second, self.ref, self.method, self.handler, self.params))
        self.assertCountEqual([call.kwargs["caller"] for call in self.handler.call_args_list],
                              [self.connection.transport, second.transport])

    async def test_upstream_refusal_precedes_the_adapter(self):
        async def reject(*args):
            raise PermissionError("refused")

        with patch.object(bootstrap, "_caller") as caller, self.assertRaises(PermissionError):
            await bootstrap.scoped(reject)(self.connection, self.ref, self.method, self.handler, self.params)
        caller.assert_not_called()
        self.handler.assert_not_called()

    async def test_readers_and_unrelated_methods_are_unchanged(self):
        for method in ("plugin.signal-grove-browser-lab.timeline", "plugin.signal-grove-browser-lab.review",
                       "plugin.signal-grove-browser-lab.lease.more", "plugin.other.decide"):
            self.method = method
            await self.invoke()
            self.assertIs(self.forwarded[-1][3], self.handler)
            self.handler.assert_called_with(self.params, session_id="trial")

    async def test_invalid_binding_never_reaches_handler(self):
        for case in ("closed", "retired", "unregistered", "reused_id", "incorrect_connection",
                     "other_profile", "other_session", "unauthenticated", "no_owner", "spoof",
                     "wrong_ref", "wrong_actor", "not_ws", "no_approve", "no_control"):
            self._reset_peer()
            conn = self.connection
            with self.subTest(case=case):
                if case == "closed":
                    conn.transport.closed = True
                elif case == "retired":
                    conn.authority.retired = True
                elif case == "unregistered":
                    conn.authority.events.clear()
                elif case == "reused_id":
                    conn.authority.events[conn.actor.transport_id] = Socket()
                elif case == "incorrect_connection":
                    conn.transport.authority_connection = peer()
                elif case == "other_profile":
                    self.params["profile"] = "other"
                elif case == "other_session":
                    self.params["session_id"] = "different"
                elif case == "unauthenticated":
                    conn.transport.auth_identity = None
                elif case == "no_owner":
                    conn.transport.auth_identity = {"user_id": ""}
                elif case == "spoof":
                    self.params["caller"] = "socket-1"
                elif case == "wrong_ref":
                    self.ref.profile_id = "different"
                elif case == "wrong_actor":
                    conn.actor.profile_id = "different"
                elif case == "not_ws":
                    conn.transport = SimpleNamespace(**vars(conn.transport))
                    conn.authority.events[conn.actor.transport_id] = conn.transport
                elif case == "no_approve":
                    conn.actor.capabilities = {"session:control"}
                else:
                    conn.actor.capabilities = {"session:approve"}
                with self.assertRaisesRegex(ValueError, "^Unavailable lab controller$"):
                    await self.invoke()
                self.handler.assert_not_called()

    def _reset_peer(self):
        self.connection = peer()
        self.ref = SimpleNamespace(profile_id="fixture-home", session_id="trial")
        self.params = dict(session_id="trial", profile="default")


class BootTest(unittest.TestCase):
    def test_launch_checks_require_a_disposable_home_and_loopback_only(self):
        model = "http://127.0.0.1:35222/v1"
        env = dict(SIGNAL_GROVE_BROWSER_LAB_LEASE="1", HERMES_HOME="fixture/hermes-home",
                   SIGNAL_GROVE_BROWSER_LAB_DB="fixture/browser-activity.sqlite",
                   TEMP="fixture", TMP="fixture", TMPDIR="fixture", HOME="fixture/user",
                   OPENAI_BASE_URL=model, BU_CDP_URL="http://127.0.0.1:12345")
        config = dict(gateway=dict(multiplex_profiles=False), webapp=dict(host="127.0.0.1"),
                      browser=dict(cloud_provider="local"), model=dict(base_url=model),
                      plugins=dict(enabled=["signal-grove-browser-lab"]))
        with (patch.object(Path, "resolve", lambda p, **kwargs: p), patch.object(Path, "is_file", return_value=True),
              patch.object(Path, "read_bytes", return_value=json.dumps(config).encode()) as data):
            self.assertTrue(bootstrap.isolated(env))
            for key in env:
                self.assertFalse(bootstrap.isolated({k: v for k, v in env.items() if k != key}))
                self.assertFalse(bootstrap.isolated(dict(env, **{key: "other"})))
            for row in (dict(gateway=dict(multiplex_profiles=True)), dict(webapp=dict(host="0.0.0.0")),
                        dict(browser=dict(cloud_provider="external")), dict(plugins=dict(enabled=["other"]))):
                data.return_value = json.dumps(dict(config, **row)).encode()
                self.assertFalse(bootstrap.isolated(env))

    def test_adapter_is_released_on_gateway_exit(self):
        original = object()
        rpc = SimpleNamespace(call_plugin_rpc=original)
        gateway = SimpleNamespace(session_plugin_rpc=rpc)

        def run(name, *, run_name, alter_sys):
            self.assertEqual((name, run_name, alter_sys), ("gateway.run", "__main__", True))
            self.assertIsNot(rpc.call_plugin_rpc, original)
            raise SystemExit

        with (patch.dict(sys.modules, {"gateway": gateway}), patch.object(bootstrap, "isolated", return_value=True),
              patch.object(bootstrap.runpy, "run_module", side_effect=run), self.assertRaises(SystemExit)):
            bootstrap.main()
        self.assertIs(rpc.call_plugin_rpc, original)

    def test_no_opt_in_never_launches(self):
        with (patch.dict(bootstrap.os.environ, {}, clear=True), patch.object(bootstrap.runpy, "run_module") as run,
              self.assertRaisesRegex(RuntimeError, "^Expected isolated browser lease fixture$")):
            bootstrap.main()
        run.assert_not_called()
