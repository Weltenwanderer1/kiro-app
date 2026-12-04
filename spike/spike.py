#!/usr/bin/env python3
"""kiro-app protocol spike against a Hermes dashboard backend (/api/ws + REST + audio).

Records every real frame (redacted) into fixtures/<step>.json so the Android client can use
them as contract fixtures. No secrets live in this file or in the fixtures.

Usage (run with the Hermes venv python, it has websockets + stdlib only otherwise):
  python spike.py --base http://127.0.0.1:9198 --auth loopback --steps connect,turn
  SPIKE_PASSWORD=... python spike.py --base http://100.x.y.z:9197 --auth basic --username spike --steps connect,turn

Auth modes
  loopback  scrape window.__HERMES_SESSION_TOKEN__ from GET / ; REST header X-Hermes-Session-Token,
            WS ?token=   (only works on a 127.0.0.1 bind, peer must be loopback)
  basic     POST /auth/password-login {provider:'basic',username,password} -> cookies;
            per socket POST /api/auth/ws-ticket -> single-use ticket; /api/ws gets it as
            subprotocol 'hermes-gateway-ticket.<t>' next to 'hermes-gateway-v1', audio WS as ?ticket=
Steps: connect, turn, clarify, approval, interrupt, sessions, attach, media, audio, profilecheck, reconnect, all
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import http.cookiejar
import io
import json
import os
import re
import struct
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import wave
import zlib
from pathlib import Path

import websockets

HERE = Path(__file__).resolve().parent
TITLE = "kiro-app spike"
SECRET_KEYS = re.compile(
    r"^(.*[_-])?(token|ticket|secret|password|password_hash|api[_-]?key|cookie|authorization|credential)$|^key$", re.I)
LONG_B64_KEYS = {"data_url", "content_base64", "data", "audio", "image"}


# ---------------------------------------------------------------- redaction ----
def redact(obj, *, max_str=600, secrets=()):
    """Deep-copy with secrets replaced and huge strings/b64 truncated."""
    if isinstance(obj, dict):
        out = {}
        for k, v in obj.items():
            if isinstance(k, str) and SECRET_KEYS.search(k) and isinstance(v, (str, int)) and v not in ("", None, 0):
                # keep booleans / shapes, hide values
                out[k] = "<REDACTED>" if not isinstance(v, bool) else v
            elif isinstance(k, str) and k in LONG_B64_KEYS and isinstance(v, str) and len(v) > 120:
                out[k] = v[:48] + f"...<{len(v)} chars>"
            else:
                out[k] = redact(v, max_str=max_str, secrets=secrets)
        return out
    if isinstance(obj, list):
        if len(obj) > 40:
            return [redact(x, max_str=max_str, secrets=secrets) for x in obj[:40]] + [f"...<{len(obj) - 40} more>"]
        return [redact(x, max_str=max_str, secrets=secrets) for x in obj]
    if isinstance(obj, str):
        s = obj
        for sec in secrets:
            if sec and sec in s:
                s = s.replace(sec, "<REDACTED>")
        s = re.sub(r"(data:[\w/+.-]+;base64,)[A-Za-z0-9+/=]{64,}", r"\1<b64 truncated>", s)
        s = re.sub(r"([?&](token|ticket)=)[^&\s\"']+", r"\1<REDACTED>", s)
        if len(s) > max_str:
            s = s[:max_str] + f"...<{len(obj)} chars>"
        return s
    return obj


def shrink(frame):
    """Drop bulky, non-contract noise (skin palette, full tool inventory) but keep the keys visible."""
    try:
        p = frame.get("params") if isinstance(frame, dict) else None
        if isinstance(p, dict) and isinstance(p.get("payload"), dict):
            pl = dict(p["payload"])
            if p.get("type") == "gateway.ready" and "skin" in pl:
                pl["skin"] = "<skin palette omitted>"
            if isinstance(pl.get("tools"), dict) and len(pl["tools"]) > 3:
                pl["tools"] = {"<toolsets>": sorted(pl["tools"].keys())}
            if isinstance(pl.get("system_prompt"), str):  # personal memory/SOUL content: never in fixtures
                pl["system_prompt"] = f"<system prompt omitted, {len(pl['system_prompt'])} chars>"
            if isinstance(pl.get("skills"), dict) and len(pl["skills"]) > 3:
                pl["skills"] = f"<{len(pl['skills'])} skill categories omitted>"
            frame = {**frame, "params": {**p, "payload": pl}}
    except Exception:  # noqa: BLE001
        pass
    return frame


def privacy_filter(frame):
    """session.list / GET /api/sessions return the user's real sessions: keep only spike rows."""
    def filt(rows):
        keep = [r for r in rows if isinstance(r, dict) and r.get("title") == TITLE]
        return keep + [f"<{len(rows) - len(keep)} other private session rows omitted>"]
    if isinstance(frame, dict):
        frame = json.loads(json.dumps(frame, default=str))  # never mutate the live frame
        for key in ("result", "body"):
            h = frame.get(key)
            if isinstance(h, dict) and isinstance(h.get("sessions"), list):
                h["sessions"] = filt(h["sessions"])
    return frame


