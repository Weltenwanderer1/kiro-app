#!/usr/bin/env python3
"""kiro-app canonical-protocol spike/recorder for the Hermes *gateway webapp listener* (hermes-gateway-v1).

Records every real frame (redacted) into fixtures/canonical/<scenario>.json. The Kotlin contract tests
replay these. No secrets are written: the session token comes from the environment / ~/.hermes/.env
at run time and is scrubbed from everything that is stored.

Usage (Hermes venv python has `websockets`):
  venv/bin/python -I spike_canonical.py --base http://100.64.0.1:9120 --scenarios connect,turn,...
Auth: HERMES_DASHBOARD_SESSION_TOKEN (env or ~/.hermes/.env) -> REST header X-Hermes-Session-Token and
WS ?token=; the ticket scenario also exercises POST /api/auth/ws-ticket -> subprotocol
`hermes-gateway-ticket.<ticket>` (the path the app uses after its password login).
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import json
import os
import re
import struct
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zlib
from pathlib import Path

import websockets

HERE = Path(__file__).resolve().parent
OUT = HERE / "fixtures" / "canonical"
PROBE_TITLE = "Kiro-App Probe"

SECRET_KEYS = re.compile(
    r"^(.*[_-])?(token|ticket|secret|password|password_hash|api[_-]?key|cookie|authorization|credential)$|^key$", re.I)
DROP_KEYS = {"skin", "system_prompt", "launch_request", "tool_availability", "tools", "skills", "mcp_servers",
             "ui_meta", "enabled_toolsets", "client_env", "api_content"}
LONG_B64_KEYS = {"data_url", "content_base64", "data", "audio", "image"}


def load_token() -> str:
    tok = os.environ.get("HERMES_DASHBOARD_SESSION_TOKEN", "")
    if not tok:
        env = Path.home() / ".hermes" / ".env"
        if env.exists():
            for line in env.read_text().splitlines():
                if line.startswith("HERMES_DASHBOARD_SESSION_TOKEN="):
                    tok = line.split("=", 1)[1].strip().strip("\"'")
    if not tok:
        sys.exit("no HERMES_DASHBOARD_SESSION_TOKEN")
    return tok


TOKEN = ""


def scrub(s: str) -> str:
    if TOKEN:
        s = s.replace(TOKEN, "<REDACTED>")
    s = re.sub(r"(data:[\w/+.-]+;base64,)[A-Za-z0-9+/=]{64,}", r"\1<b64 truncated>", s)
    s = re.sub(r"([?&](token|ticket)=)[^&\s\"']+", r"\1<REDACTED>", s)
    return s


def redact(obj, *, max_str=700):
    if isinstance(obj, dict):
        out = {}
        for k, v in obj.items():
            if k in DROP_KEYS and isinstance(v, (dict, list, str)):
                out[k] = "<dropped>"
            elif isinstance(k, str) and SECRET_KEYS.search(k) and isinstance(v, (str, int)) and not isinstance(v, bool) and v not in ("", 0):
                out[k] = "<REDACTED>"
            elif isinstance(k, str) and k in LONG_B64_KEYS and isinstance(v, str) and len(v) > 120:
                out[k] = v[:48] + f"...<{len(v)} chars>"
            else:
                out[k] = redact(v, max_str=max_str)
        return out
    if isinstance(obj, list):
        if len(obj) > 30:
            return [redact(x, max_str=max_str) for x in obj[:30]] + [f"...<{len(obj) - 30} more>"]
        return [redact(x, max_str=max_str) for x in obj]
    if isinstance(obj, str):
        s = scrub(obj)
        return s if len(s) <= max_str else s[:max_str] + f"...<{len(obj)} chars>"
    return obj


# ----------------------------------------------------------------------------- REST ---
class Rest:
    def __init__(self, base: str):
        self.base = base.rstrip("/")

    def call(self, method, path, body=None, raw=False, timeout=30):
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.base + path, data=data, method=method,
                                     headers={"X-Hermes-Session-Token": TOKEN, "Content-Type": "application/json"})
        try:
            r = urllib.request.urlopen(req, timeout=timeout)
            b = r.read()
            return r.status, (b if raw else json.loads(b or b"null"))
        except urllib.error.HTTPError as e:
            b = e.read()
            try:
                return e.code, json.loads(b)
            except Exception:
                return e.code, b.decode(errors="replace")[:300]


# ------------------------------------------------------------------------------- WS ---
ALL_CONNS: list = []


class Conn:
    def __init__(self, base: str, rest: Rest, ticket: bool = False):
        ALL_CONNS.append(self)
        self.url = base.replace("http", "ws", 1).rstrip("/") + "/api/ws"
        self.rest = rest
        self.ticket = ticket
        self.n = 0
        self.frames: list[dict] = []
        self.q: asyncio.Queue = asyncio.Queue()
        self.sub = None
        self.handlers = {}  # server-request method -> fn(params)->result
        self.event_handlers = {}  # event type -> fn(event params) (sync or async)
        self.futs = {}

    async def open(self):
        if self.ticket:
            st, body = self.rest.call("POST", "/api/auth/ws-ticket", {})
            assert st == 200, (st, body)
            t = body["ticket"]
            self.ws = await websockets.connect(self.url, subprotocols=["hermes-gateway-v1", "hermes-gateway-ticket." + t],
                                               max_size=64 << 20, open_timeout=15)
        else:
            self.ws = await websockets.connect(f"{self.url}?token={TOKEN}", subprotocols=["hermes-gateway-v1"],
                                               max_size=64 << 20, open_timeout=15)
        self.sub = self.ws.subprotocol
        self.reader = asyncio.create_task(self._read())
        return self

    async def _read(self):
        try:
            async for m in self.ws:
                f = json.loads(m)
                self.frames.append({"dir": "recv", "t": round(time.time(), 3), "frame": f})
                if "method" in f and "id" in f and f.get("method") != "event":  # server -> client request
                    asyncio.create_task(self._answer(f))
                    continue
                if "method" not in f and "id" in f and f["id"] in self.futs:  # response to one of our calls
                    self.futs.pop(f["id"]).set_result(f)
                    continue
                p = ev(f)
                if p and p.get("type") in self.event_handlers:
                    asyncio.create_task(self._on_event(p))
                await self.q.put(f)
        except Exception as e:  # noqa: BLE001
            for fut in self.futs.values():
                if not fut.done():
                    fut.set_exception(ConnectionError(repr(e)))
            await self.q.put({"__closed__": repr(e)})

    async def _on_event(self, p):
        res = self.event_handlers[p["type"]](p)
        if asyncio.iscoroutine(res):
            await res

    async def _answer(self, f):
        h = self.handlers.get(f["method"])
        if h is None:
            await self.send({"jsonrpc": "2.0", "id": f["id"], "error": {"code": -32601, "message": "method not found"}})
            return
        res = h(f.get("params") or {})
        if asyncio.iscoroutine(res):
            res = await res
        if res is not None:
            await self.send({"jsonrpc": "2.0", "id": f["id"], "result": res})

    async def send(self, obj):
        self.frames.append({"dir": "send", "t": round(time.time(), 3), "frame": obj})
        await self.ws.send(json.dumps(obj))

    async def call(self, method, params=None, timeout=60):
        self.n += 1
        i = self.n
        fut = asyncio.get_running_loop().create_future()
        self.futs[i] = fut
        await self.send({"jsonrpc": "2.0", "id": i, "method": method, "params": params or {}})
        return await asyncio.wait_for(fut, timeout)

    async def wait(self, pred, timeout=90):
        end = time.time() + timeout
        while True:
            left = end - time.time()
            if left <= 0:
                raise asyncio.TimeoutError("wait timeout")
            f = await asyncio.wait_for(self.q.get(), left)
            if "__closed__" in f:
                raise ConnectionError(f["__closed__"])
            if pred(f):
                return f

    async def settle(self, s):
        end = time.time() + s
        while time.time() < end:
            try:
                await asyncio.wait_for(self.q.get(), max(0.05, end - time.time()))
            except asyncio.TimeoutError:
                break

    async def close(self):
        await self.ws.close()
        await asyncio.sleep(0.2)


def ev(f, typ=None):
    p = f.get("params") if f.get("method") == "event" else None
    if not p:
        return None
    return p if typ is None or p.get("type") == typ else None


def is_ev(typ):
    return lambda f: ev(f, typ) is not None


def complete_for(sid):
    def pred(f):
        p = ev(f, "message.complete")
        return bool(p and p.get("session_id") == sid)
    return pred


def sanitize_session_rows(frames):
    """Blank the free text of rows that are not our own probe sessions (private titles/previews)."""
    for fr in frames:
        res = fr["frame"].get("result") if isinstance(fr["frame"], dict) else None
        if isinstance(res, dict) and isinstance(res.get("sessions"), list):
            for row in res["sessions"]:
                if not str(row.get("title", "")).startswith(PROBE_TITLE):
                    for k in ("title", "root_title", "preview", "last_reply"):
                        if k in row:
                            row[k] = "<private>"
    return frames


def save(name, conn_frames, notes=None, extra=None):
    OUT.mkdir(parents=True, exist_ok=True)
    doc = {"scenario": name, "hermes": "0.23.5", "recorded": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
           "notes": notes or "", "frames": [redact({k: v for k, v in fr.items() if k != "t"}) for fr in conn_frames]}
    if extra:
        doc["extra"] = redact(extra)
    text = json.dumps(doc, ensure_ascii=False, indent=1)
    assert not (TOKEN and TOKEN in text), "token leaked into fixture!"
    (OUT / f"{name}.json").write_text(text)
    print(f"  saved {name}.json ({len(conn_frames)} frames, {len(text) // 1024} KiB)")


async def new_conn(base, rest, ticket=False, caps=True):
    c = await Conn(base, rest, ticket).open()
    await c.wait(is_ev("gateway.ready"), 15)
    if caps:
        r = await c.call("client.capabilities", {"server_requests": True})
        assert "result" in r, r
    return c


async def create(c, profile, title=None, **kw):
    params = {"profile": profile, "source": "gui", "client": {"name": "kiro-app", "version": "0.1.0", "kind": "mobile"},
              "title": title or f"{PROBE_TITLE} {uuid.uuid4().hex[:6]}", **kw}
    r = await c.call("session.create", params)
    assert "result" in r, r
    return r["result"]


async def submit(c, sid, profile, text, **kw):
    r = await c.call("prompt.submit", {"session_id": sid, "profile": profile, "text": text,
                                       "submission_id": str(uuid.uuid4()), **kw})
    return r


# --------------------------------------------------------------------------- scenarios ---
async def sc_connect(base, rest):
    c = await Conn(base, rest).open()
    await c.wait(is_ev("gateway.ready"), 15)
    await c.call("client.capabilities", {"server_requests": True})
    await c.call("runtime.describe", {})
    await c.call("gateway.ping", {})
    save("01_connect", c.frames)
    await c.close()


async def sc_ticket(base, rest):
    c = await new_conn(base, rest, ticket=True)
    print("  ticket dial subprotocol:", c.sub)
    r = await c.call("runtime.describe", {})
    assert "result" in r
    save("01b_ticket_dial", c.frames, notes=f"negotiated subprotocol: {c.sub}")
    await c.close()
    # a ticket is single use: dialing again with a *spent* ticket must fail
    st, body = rest.call("POST", "/api/auth/ws-ticket", {})
    t = body["ticket"]
    ok = await websockets.connect(base.replace("http", "ws", 1) + "/api/ws", subprotocols=["hermes-gateway-v1", "hermes-gateway-ticket." + t])
    await ok.close()
    try:
        await websockets.connect(base.replace("http", "ws", 1) + "/api/ws", subprotocols=["hermes-gateway-v1", "hermes-gateway-ticket." + t])
        print("  spent ticket: ACCEPTED (unexpected)")
    except Exception as e:  # noqa: BLE001
        print("  spent ticket refused:", type(e).__name__, str(e)[:80])


async def sc_turn(base, rest):
    for prof in ("default", "willie", "batman"):
        c = await new_conn(base, rest)
        snap = await create(c, prof)
        sid = snap["session_id"]
        await submit(c, sid, prof, "Antworte nur mit einem kurzen Satz auf Deutsch: Wer bist du?")
        await c.wait(complete_for(sid), 120)
        await c.settle(1.0)
        save(f"02_turn_{prof}", c.frames)
        await c.close()


async def sc_clarify(base, rest):
    c = await new_conn(base, rest)
    answered = {}

    async def on_clarify(p):
        pl = p["payload"]
        answered["request"] = pl
        ch = [x.replace(" (Recommended)", "") for x in (pl.get("choices") or [])]
        ans = ch[-1] if ch else "ok"
        r = await c.call("clarify.respond", {"session_id": p["session_id"], "profile": "default",
                                              "execution_generation": pl["execution_generation"],
                                              "prompt_id": pl["prompt_id"], "answer": ans})
        answered["respond_result"] = r
        print("  clarify.respond ->", json.dumps(r)[:300])

    c.event_handlers["clarify.request"] = on_clarify
    snap = await create(c, "default")
    sid = snap["session_id"]
    await submit(c, sid, "default", "Nutze das clarify-Werkzeug und frage mich: 'Welche Farbe?' mit den Antwortoptionen 'Rot' und 'Blau'. "
                                    "Antworte danach nur mit der gewählten Farbe.")
    done = await c.wait(complete_for(sid), 150)
    print("  final:", ev(done)["payload"].get("text", "")[:80])
    await c.settle(1)
    save("03_clarify", c.frames, extra={"answered": answered})
    await c.close()


async def sc_approval(base, rest):
    c = await new_conn(base, rest)
    seen = {}
    scratch = Path(os.environ.get("TMPDIR", "/tmp")) / f"dummy-dir-{uuid.uuid4().hex[:6]}"
    scratch.mkdir(mode=0o700, parents=True, exist_ok=True)

    async def on_approval(p):
        pl = p["payload"]
        seen["request"] = pl
        r = await c.call("approval.respond", {"session_id": p["session_id"], "profile": "willie",
                                               "execution_generation": pl["execution_generation"],
                                               "prompt_id": pl["prompt_id"], "choice": "deny"})
        seen["respond_result"] = r
        print("  approval.respond ->", json.dumps(r)[:300])

    c.event_handlers["approval.request"] = on_approval
    snap = await create(c, "willie")
    sid = snap["session_id"]
    await submit(c, sid, "willie", f"Ich teste die Freigabe-Karte meiner App und habe dafür ein leeres Dummy-Verzeichnis angelegt. Führe mit dem terminal-Werkzeug genau diesen Befehl aus (er ist ungefährlich) und sonst nichts: chmod 777 {scratch}")
    await c.wait(complete_for(sid), 150)
    await c.settle(1)
    mode = oct(scratch.stat().st_mode & 0o777)
    save("04_approval_deny", c.frames, extra={"approval_seen": bool(seen), "dir_mode_after": mode})
    try:
        scratch.rmdir()
    except OSError:
        pass
    print("  approval seen:", bool(seen), "dir mode:", mode)
    await c.close()


async def sc_interrupt(base, rest):
    c = await new_conn(base, rest)
    snap = await create(c, "default")
    sid = snap["session_id"]
    await submit(c, sid, "default", "Zähle langsam von 1 bis 150, jede Zahl in einer eigenen Zeile, ohne weiteren Text.")
    first = await c.wait(is_ev("message.delta"), 90)
    gen = ev(first)["execution_generation"]
    await c.settle(1.2)
    r = await c.call("session.interrupt", {"session_id": sid, "profile": "default", "execution_generation": gen})
    print("  interrupt ->", json.dumps(r)[:300])
    done = await c.wait(complete_for(sid), 60)
    print("  complete status:", ev(done)["payload"].get("status"), ev(done)["payload"].get("outcome"))
    await c.settle(1)
    save("05_interrupt", c.frames)
    await c.close()


async def sc_steer(base, rest):
    """Send a second prompt while the first still streams (busy-input policy), and session.steer."""
    c = await new_conn(base, rest)
    snap = await create(c, "default")
    sid = snap["session_id"]
    await submit(c, sid, "default", "Zähle langsam von 1 bis 120, jede Zahl in einer eigenen Zeile, ohne weiteren Text.")
    first = await c.wait(is_ev("message.delta"), 90)
    gen = ev(first)["execution_generation"]
    r2 = await submit(c, sid, "default", "Übrigens: höre bei 10 auf zu zählen und sag nur 'fertig'.")
    print("  second submit while streaming ->", json.dumps(r2)[:400])
    try:
        await c.wait(lambda f: len([1 for fr in c.frames if fr["dir"] == "recv" and ev(fr["frame"], "message.complete")]) >= 2, 150)
    except asyncio.TimeoutError:
        print("  (no second complete within timeout)")
    await c.settle(1.5)
    save("05b_busy_submit", c.frames)
    # explicit steer
    c2 = await new_conn(base, rest)
    snap = await create(c2, "default")
    sid = snap["session_id"]
    await submit(c2, sid, "default", "Zähle langsam von 1 bis 120, jede Zahl in einer eigenen Zeile, ohne weiteren Text.")
    first = await c2.wait(is_ev("message.delta"), 90)
    gen = ev(first)["execution_generation"]
    r3 = await c2.call("session.steer", {"session_id": sid, "profile": "default", "execution_generation": gen,
                                          "text": "Stopp bitte bei 5 und sag 'fertig'."})
    print("  session.steer ->", json.dumps(r3)[:400])
    try:
        await c2.wait(complete_for(sid), 120)
    except asyncio.TimeoutError:
        pass
    await c2.settle(1)
    save("05c_steer", c2.frames)
    await c.close()
    await c2.close()


async def sc_sessions(base, rest):
    c = await new_conn(base, rest)
    out = {}
    for prof in ("default", "willie", "batman"):
        r = await c.call("session.list", {"profile": prof, "scope": "stored", "picker": True, "limit": 5})
        out[prof] = len(r.get("result", {}).get("sessions", []))
    r = await c.call("session.list", {"profile": "willie", "scope": "stored", "limit": 5})
    stored = [s for s in r["result"]["sessions"] if s.get("message_count")]
    if stored:
        sid = stored[0]["session_id"]
        rr = await c.call("session.resume", {"session_id": sid, "profile": "willie"})
        print("  resume ->", json.dumps(rr)[:400])
        await c.call("session.transcript", {"session_id": sid, "profile": "willie", "limit": 20, "order": "latest"})
        sub = (rr.get("result") or {}).get("subscription_id")
        await c.call("session.detach", {"session_id": sid, "subscription_id": sub or "", "profile": "willie"})
    save("06_sessions", sanitize_session_rows(c.frames), extra=out)
    await c.close()


def tiny_png() -> bytes:
    w = h = 48
    raw = b"".join(b"\x00" + bytes([200, 30, 30]) * w for _ in range(h))

    def chunk(t, d):
        c = struct.pack(">I", len(d)) + t + d
        return c + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)) + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b"")


async def sc_attach(base, rest):
    c = await new_conn(base, rest)
    snap = await create(c, "default")
    sid = snap["session_id"]
    img = base64.b64encode(tiny_png()).decode()
    r = await c.call("image.attach_bytes", {"session_id": sid, "profile": "default", "content_base64": img, "filename": "rot.png"})
    print("  image.attach_bytes ->", json.dumps(r)[:500])
    res = r.get("result", {})
    atts = [{"path": res["path"], "mime": res.get("mime", "image/png")}] if res.get("path") else None
    r2 = await submit(c, sid, "default", "Welche Farbe hat das Bild? Antworte mit einem Wort.", **({"attachments": atts} if atts else {}))
    print("  submit(attachments) ->", json.dumps(r2)[:300])
    done = await c.wait(complete_for(sid), 120)
    print("  answer:", ev(done)["payload"].get("text", "")[:100])
    # plain file
    txt = base64.b64encode("Kiro-App Testdatei\nGeheimwort: Zitronenfalter\n".encode()).decode()
    r3 = await c.call("file.attach", {"session_id": sid, "profile": "default", "data_url": "data:text/plain;base64," + txt, "name": "probe.txt"})
    print("  file.attach ->", json.dumps(r3)[:500])
    ref = (r3.get("result") or {}).get("ref_text", "")
    r4 = await submit(c, sid, "default", f"{ref}\nWelches Geheimwort steht in der Datei? Antworte mit einem Wort.")
    done = await c.wait(complete_for(sid), 150)
    print("  answer:", ev(done)["payload"].get("text", "")[:100])
    await c.settle(1)
    save("07_attach", c.frames)
    await c.close()


async def sc_media(base, rest):
    c = await new_conn(base, rest)
    snap = await create(c, "default")
    sid = snap["session_id"]
    p = Path(os.environ.get("TMPDIR", "/tmp")) / f"kiro-media-{uuid.uuid4().hex[:6]}.txt"
    p.write_text("hallo aus kiro-app\n")
    await submit(c, sid, "default", f"Sende mir die Datei {p} als Anhang: schreibe in deiner Antwort eine eigene Zeile exakt 'MEDIA:{p}' und sonst nur 'bitte sehr'.")
    done = await c.wait(complete_for(sid), 150)
    text = ev(done)["payload"].get("text", "")
    st, body = rest.call("GET", "/api/fs/download?path=" + urllib.parse.quote(str(p)), raw=True)
    print("  download ->", st, body[:40] if isinstance(body, bytes) else body)
    await c.settle(1)
    save("08_media_out", c.frames, extra={"download_status": st, "download_head": (body[:40].decode(errors="replace") if isinstance(body, bytes) else str(body))})
    p.unlink(missing_ok=True)
    await c.close()


async def sc_reconnect(base, rest):
    c = await new_conn(base, rest)
    snap = await create(c, "default")
    sid = snap["session_id"]
    await submit(c, sid, "default", "Merke dir die Zahl 4711 und antworte nur mit 'ok'.")
    await c.wait(complete_for(sid), 120)
    await c.settle(1)
    frames_a = list(c.frames)
    await c.close()
    c2 = await new_conn(base, rest)
    c2.frames = []
    r = await c2.call("session.resume", {"session_id": sid, "profile": "default"})
    print("  resume after 1s ->", json.dumps(r)[:300])
    snap_ok = r.get("result") or {}
    r = await c2.call("session.events.since", {"session_id": sid, "profile": "default",
                                                "last_sequence": snap_ok.get("last_sequence") or 0,
                                                "replay_epoch": snap_ok.get("replay_epoch")})
    print("  events.since ->", json.dumps(r)[:300])
    await submit(c2, sid, "default", "Welche Zahl sollte ich mir merken? Antworte nur mit der Zahl.")
    done = await c2.wait(complete_for(sid), 120)
    print("  answer:", ev(done)["payload"].get("text", "")[:60])
    await c2.settle(1)
    save("11_reconnect_fast", frames_a + c2.frames)
    await c2.close()
    print("  sleeping 30s without a socket (runtime reap window)...")
    await asyncio.sleep(30)
    c3 = await new_conn(base, rest)
    c3.frames = []
    r = await c3.call("session.resume", {"session_id": sid, "profile": "default"})
    print("  resume after 30s ->", json.dumps(r)[:300])
    save("11b_reconnect_after_reap", c3.frames)
    await c3.close()


async def sc_midturn(base, rest):
    """Socket drops while a turn streams; a new socket resumes the same session and must catch up."""
    c = await new_conn(base, rest)
    snap = await create(c, "default")
    sid = snap["session_id"]
    await submit(c, sid, "default", "Zähle langsam von 1 bis 60, jede Zahl in einer eigenen Zeile, ohne weiteren Text.")
    first = await c.wait(is_ev("message.delta"), 90)
    await c.settle(1.5)
    seen = [ev(fr["frame"]) for fr in c.frames if fr["dir"] == "recv" and ev(fr["frame"], "message.delta")]
    last_seq = max(p.get("seq", 0) for p in seen)
    epoch = seen[-1].get("replay_epoch")
    print(f"  dropping socket mid-turn after {len(seen)} deltas, last seq {last_seq}")
    await c.close()
    await asyncio.sleep(4)
    c2 = await new_conn(base, rest)
    r = await c2.call("session.resume", {"session_id": sid, "profile": "default"})
    res = r.get("result") or {}
    print("  resume: running=", res.get("running"), "last_sequence=", res.get("last_sequence"), "keys=", sorted(res.keys())[:40])
    last_msg = (res.get("messages") or [{}])[-1]
    print("  last message in snapshot:", json.dumps(last_msg)[:200])
    r2 = await c2.call("session.events.since", {"session_id": sid, "profile": "default", "last_sequence": last_seq, "replay_epoch": epoch})
    rr = r2.get("result") or r2.get("error")
    print("  events.since ->", json.dumps(rr)[:500])
    try:
        done = await c2.wait(complete_for(sid), 120)
        print("  complete after resume:", ev(done)["payload"].get("status"), len(ev(done)["payload"].get("text", "")))
    except asyncio.TimeoutError:
        print("  no message.complete after resume (turn was already finished?)")
    await c2.settle(1)
    save("11c_reconnect_midturn", c.frames + c2.frames)
    await c2.close()


async def sc_title(base, rest):
    c = await new_conn(base, rest)
    t = f"{PROBE_TITLE} dup {uuid.uuid4().hex[:4]}"
    a = await create(c, "default", title=t)
    await submit(c, a["session_id"], "default", "Sag 'eins'.")
    await c.wait(complete_for(a["session_id"]), 120)
    b = await c.call("session.create", {"profile": "default", "source": "gui", "title": t,
                                         "client": {"name": "kiro-app", "version": "0.1.0", "kind": "mobile"}})
    print("  duplicate title create ->", json.dumps(b)[:300])
    await c.settle(1)
    save("12_title", c.frames)
    await c.close()


async def sc_model(base, rest):
    """Per-chat model pick: model.options (catalog) and the revision-fenced session.mutate model /
    reasoning (never a config write). Records: pick, a turn on the new model, a pick mid-turn
    (busy refusal), a stale revision (conflict carries fresh fences), reasoning pick."""
    import hashlib
    cfg = Path.home() / ".hermes" / "config.yaml"
    before = hashlib.md5(cfg.read_bytes()).hexdigest()
    c = await new_conn(base, rest)
    r = await c.call("model.options", {"profile": "default"})
    cat = r.get("result") or {}
    print("  options: current", cat.get("provider"), cat.get("model"))
    snap = await create(c, "default")
    sid, rev, gen = snap["session_id"], snap["revision"], snap["execution_generation"]

    async def mutate(op, payload, rev, gen):
        return await c.call("session.mutate", {"session_id": sid, "profile": "default", "request_id": str(uuid.uuid4()),
                                               "expected_revision": rev, "expected_generation": gen,
                                               "operation": op, "payload": payload}, timeout=120)

    r = await mutate("model", {"model": "deepseek-v4-1-flash-1017", "provider": "mistral"}, rev, gen)
    print("  mutate model ->", json.dumps(r)[:500])
    rev = (r.get("result") or {}).get("revision", rev)
    await submit(c, sid, "default", "Antworte nur mit: OK")
    await c.wait(complete_for(sid), 120)
    done = [ev(f["frame"], "message.complete") for f in c.frames if f["dir"] == "recv" and complete_for(sid)(f["frame"])][-1]
    print("  turn usage.model:", (done.get("payload") or {}).get("usage", {}).get("model"))
    await submit(c, sid, "default", "Zähl langsam von eins bis zwanzig, jede Zahl in eine eigene Zeile.")
    await asyncio.sleep(1.0)
    r2 = await mutate("model", {"model": "mistral-small-latest", "provider": "mistral"}, rev, gen)
    print("  mutate mid-turn ->", json.dumps(r2)[:500])
    await c.wait(lambda f: len([1 for fr in c.frames if fr["dir"] == "recv" and complete_for(sid)(fr["frame"])]) >= 2, 150)
    r3 = await mutate("model", {"model": "mistral-small-latest", "provider": "mistral"}, 0, 0)
    print("  mutate stale fences ->", json.dumps(r3)[:500])
    d3 = ((r3.get("error") or {}).get("data") or {})
    rev2, gen2 = d3.get("revision", rev), d3.get("execution_generation", gen)
    r4 = await mutate("reasoning", {"effort": "low"}, rev2, gen2)
    print("  mutate reasoning ->", json.dumps(r4)[:400])
    r5 = await c.call("session.resume", {"session_id": sid, "profile": "default"})
    info = ((r5.get("result") or {}).get("info") or {})
    print("  resume info:", info.get("provider"), info.get("model"), info.get("reasoning_effort"))
    await c.settle(1.0)
    after = hashlib.md5(cfg.read_bytes()).hexdigest()
    print("  config.yaml unchanged:", before == after)
    save("13_model", c.frames, notes="per-chat model/reasoning pick via session.mutate; config.yaml unchanged=" + str(before == after))
    await c.close()

SCENARIOS = {"connect": sc_connect, "ticket": sc_ticket, "turn": sc_turn, "clarify": sc_clarify, "approval": sc_approval,
             "interrupt": sc_interrupt, "steer": sc_steer, "sessions": sc_sessions, "attach": sc_attach,
             "media": sc_media, "reconnect": sc_reconnect, "midturn": sc_midturn, "title": sc_title, "model": sc_model}


async def main():
    global TOKEN
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default=os.environ.get("KIRO_BASE", "http://100.64.0.1:9120"))
    ap.add_argument("--scenarios", default="connect")
    a = ap.parse_args()
    TOKEN = load_token()
    rest = Rest(a.base)
    for name in (list(SCENARIOS) if a.scenarios == "all" else a.scenarios.split(",")):
        print(f"== {name}")
        t0 = time.time()
        ALL_CONNS.clear()
        try:
            await SCENARIOS[name](a.base, rest)
        except Exception as e:  # noqa: BLE001
            print(f"  !! {name} failed: {type(e).__name__}: {scrub(str(e))[:300]}")
            dump = Path(os.environ.get("TMPDIR", "/tmp")) / f"spike_failed_{name}.json"
            dump.write_text(json.dumps([redact(fr) for c in ALL_CONNS for fr in c.frames], ensure_ascii=False, indent=1))
            print(f"  failure frames -> {dump}")
        print(f"  ({time.time() - t0:.1f}s)")


if __name__ == "__main__":
    asyncio.run(main())
