"""In-process cookie-session probe of the 4 update GET routes. GET ONLY, never POST /api/hermes/update.

Run with the Hermes venv from the hermes-agent checkout:  cd ~/.hermes/hermes-agent && venv/bin/python -I <this file>
Mounts the real `hermes_cli.web_server.app` (same middleware, same routers) in a TestClient, signs in with the test stub provider
(a cookie session `__Host-hermes_session_at`, no header token) and GETs the four routes: 401 without the cookie, 200 with it.
This proves the routes need nothing but the cookie session; it is NOT the live :9120 listener (that needs the real password:
`spike/probe_update.py --auth cookie`).
"""
import os, sys, tempfile
home = tempfile.mkdtemp(prefix="hermes-probe-home-")
os.environ["HERMES_HOME"] = home
sys.path.insert(0, "/home/user/.hermes/hermes-agent")
from fastapi.testclient import TestClient
from hermes_cli import web_server
from hermes_cli.dashboard_auth import clear_providers, register_provider
from hermes_cli.dashboard_auth.cookies import SESSION_AT_COOKIE
from tests.hermes_cli.conftest_dashboard_auth import StubAuthProvider

def _mint_stub_at(stub):
    ls = stub.start_login(redirect_uri="https://fly-app.fly.dev/auth/callback")
    pk = dict(seg.split("=", 1) for seg in ls.cookie_payload["hermes_session_pkce"].split(";") if "=" in seg)
    return stub.complete_login(code="stub_code", state=pk["state"], code_verifier=pk["verifier"], redirect_uri="https://fly-app.fly.dev/auth/callback").access_token

clear_providers()
stub = StubAuthProvider()
register_provider(stub)
web_server.app.state.bound_host = "fly-app.fly.dev"
web_server.app.state.bound_port = 443
web_server.app.state.auth_required = True
c = TestClient(web_server.app, base_url="https://fly-app.fly.dev")
for path in ["/api/hermes/update/check", "/api/hermes/update/active-work", "/api/actions/hermes-update/status", "/api/hermes/update/receipt"]:
    r = c.get(path)
    print("NO COOKIE", path, r.status_code, r.text[:90].replace("\n", " "))
c.cookies.set(f"__Host-{SESSION_AT_COOKIE}", _mint_stub_at(stub))
for path in ["/api/hermes/update/check", "/api/hermes/update/active-work", "/api/actions/hermes-update/status", "/api/hermes/update/receipt"]:
    r = c.get(path)
    print("COOKIE   ", path, r.status_code, r.text[:140].replace("\n", " "))