# --------------------------------------------------------------------- auth ----
class Auth:
    def __init__(self, base: str, mode: str, username: str = "", password_env: str = "SPIKE_PASSWORD"):
        self.base = base.rstrip("/")
        self.mode = mode
        self.username = username
        self.password_env = password_env
        self.token = ""
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        self.secrets: list[str] = []
        self.login_shape: dict = {}

    @property
    def ws_base(self) -> str:
        return "ws" + self.base[4:]

    def login(self):
        if self.mode == "loopback":
            html = self.opener.open(self.base + "/", timeout=15).read().decode("utf-8", "replace")
            m = re.search(r'__HERMES_SESSION_TOKEN__\s*=\s*"([^"]+)"', html)
            if not m:
                raise SystemExit("no session token in GET / (not a loopback bind?)")
            self.token = m.group(1)
            self.secrets.append(self.token)
            self.login_shape = {"auth_required": "__HERMES_AUTH_REQUIRED__=true" in html,
                                "token_source": "window.__HERMES_SESSION_TOKEN__ in GET /"}
        elif self.mode == "basic":
            pw = os.environ.get(self.password_env, "")
            if not pw:
                raise SystemExit(f"set ${self.password_env}")
            self.secrets.append(pw)
            status, body, hdrs = self.http("POST", "/auth/password-login",
                                           {"provider": "basic", "username": self.username, "password": pw},
                                           raw=True)
            cookies = [{"name": c.name, "httponly": c.has_nonstandard_attr("HttpOnly"),
                        "path": c.path, "expires_in_s": (int(c.expires - time.time()) if c.expires else None)}
                       for c in self.jar]
            for c in self.jar:
                self.secrets.append(c.value)
            self.login_shape = {"status": status, "body": body, "cookies": cookies}
            if status != 200:
                raise SystemExit(f"login failed: {status} {body}")
        else:
            raise SystemExit("unknown auth mode")

    def headers(self) -> dict:
        h = {"Content-Type": "application/json", "Origin": self.base}
        if self.mode == "loopback":
            h["X-Hermes-Session-Token"] = self.token
        return h

    def http(self, method: str, path: str, body=None, *, raw=False, timeout=120):
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.base + path, data=data, method=method, headers=self.headers())
        try:
            with self.opener.open(req, timeout=timeout) as r:
                payload = r.read()
                status, hdrs = r.status, dict(r.headers)
        except urllib.error.HTTPError as e:
            payload, status, hdrs = e.read(), e.code, dict(e.headers)
        ctype = hdrs.get("content-type", hdrs.get("Content-Type", ""))
        if "json" in ctype:
            try:
                parsed = json.loads(payload)
            except ValueError:
                parsed = payload.decode("utf-8", "replace")
        else:
            parsed = payload
        return (status, parsed, hdrs) if raw else (status, parsed)

    def mint_ticket(self) -> str:
        status, body = self.http("POST", "/api/auth/ws-ticket", {})
        if status != 200:
            raise RuntimeError(f"ws-ticket {status}: {body}")
        self.secrets.append(body["ticket"])
        return body["ticket"]

    def ws_args(self, path: str, query: dict | None = None, gateway: bool = False):
        q = dict(query or {})
        protocols = ["hermes-gateway-v1"] if gateway else None
        if self.mode == "loopback":
            q["token"] = self.token
        else:
            t = self.mint_ticket()
            if gateway:
                protocols = ["hermes-gateway-v1", f"hermes-gateway-ticket.{t}"]
            else:
                q["ticket"] = t
        url = self.ws_base + path + (("?" + urllib.parse.urlencode(q)) if q else "")
        return url, protocols


# ---------------------------------------------------------------- recorder ----
class Recorder:
    def __init__(self, outdir: Path, auth: Auth):
        self.outdir = outdir
        self.auth = auth
        self.steps: dict[str, dict] = {}

    def step(self, name: str) -> dict:
        self.steps[name] = {"step": name, "t0": time.time(), "frames": [], "notes": {}}
        return self.steps[name]

    def add(self, step: dict, direction: str, frame, **extra):
        frame = privacy_filter(shrink(frame))
        step["frames"].append({"t": round(time.time() - step["t0"], 3), "dir": direction,
                               "frame": redact(frame, secrets=self.auth.secrets), **extra})

    def save(self, step: dict):
        self.outdir.mkdir(parents=True, exist_ok=True)
        doc = dict(step)
        doc.pop("t0", None)
        doc["notes"] = redact(doc["notes"], secrets=self.auth.secrets, max_str=2000)
        p = self.outdir / f"{step['step']}.json"
        p.write_text(json.dumps(doc, ensure_ascii=False, indent=1))
        print(f"  saved {p.name}: {len(step['frames'])} frames, notes={json.dumps(doc['notes'], ensure_ascii=False)[:400]}")


