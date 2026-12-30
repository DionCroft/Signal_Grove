"""Opt in to connection-bound mutations in one disposable, single-profile lab process."""
import json
import os
from pathlib import Path
import re
import runpy


_PLUGIN = "signal-grove-browser-lab"
_MUTATIONS = frozenset(f"plugin.{_PLUGIN}.{name}" for name in ("lease", "control", "decide"))


def isolated(env):
    if env.get("SIGNAL_GROVE_BROWSER_LAB_LEASE") != "1":
        return False
    try:
        home = Path(env["HERMES_HOME"]).resolve(strict=True)
        root = home.parent
        db = Path(env["SIGNAL_GROVE_BROWSER_LAB_DB"]).resolve(strict=True)
        config = json.loads((home / "config.yaml").read_bytes())
        return (home.name == "hermes-home" and db == root / "browser-activity.sqlite" and db.is_file()
                and all(Path(env[key]).resolve(strict=True) == root for key in ("TEMP", "TMP", "TMPDIR"))
                and Path(env["HOME"]).resolve(strict=True) == root / "user"
                and config["gateway"]["multiplex_profiles"] is False
                and config["webapp"]["host"] == "127.0.0.1"
                and config["plugins"]["enabled"] == [_PLUGIN]
                and config["browser"]["cloud_provider"] == "local"
                and config["model"]["base_url"] == env["OPENAI_BASE_URL"]
                and bool(re.fullmatch(r"http://127\.0\.0\.1:[0-9]+/v1", env["OPENAI_BASE_URL"]))
                and bool(re.fullmatch(r"http://127\.0\.0\.1:[0-9]+", env["BU_CDP_URL"])))
    except (OSError, KeyError, TypeError, ValueError, RuntimeError):
        return False


def _caller(connection, ref, params, session_id):
    # Import only during an authenticated request, after the WS server has started.
    from tui_gateway.ws import WSTransport

    transport = connection.transport
    actor, authority = connection.actor, connection.authority
    if (isinstance(transport, WSTransport) and transport.closed is False
            and transport.authority_connection is connection
            and isinstance(transport.auth_identity, dict) and transport.auth_identity.get("user_id")
            and not getattr(authority, "retired", False)
            and actor.transport_id and authority.events.get(actor.transport_id) is transport
            and actor.profile_id and actor.profile_id == authority.profile_id == ref.profile_id
            and {"session:control", "session:approve"}.issubset(actor.capabilities)
            and type(session_id) is str and session_id and session_id == ref.session_id
            and params.get("session_id") == session_id and params.get("profile") == "default"
            and "caller" not in params):
        return transport
    raise ValueError("Unavailable lab controller")


def scoped(original):
    async def dispatch(connection, ref, method, handler, params):
        if method not in _MUTATIONS:
            return await original(connection, ref, method, handler, params)

        # The authority still authorizes the call, enters its own worker and serializes
        # the result. Never take a socket identity from the client or a shared session.
        def bound(request, *, session_id):
            transport = _caller(connection, ref, request, session_id)
            return handler(request, session_id=session_id, caller=transport)

        return await original(connection, ref, method, bound, params)

    return dispatch


def main():
    if not isolated(os.environ):
        raise RuntimeError("Expected isolated browser lease fixture")
    from gateway import session_plugin_rpc
    original = session_plugin_rpc.call_plugin_rpc
    session_plugin_rpc.call_plugin_rpc = scoped(original)
    try:
        runpy.run_module("gateway.run", run_name="__main__", alter_sys=True)
    finally:
        session_plugin_rpc.call_plugin_rpc = original


if __name__ == "__main__":
    main()
