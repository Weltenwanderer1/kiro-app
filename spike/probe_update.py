#!/usr/bin/env python3
"""0.9.11 `/update` probe: the five dashboard routes the app uses, GET ONLY.

    python3 -I spike/probe_update.py --base http://100.64.0.1:9120                 # X-Hermes-Session-Token (~/.hermes/.env)
    KIRO_PROBE_USER=... KIRO_PROBE_PASSWORD=... python3 -I spike/probe_update.py --auth cookie

`--auth cookie` signs in like the app (`POST /auth/password-login` -> cookies; that POST is the login, nothing else) and
then sends only GETs with the cookie jar. `POST /api/hermes/update` is NEVER called here: on the real server it starts a
real `hermes update` with a gateway restart that kills every running worker. The script refuses any other method.
"""
from __future__ import annotations

import argparse
import http.cookiejar
import json
import os
import re
import sys
import urllib.error
import urllib.request
from pathlib import Path

ROUTES = [
    "/api/hermes/update/check",
    "/api/hermes/update/active-work",
    "/api/actions/hermes-update/status",
    "/api/hermes/update/receipt",
]


def load_token() -> str:
    tok = os.environ.get("HERMES_DASHBOARD_SESSION_TOKEN", "")
    env = Path.home() / ".hermes" / ".env"
    if not tok and env.exists():
        for line in env.read_text().splitlines():
            if line.startswith("HERMES_DASHBOARD_SESSION_TOKEN="):
                tok = line.split("=", 1)[1].strip().strip("\"'")
    return tok


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default=os.environ.get("KIRO_BASE", "http://100.64.0.1:9120"))
    ap.add_argument("--auth", choices=["token", "cookie", "none"], default="token")
    ap.add_argument("--save", help="directory: write <route>.json fixtures (secrets scrubbed)")
    a = ap.parse_args()
    base = a.base.rstrip("/")
    jar = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
    headers: dict[str, str] = {}
    secrets: list[str] = []
    if a.auth == "token":
        tok = load_token()
        if not tok:
            sys.exit("no HERMES_DASHBOARD_SESSION_TOKEN")
        headers["X-Hermes-Session-Token"] = tok
        secrets.append(tok)
    elif a.auth == "cookie":
        user, pw = os.environ.get("KIRO_PROBE_USER", ""), os.environ.get("KIRO_PROBE_PASSWORD", "")
        if not user or not pw:
            sys.exit("cookie auth needs KIRO_PROBE_USER and KIRO_PROBE_PASSWORD in the environment")
        secrets.append(pw)
        prov = json.load(opener.open(base + "/api/auth/providers", timeout=20))
        name = next(p["name"] for p in prov["providers"] if p.get("supports_password"))
        req = urllib.request.Request(
            base + "/auth/password-login", method="POST", headers={"Content-Type": "application/json"},
            data=json.dumps({"provider": name, "username": user, "password": pw, "next": ""}).encode())
        r = opener.open(req, timeout=20)
        print(f"login: HTTP {r.status}, cookies: {sorted(c.name for c in jar)}")

    def get(path: str):
        req = urllib.request.Request(base + path, method="GET", headers=headers)
        assert req.get_method() == "GET"
        try:
            r = opener.open(req, timeout=30)
            return r.status, json.loads(r.read() or b"null")
        except urllib.error.HTTPError as e:
            b = e.read()
            try:
                return e.code, json.loads(b)
            except Exception:
                return e.code, b.decode(errors="replace")[:200]

    out = Path(a.save) if a.save else None
    if out:
        out.mkdir(parents=True, exist_ok=True)
    for path in ROUTES:
        code, body = get(path)
        text = json.dumps(body, ensure_ascii=False)
        for s in secrets:
            text = text.replace(s, "<REDACTED>")
        print(f"GET {path} -> {code}\n  {text[:1200]}")
        if out and code == 200:
            (out / (re.sub(r"[^a-z0-9]+", "_", path.strip("/")) + ".json")).write_text(json.dumps(json.loads(text), indent=2, ensure_ascii=False) + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