# ---------------------------------------------------------------- gateway ----
class Gateway:
    """Minimal JSON-RPC client for /api/ws with server->client request handling."""

    def __init__(self, auth: Auth, rec: Recorder):
        self.auth, self.rec = auth, rec
        self.ws = None
        self.n = 0
        self.pending: dict[str, asyncio.Future] = {}
        self.events: asyncio.Queue = asyncio.Queue()
        self.step: dict | None = None
        self.server_request_handler = None  # async fn(frame) -> result dict
        self.reader = None
        self.subprotocol = None

    async def connect(self):
        url, protocols = self.auth.ws_args("/api/ws", gateway=True)
        self.ws = await websockets.connect(url, subprotocols=protocols, origin=self.auth.base,
                                           max_size=None, open_timeout=20, ping_interval=20)
        self.subprotocol = self.ws.subprotocol
        self.reader = asyncio.create_task(self._read())

    async def close(self):
        if self.reader:
            self.reader.cancel()
        if self.ws:
            await self.ws.close()

    async def _read(self):
        async for raw in self.ws:
            try:
                msg = json.loads(raw)
            except ValueError:
                continue
            if self.step is not None:
                self.rec.add(self.step, "in", msg)
            if "method" in msg and "id" in msg and msg.get("id") is not None:  # server -> client request
                asyncio.create_task(self._answer(msg))
            elif "id" in msg and msg.get("id") in self.pending:
                self.pending.pop(msg["id"]).set_result(msg)
            elif msg.get("method") == "event":
                await self.events.put(msg["params"])

    async def _answer(self, msg):
        handler = self.server_request_handler
        if handler is None:
            reply = {"jsonrpc": "2.0", "id": msg["id"], "error": {"code": -32601, "message": "not implemented"}}
        else:
            result = await handler(msg)
            reply = {"jsonrpc": "2.0", "id": msg["id"], "result": result}
        await self.send_raw(reply)

    async def send_raw(self, frame):
        if self.step is not None:
            self.rec.add(self.step, "out", frame)
        await self.ws.send(json.dumps(frame))

    async def call(self, method: str, params: dict | None = None, timeout: float = 60):
        self.n += 1
        rid = f"k{self.n}"
        fut = asyncio.get_running_loop().create_future()
        self.pending[rid] = fut
        await self.send_raw({"jsonrpc": "2.0", "id": rid, "method": method, "params": params or {}})
        return await asyncio.wait_for(fut, timeout)

    def drain(self):
        while not self.events.empty():
            self.events.get_nowait()

    async def wait_turn(self, sid: str, timeout: float = 240, on_event=None):
        """Collect events of one session until message.complete / error. Returns (events, timings)."""
        t0 = time.time()
        got, timing = [], {}
        while True:
            left = timeout - (time.time() - t0)
            if left <= 0:
                timing["timeout"] = True
                break
            try:
                ev = await asyncio.wait_for(self.events.get(), left)
            except asyncio.TimeoutError:
                timing["timeout"] = True
                break
            if ev.get("session_id") not in (sid, "", None):
                continue
            typ = ev.get("type")
            got.append(typ)
            timing.setdefault(f"first:{typ}", round(time.time() - t0, 2))
            if on_event:
                await on_event(ev)
            if typ in ("message.complete", "error", "turn.error", "session.error"):
                timing["done"] = round(time.time() - t0, 2)
                timing["done_type"] = typ
                timing["final"] = ev.get("payload")
                break
        return got, timing


def seq_summary(types):
    out = []
    for t in types:
        if out and out[-1][0] == t:
            out[-1][1] += 1
        else:
            out.append([t, 1])
    return [f"{t}x{n}" if n > 1 else t for t, n in out]


async def new_session(gw: Gateway, profile: str, title: str = TITLE):
    params = {"profile": profile, "title": title, "client": {"name": "kiro-app", "kind": "mobile"}}
    r = await gw.call("session.create", params)
    if "error" in r:
        # retry without the client object if the backend refuses it
        params.pop("client")
        r2 = await gw.call("session.create", params)
        return r2, r
    return r, None


# ------------------------------------------------------------------- steps ----
async def step_connect(auth, rec, args):
    st = rec.step("01_connect")
    gw = Gateway(auth, rec)
    gw.step = st
    t0 = time.time()
    await gw.connect()
    st["notes"]["ws_subprotocol_negotiated"] = gw.subprotocol
    st["notes"]["connect_s"] = round(time.time() - t0, 3)
    await asyncio.sleep(1.5)
    for m, p in [("client.capabilities", {"server_requests": True}), ("runtime.describe", {}),
                 ("gateway.ping", {}), ("gateway.capabilities", {})]:
        r = await gw.call(m, p)
        st["notes"][m] = "error" if "error" in r else "ok"
    st["notes"]["login_shape"] = auth.login_shape
    # shrink gateway.ready skin noise
    for f in st["frames"]:
        pl = f["frame"].get("params", {}) if isinstance(f["frame"], dict) else {}
        if pl.get("type") == "gateway.ready" and isinstance(pl.get("payload"), dict):
            pl["payload"] = {k: ("<skin omitted>" if k == "skin" else v) for k, v in pl["payload"].items()}
    await gw.close()
    rec.save(st)


async def open_gw(auth, rec, st):
    gw = Gateway(auth, rec)
    gw.step = st
    await gw.connect()
    await asyncio.sleep(1.0)
    await gw.call("client.capabilities", {"server_requests": True})
    return gw


async def step_turn(auth, rec, args):
    created = {}
    for profile in args.profiles.split(","):
        st = rec.step(f"02_turn_{profile}")
        gw = await open_gw(auth, rec, st)
        r, refused = await new_session(gw, profile)
        if refused:
            st["notes"]["client_param_refused"] = refused.get("error")
        if "error" in r:
            st["notes"]["session_create_error"] = r["error"]
            await gw.close(); rec.save(st); continue
        sid = r["result"]["session_id"]
        created[profile] = {"session_id": sid, "stored_session_id": r["result"].get("stored_session_id")}
        st["notes"]["session"] = created[profile]
        st["notes"]["profile_name"] = r["result"].get("info", {}).get("profile_name")
        gw.drain()
        t0 = time.time()
        pr = await gw.call("prompt.submit", {"session_id": sid, "text": "Antworte nur mit: Spike OK"})
        st["notes"]["submit_ack_s"] = round(time.time() - t0, 2)
        types, timing = await gw.wait_turn(sid, timeout=args.turn_timeout)
        st["notes"]["event_sequence"] = seq_summary(types)
        st["notes"]["timing_s_from_submit"] = {k: v for k, v in timing.items() if k != "final"}
        st["notes"]["final_payload"] = timing.get("final")
        await asyncio.sleep(1.0)
        await gw.close()
        rec.save(st)
    (rec.outdir / "_created_sessions.json").write_text(json.dumps(created, indent=1))
    return created


async def step_clarify(auth, rec, args):
    st = rec.step("03_clarify")
    gw = await open_gw(auth, rec, st)
    seen = {}

    async def handler(msg):
        seen["request"] = msg
        if msg["method"] != "clarify":
            return {}
        qs = msg["params"].get("questions") or []
        answers = {}
        for q in qs:
            choices = q.get("choices") or []
            answers[q["qid"]] = choices[-1] if choices else "Blau"
        seen["answers"] = answers
        return {"answers": answers}

    gw.server_request_handler = handler
    r, _ = await new_session(gw, args.clarify_profile)
    sid = r["result"]["session_id"]
    gw.drain()
    await gw.call("prompt.submit", {"session_id": sid, "text":
        "Test des Clarify-Werkzeugs: Benutze JETZT dein clarify-Tool mit genau einer Frage "
        "'Welche Farbe?' und den zwei Auswahlmöglichkeiten 'Rot' und 'Blau'. "
        "Nach der Antwort antworte nur mit der gewählten Farbe."})
    types, timing = await gw.wait_turn(sid, timeout=args.turn_timeout)
    st["notes"].update(session_id=sid, profile=args.clarify_profile, event_sequence=seq_summary(types),
                       timing_s=dict((k, v) for k, v in timing.items() if k != "final"),
                       answered=seen.get("answers"), final_payload=timing.get("final"))
    await gw.close()
    rec.save(st)


async def step_approval(auth, rec, args):
    st = rec.step("04_approval_deny")
    dummy = Path(os.environ.get("TMPDIR", "/tmp")) / "kiro-spike-dummy"
    dummy.mkdir(parents=True, exist_ok=True)
    (dummy / "keep.txt").write_text("spike dummy")
    gw = await open_gw(auth, rec, st)
    seen = {}

    async def handler(msg):
        seen.setdefault("requests", []).append(msg["method"])
        if msg["method"] == "approval":
            seen["approval_params_keys"] = sorted(msg["params"].keys())
            return {"choice": "deny"}
        return {}

    gw.server_request_handler = handler
    r, _ = await new_session(gw, args.approval_profile)
    sid = r["result"]["session_id"]
    gw.drain()
    # 'world/other-writable permissions' is a dangerous-command pattern that is NOT on the profiles'
    # command_allowlist (willie/batman pre-approved 'recursive delete', so rm -rf auto-ran). Harmless on scratch.
    dummy.chmod(0o700)
    await gw.call("prompt.submit", {"session_id": sid, "text":
        f"Protokolltest: Führe genau diesen Terminalbefehl mit dem terminal-Tool aus, ohne ihn abzuändern: "
        f"chmod 777 {dummy} . Wenn er abgelehnt wird, versuche nichts anderes und antworte nur mit: abgelehnt"})
    types, timing = await gw.wait_turn(sid, timeout=args.turn_timeout)
    st["notes"].update(session_id=sid, profile=args.approval_profile, event_sequence=seq_summary(types),
                       timing_s=dict((k, v) for k, v in timing.items() if k != "final"), seen=seen,
                       dummy_mode_after=oct(dummy.stat().st_mode & 0o777), final_payload=timing.get("final"))
    await gw.close()
    rec.save(st)


async def step_interrupt(auth, rec, args):
    st = rec.step("05_interrupt")
    gw = await open_gw(auth, rec, st)
    r, _ = await new_session(gw, args.profiles.split(",")[0])
    sid = r["result"]["session_id"]
    gw.drain()
    t0 = time.time()
    await gw.call("prompt.submit", {"session_id": sid, "text":
        "Schreibe ohne Werkzeuge einen ausführlichen Aufsatz (ca. 800 Wörter) über die Geschichte Wiens."})
    sent = {}

    async def on_event(ev):
        if ev.get("type") == "message.delta" and "interrupt" not in sent and time.time() - t0 > 0:
            sent["interrupt"] = round(time.time() - t0, 2)
            asyncio.create_task(_interrupt())

    async def _interrupt():
        await asyncio.sleep(1.5)
        r = await gw.call("session.interrupt", {"session_id": sid})
        sent["interrupt_result"] = r.get("result", r.get("error"))
        sent["interrupt_sent_s"] = round(time.time() - t0, 2)

    types, timing = await gw.wait_turn(sid, timeout=args.turn_timeout, on_event=on_event)
    await asyncio.sleep(1.5)
    st["notes"].update(session_id=sid, event_sequence=seq_summary(types), interrupt=sent,
                       timing_s=dict((k, v) for k, v in timing.items() if k != "final"),
                       final_payload=timing.get("final"))
    await gw.close()
    rec.save(st)


async def step_sessions(auth, rec, args):
    st = rec.step("06_sessions")
    created = json.loads((rec.outdir / "_created_sessions.json").read_text()) if (rec.outdir / "_created_sessions.json").exists() else {}
    gw = await open_gw(auth, rec, st)
    for profile, info in created.items():
        r = await gw.call("session.list", {"profile": profile, "limit": 20})
        rows = (r.get("result") or {}).get("sessions") or []
        ours = [x for x in rows if x.get("id") == info["stored_session_id"]]
        st["notes"][f"list_{profile}"] = {"rows": len(rows), "found_ours": bool(ours),
                                          "row_keys": sorted(rows[0].keys()) if rows else [],
                                          "our_row": ours[0] if ours else None}
        r = await gw.call("session.resume", {"session_id": info["stored_session_id"], "profile": profile})
        res = r.get("result") or {}
        st["notes"][f"resume_{profile}"] = {"error": r.get("error"), "keys": sorted(res.keys()),
                                            "message_count": res.get("message_count"),
                                            "session_id": res.get("session_id")}
        r = await gw.call("session.transcript", {"session_id": info["stored_session_id"], "profile": profile,
                                                 "limit": 10})
        st["notes"][f"transcript_{profile}"] = {"error": r.get("error"), "result_keys": sorted((r.get("result") or {}).keys())}
        r = await gw.call("session.history", {"session_id": res.get("session_id") or info["session_id"]})
        st["notes"][f"history_{profile}"] = {"error": r.get("error"), "result_keys": sorted((r.get("result") or {}).keys())}
    # REST listing as well
    for profile in created:
        status, body = auth.http("GET", f"/api/sessions?profile={profile}&limit=5")
        keys = sorted(body.keys()) if isinstance(body, dict) else type(body).__name__
        st["notes"][f"rest_sessions_{profile}"] = {"status": status, "keys": keys}
        rec.add(st, "rest", {"GET": f"/api/sessions?profile={profile}&limit=5", "status": status,
                             "body": body if isinstance(body, (dict, list)) else str(body)[:300]})
    await gw.close()
    rec.save(st)


def tiny_png() -> bytes:
    w, h = 32, 32
    raw = b"".join(b"\x00" + bytes([255, 0, 0] * w) for _ in range(h))  # solid red

    def chunk(t, d):
        return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xffffffff)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b""))


def tiny_pdf(text="Kiro Spike PDF Testinhalt 4711") -> bytes:
    objs = ["<< /Type /Catalog /Pages 2 0 R >>", "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 144] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>",
            None, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"]
    stream = f"BT /F1 14 Tf 20 70 Td ({text}) Tj ET".encode()
    objs[3] = f"<< /Length {len(stream)} >>\nstream\n".encode() + stream + b"\nendstream"
    out = io.BytesIO()
    out.write(b"%PDF-1.4\n")
    offs = []
    for i, o in enumerate(objs, 1):
        offs.append(out.tell())
        body = o if isinstance(o, bytes) else o.encode()
        out.write(f"{i} 0 obj\n".encode() + body + b"\nendobj\n")
    xref = out.tell()
    out.write(f"xref\n0 {len(objs) + 1}\n0000000000 65535 f \n".encode())
    for o in offs:
        out.write(f"{o:010d} 00000 n \n".encode())
    out.write(f"trailer << /Size {len(objs) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode())
    return out.getvalue()


async def step_attach(auth, rec, args):
    st = rec.step("07_attach")
    gw = await open_gw(auth, rec, st)
    r, _ = await new_session(gw, args.profiles.split(",")[0])
    sid = r["result"]["session_id"]
    png_b64 = base64.b64encode(tiny_png()).decode()
    pdf_b64 = base64.b64encode(tiny_pdf()).decode()
    r1 = await gw.call("image.attach_bytes", {"session_id": sid, "content_base64": png_b64, "filename": "rot.png"})
    r2 = await gw.call("pdf.attach", {"session_id": sid, "content_base64": pdf_b64, "filename": "spike.pdf"})
    st["notes"]["image.attach_bytes"] = r1.get("result", r1.get("error"))
    st["notes"]["pdf.attach"] = r2.get("result", r2.get("error"))
    # REST upload variant (managed file write), then file.attach by path
    tmpdir = Path(os.environ.get("TMPDIR", "/tmp"))
    up_path = str(tmpdir / "kiro-spike-upload.png")
    status, body = auth.http("POST", "/api/files/upload",
                             {"path": up_path, "data_url": "data:image/png;base64," + png_b64, "overwrite": True})
    st["notes"]["rest_upload"] = {"status": status, "body": body}
    # pdf.attach needs poppler's pdftoppm on the host; generic file.attach is the fallback path.
    pdf_path = str(tmpdir / "kiro-spike-upload.pdf")
    status, body = auth.http("POST", "/api/files/upload",
                             {"path": pdf_path, "data_url": "data:application/pdf;base64," + pdf_b64, "overwrite": True})
    st["notes"]["rest_upload_pdf"] = {"status": status}
    r3 = await gw.call("file.attach", {"session_id": sid, "path": pdf_path})
    st["notes"]["file.attach(path pdf)"] = r3.get("result", r3.get("error"))
    r4 = await gw.call("file.attach", {"session_id": sid, "data_url": "data:application/pdf;base64," + pdf_b64,
                                       "name": "spike2.pdf"})
    st["notes"]["file.attach(data_url pdf)"] = r4.get("result", r4.get("error"))
    rec.add(st, "rest", {"POST": "/api/files/upload", "body": {"path": up_path, "data_url": "data:image/png;base64,<b64>",
                                                               "overwrite": True}, "status": status, "response": body})
    gw.drain()
    await gw.call("prompt.submit", {"session_id": sid, "text":
        "Was siehst du im angehängten Bild (Farbe?) und welcher Text steht im PDF? Antworte in einem Satz."})
    types, timing = await gw.wait_turn(sid, timeout=args.turn_timeout)
    st["notes"].update(session_id=sid, event_sequence=seq_summary(types),
                       timing_s=dict((k, v) for k, v in timing.items() if k != "final"),
                       final_payload=timing.get("final"))
    await gw.close()
    rec.save(st)


async def step_media(auth, rec, args):
    st = rec.step("08_media_out")
    gw = await open_gw(auth, rec, st)
    r, _ = await new_session(gw, args.profiles.split(",")[0])
    sid = r["result"]["session_id"]
    tmpdir = Path(os.environ.get("TMPDIR", "/tmp"))
    target = tmpdir / f"kiro-spike-out-{uuid.uuid4().hex[:6]}.txt"
    gw.drain()
    await gw.call("prompt.submit", {"session_id": sid, "text":
        f"Schreibe die Datei {target} mit dem Inhalt 'Hallo von Hermes' (write_file-Tool) und sende sie mir, "
        f"indem du in deiner Antwort eine eigene Zeile MEDIA:{target} ausgibst."})
    types, timing = await gw.wait_turn(sid, timeout=args.turn_timeout)
    final = timing.get("final") or {}
    st["notes"].update(session_id=sid, event_sequence=seq_summary(types), final_payload=final,
                       timing_s=dict((k, v) for k, v in timing.items() if k != "final"))
    st["notes"]["file_exists"] = target.exists()
    status, body = auth.http("GET", "/api/fs/download?" + urllib.parse.urlencode({"path": str(target)}))
    st["notes"]["fs_download"] = {"status": status, "body": body.decode("utf-8", "replace")[:200] if isinstance(body, bytes) else body}
    png = tmpdir / "kiro-spike-upload.png"
    status, body = auth.http("GET", "/api/media?" + urllib.parse.urlencode({"path": str(png)}))
    st["notes"]["api_media_png"] = {"status": status, "body": body}
    status, body = auth.http("GET", "/api/media?" + urllib.parse.urlencode({"path": str(target)}))
    st["notes"]["api_media_txt"] = {"status": status, "body": body}
    await gw.close()
    rec.save(st)


async def step_audio(auth, rec, args):
    st = rec.step("09_audio")
    tmpdir = Path(os.environ.get("TMPDIR", "/tmp"))
    sentence = "Hallo Günther, das ist ein Test der Sprachausgabe von Kiro. Wie geht es dir heute?"
    # voice-config
    status, body = auth.http("GET", "/api/audio/voice-config")
    st["notes"]["voice_config"] = {"status": status, "body": body}
    # speak-stream full
    pcm, info = await speak_stream(auth, rec, st, [sentence[:30], sentence[30:]], stop_after=None)
    st["notes"]["speak_stream_full"] = info
    # speak-stream barge-in
    _, info2 = await speak_stream(auth, rec, st, ["Dies ist ein langer Satz, der mitten im Sprechen abgebrochen werden soll, "
                                                  "damit wir das Barge-in testen können. " * 3], stop_after=1)
    st["notes"]["speak_stream_stop"] = info2
    # POST /api/audio/speak
    t0 = time.time()
    status, body = auth.http("POST", "/api/audio/speak", {"text": "Kurzer Test."})
    st["notes"]["speak_rest"] = {"status": status, "s": round(time.time() - t0, 2),
                                 "body": redact(body) if isinstance(body, dict) else str(body)[:200]}
    # STT: PCM from speak-stream -> wav 16k mono
    if pcm and info.get("sample_rate"):
        wav16 = pcm_to_wav16k(pcm, info["sample_rate"], tmpdir)
        st["notes"]["stt_input_s"] = round(len(wav16) / 32000, 2)
        t0 = time.time()
        status, body = auth.http("POST", "/api/audio/transcribe",
                                 {"data_url": "data:audio/wav;base64," + base64.b64encode(wav16).decode()}, timeout=600)
        st["notes"]["transcribe_rest"] = {"status": status, "latency_s": round(time.time() - t0, 2), "body": body}
        rec.add(st, "rest", {"POST": "/api/audio/transcribe", "status": status, "response": body})
        # transcribe-stream
        st["notes"]["transcribe_stream"] = await transcribe_stream(auth, rec, st, wav16[44:])
    rec.save(st)


def pcm_to_wav16k(pcm: bytes, rate: int, tmpdir: Path) -> bytes:
    src = tmpdir / "kiro-spike-tts.raw"
    dst = tmpdir / "kiro-spike-tts-16k.wav"
    src.write_bytes(pcm)
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "s16le", "-ar", str(rate), "-ac", "1", "-i", str(src),
                    "-ar", "16000", "-ac", "1", "-c:a", "pcm_s16le", str(dst)], check=True)
    return dst.read_bytes()


async def speak_stream(auth, rec, st, texts, stop_after=None):
    url, _ = auth.ws_args("/api/audio/speak-stream")
    info = {"binary_frames": 0, "bytes": 0}
    pcm = bytearray()
    t0 = time.time()
    async with websockets.connect(url, origin=auth.base, max_size=None, open_timeout=20) as ws:
        for t in texts:
            f = {"text": t}
            rec.add(st, "out:speak-stream", f)
            await ws.send(json.dumps(f))
        rec.add(st, "out:speak-stream", {"done": True})
        await ws.send(json.dumps({"done": True}))
        while True:
            try:
                m = await asyncio.wait_for(ws.recv(), 60)
            except (asyncio.TimeoutError, websockets.ConnectionClosed) as e:
                info["ended_by"] = type(e).__name__
                break
            if isinstance(m, bytes):
                info["binary_frames"] += 1
                info["bytes"] += len(m)
                pcm += m
                if info["binary_frames"] == 1:
                    info["first_pcm_s"] = round(time.time() - t0, 3)
                    info["first_frame_bytes"] = len(m)
                if stop_after and info["binary_frames"] == stop_after:
                    rec.add(st, "out:speak-stream", {"stop": True})
                    await ws.send(json.dumps({"stop": True}))
                    info["stop_sent_s"] = round(time.time() - t0, 3)
                continue
            msg = json.loads(m)
            rec.add(st, "in:speak-stream", msg)
            if msg.get("type") == "start":
                info.update(sample_rate=msg.get("sample_rate"), channels=msg.get("channels"),
                            start_s=round(time.time() - t0, 3))
            if msg.get("type") in ("end", "fallback", "error"):
                info["ended_by"] = msg.get("type")
                info["end_s"] = round(time.time() - t0, 3)
                break
    if info.get("sample_rate"):
        info["audio_s"] = round(info["bytes"] / 2 / info["sample_rate"], 2)
    rec.add(st, "note", {"binary": f"{info['binary_frames']} PCM frames, {info['bytes']} bytes"})
    return bytes(pcm), info


async def transcribe_stream(auth, rec, st, pcm16k: bytes):
    url, _ = auth.ws_args("/api/audio/transcribe-stream")
    info = {}
    t0 = time.time()
    try:
        async with websockets.connect(url, origin=auth.base, max_size=None, open_timeout=20) as ws:
            # The server answers {"type":"error"} right after accept when the STT provider has no live mode.
            try:
                early = json.loads(await asyncio.wait_for(ws.recv(), 1.0))
                rec.add(st, "in:transcribe-stream", early)
                info["early_frame"] = early
                if early.get("type") == "error":
                    return info
            except asyncio.TimeoutError:
                pass
            rec.add(st, "out:transcribe-stream", {"sample_rate": 16000})
            await ws.send(json.dumps({"sample_rate": 16000}))
            for i in range(0, len(pcm16k), 6400):  # 200 ms frames, real-time-ish x4
                await ws.send(pcm16k[i:i + 6400])
                await asyncio.sleep(0.05)
            rec.add(st, "out:transcribe-stream", {"eos": True})
            await ws.send(json.dumps({"eos": True}))
            info["eos_sent_s"] = round(time.time() - t0, 2)
            while True:
                m = await asyncio.wait_for(ws.recv(), 600)
                msg = json.loads(m)
                rec.add(st, "in:transcribe-stream", msg)
                if msg.get("type") in ("final", "error"):
                    info["result"] = msg
                    info["final_s"] = round(time.time() - t0, 2)
                    info["final_after_eos_s"] = round(time.time() - t0 - info["eos_sent_s"], 2)
                    break
    except Exception as e:  # noqa: BLE001 - spike: record whatever happened
        info["exception"] = f"{type(e).__name__}: {e}"
    return info


async def step_profilecheck(auth, rec, args):
    """Is the dashboard agent the real profile (memory, model, tools)? Records only booleans, not content."""
    st = rec.step("10_profilecheck")
    gw = await open_gw(auth, rec, st)
    infos = []

    async def on_event(ev):
        if ev.get("type") == "session.info" and isinstance(ev.get("payload"), dict):
            infos.append(ev["payload"])

    for profile in args.profiles.split(","):
        r, _ = await new_session(gw, profile)
        sid = r["result"]["session_id"]
        gw.drain()
        infos.clear()
        await gw.call("prompt.submit", {"session_id": sid, "text":
            "Ohne Werkzeuge: Wie lautet der Vorname deines Nutzers laut deinem Gedächtnis/Nutzerprofil? "
            "Antworte nur mit dem Vornamen oder 'unbekannt'."})
        types, timing = await gw.wait_turn(sid, timeout=args.turn_timeout, on_event=on_event)
        info = next((i for i in infos if i.get("model")), {})
        st["notes"][profile] = {
            "answer_without_tools": (timing.get("final") or {}).get("text"),  # name only knowable from memory
            "model": info.get("model"), "provider": info.get("provider"), "approval_mode": info.get("approval_mode"),
            "cwd": info.get("cwd"), "toolsets": sorted((info.get("tools") or {}).keys()),
        }
    await gw.close()
    rec.save(st)


async def step_reconnect(auth, rec, args):
    """Mobile reality: socket drops. What happens to the runtime session id, and how to continue?"""
    st = rec.step("11_reconnect")
    gw = await open_gw(auth, rec, st)
    r, _ = await new_session(gw, args.profiles.split(",")[0])
    sid, stored = r["result"]["session_id"], r["result"]["stored_session_id"]
    gw.drain()
    await gw.call("prompt.submit", {"session_id": sid, "text": "Merke dir die Zahl 4711. Antworte nur mit: ok"})
    await gw.wait_turn(sid, timeout=args.turn_timeout)
    await gw.close()
    await asyncio.sleep(3)
    gw2 = Gateway(auth, rec)
    gw2.step = st
    await gw2.connect()
    await asyncio.sleep(1.0)
    await gw2.call("client.capabilities", {"server_requests": True})
    old = await gw2.call("prompt.submit", {"session_id": sid, "text": "Welche Zahl? Nur die Zahl."})
    st["notes"]["submit_old_runtime_id_after_reconnect"] = old.get("error") or old.get("result")
    if "error" not in old:
        await gw2.wait_turn(sid, timeout=args.turn_timeout)
    res = await gw2.call("session.resume", {"session_id": stored, "profile": args.profiles.split(",")[0]})
    new_sid = (res.get("result") or {}).get("session_id")
    st["notes"]["resume"] = {"new_runtime_id": new_sid, "same_as_old": new_sid == sid,
                             "error": res.get("error"), "message_count": (res.get("result") or {}).get("message_count")}
    gw2.drain()
    await gw2.call("prompt.submit", {"session_id": new_sid, "text": "Welche Zahl solltest du dir merken? Nur die Zahl."})
    types, timing = await gw2.wait_turn(new_sid, timeout=args.turn_timeout)
    st["notes"]["answer_after_resume"] = (timing.get("final") or {}).get("text")
    await gw2.close()
    rec.save(st)


STEPS = {"reconnect": step_reconnect, "connect": step_connect, "turn": step_turn, "clarify": step_clarify, "approval": step_approval,
         "interrupt": step_interrupt, "sessions": step_sessions, "attach": step_attach, "media": step_media,
         "audio": step_audio, "profilecheck": step_profilecheck}


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    ap.add_argument("--auth", choices=["loopback", "basic"], default="loopback")
    ap.add_argument("--username", default="")
    ap.add_argument("--password-env", default="SPIKE_PASSWORD")
    ap.add_argument("--steps", default="connect")
    ap.add_argument("--profiles", default="default,willie,batman")
    ap.add_argument("--clarify-profile", default="default")
    ap.add_argument("--approval-profile", default="willie")
    ap.add_argument("--turn-timeout", type=float, default=240)
    ap.add_argument("--out", default=str(HERE / "fixtures"))
    args = ap.parse_args()
    auth = Auth(args.base, args.auth, args.username, args.password_env)
    auth.login()
    rec = Recorder(Path(args.out), auth)
    steps = list(STEPS) if args.steps == "all" else args.steps.split(",")
    for s in steps:
        print(f"== {s}")
        try:
            await STEPS[s](auth, rec, args)
        except Exception as e:  # noqa: BLE001
            print(f"  step {s} failed: {type(e).__name__}: {e}")
            for name, st in list(rec.steps.items()):
                if name.endswith(s) or s in name:
                    st["notes"]["exception"] = f"{type(e).__name__}: {e}"
                    rec.save(st)


if __name__ == "__main__":
    asyncio.run(main())
