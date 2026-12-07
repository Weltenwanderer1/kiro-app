#!/usr/bin/env python3
"""kiro-app 0.9 latency probe: where does the time between "prompt.submit" and "first sound" go?

Own probe sessions only (title prefix "Kiro-App Probe"), deleted afterwards; the model of each probe session is set with
session.mutate (never config.set), config.yaml is checked to be unchanged. The session token is read from ~/.hermes/.env at
run time and never printed.

Per turn it records (all in seconds since the submit was sent, one clock on this machine):
  ack          prompt.submit answered (admission)
  first_event  first event of this session after the submit (any type)
  first_token  first message.delta with text
  sentence     the moment the app would hand the first complete sentence to the speech stream (terminator + whitespace)
  dial         time the speech socket took to open (POST ws-ticket + WebSocket handshake), cold or pre-warmed
  first_audio  first PCM frame of the speech stream
  complete     message.complete

    ~/.hermes/hermes-agent/venv/bin/python -I spike/probe_latency.py --base http://127.0.0.1:9120 \
        --model claude-haiku-5-5 --provider claude-subscription-directsdk-experimental --filler-kb 250 --out /path/result.json
"""
import argparse
import asyncio
import hashlib
import json
import re
import sys
import time
import uuid
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import spike_canonical as sc  # noqa: E402
import websockets  # noqa: E402

SENTENCE_END = re.compile(r"[.!?…:;]\s")


async def dial_speak(base, rest):
    t = time.perf_counter()
    st, body = rest.call("POST", "/api/auth/ws-ticket", {})
    assert st == 200, (st, body)
    t_ticket = time.perf_counter() - t
    url = base.replace("http", "ws", 1).rstrip("/") + "/api/audio/speak-stream"
    ws = await websockets.connect(url, subprotocols=["hermes-gateway-v1", "hermes-gateway-ticket." + body["ticket"]])
    return ws, t_ticket, time.perf_counter() - t


async def pick(c, sid, rev, gen, operation, payload):
    t = time.perf_counter()
    r = await c.call("session.mutate", {"session_id": sid, "profile": "default", "request_id": str(uuid.uuid4()),
                                        "expected_revision": rev, "expected_generation": gen,
                                        "operation": operation, "payload": payload}, timeout=120)
    assert "result" in r, r
    res = r["result"]
    return res, time.perf_counter() - t


async def new_session(c, model, provider, effort):
    t = time.perf_counter()
    snap = await sc.create(c, "default", title=f"{sc.PROBE_TITLE} Latenz {uuid.uuid4().hex[:4]}")
    t_create = time.perf_counter() - t
    sid, rev, gen = snap["session_id"], snap["revision"], snap["execution_generation"]
    res, t_model = await pick(c, sid, rev, gen, "model", {"model": model, "provider": provider})
    rev = res.get("revision", rev + 1); gen = res.get("execution_generation", gen)
    res2, t_eff = await pick(c, sid, rev, gen, "reasoning", {"effort": effort})
    return sid, {"session.create": t_create, "mutate model": t_model, "mutate effort": t_eff}


async def turn(c, base, rest, sid, text, label, warm_dial):
    """One spoken turn. [warm_dial]: open the speech socket right at the submit (pre-warm) instead of at the first sentence."""
    seen = len(c.frames)
    m = {"label": label}
    ws = None
    dial = None
    t0 = time.perf_counter()
    if warm_dial:
        ws, t_ticket, dial = await dial_speak(base, rest)
        m["dial_prewarm_ticket"] = t_ticket
        m["dial_prewarm"] = dial
        t0 = time.perf_counter()  # the clock starts at the submit, as the dial was done in the background before
    r = await sc.submit(c, sid, "default", text, voice_turn=True)
    assert "result" in r, r
    m["ack"] = time.perf_counter() - t0

    answer = ""
    sentence_at = None
    first_audio = None
    first_audio_task = None
    events = {}
    deadline = time.time() + 180
    done = False

    async def audio_reader(sock):
        nonlocal first_audio
        while True:
            mm = await sock.recv()
            if isinstance(mm, bytes):
                first_audio = time.perf_counter() - t0
                return

    while time.time() < deadline and not done:
        frames = [f for f in c.frames[seen:] if f["dir"] == "recv"]
        seen = len(c.frames)
        for fr in frames:
            e = sc.ev(fr["frame"])
            if not e or e.get("session_id") not in (sid, None, ""):
                continue
            ty = e.get("type")
            # use arrival time of the frame (recorded by the reader task) relative to t0 would be skewed by polling: use the stamp
            at = fr["t"]
            events.setdefault(ty, at)
            p = e.get("payload") or {}
            if ty == "message.delta" and p.get("text"):
                if "first_token_abs" not in m:
                    m["first_token_abs"] = at
                answer += p["text"]
                if sentence_at is None and SENTENCE_END.search(answer):
                    sentence_at = at
                    m["sentence_abs"] = at
                    if ws is None:
                        ws, t_ticket, dial = await dial_speak(base, rest)
                        m["dial_cold_ticket"] = t_ticket
                        m["dial_cold"] = dial
                    await ws.send(json.dumps({"text": answer}))
                    first_audio_task = asyncio.create_task(audio_reader(ws))
                    sent_at = time.perf_counter() - t0
                    m["text_sent_to_speech"] = sent_at
            if ty == "message.complete":
                m["complete_abs"] = at
                m["usage_model"] = (p.get("usage") or {}).get("model")
                done = True
        await asyncio.sleep(0.01)

    if ws is not None:
        if sentence_at is None:  # a one-sentence answer without trailing whitespace: speak it at the end
            await ws.send(json.dumps({"text": answer}))
            first_audio_task = asyncio.create_task(audio_reader(ws))
        await ws.send(json.dumps({"done": True}))
        if first_audio_task:
            try:
                await asyncio.wait_for(first_audio_task, 30)
            except asyncio.TimeoutError:
                pass
        await ws.close()

    # The frame stamps use time.time(); convert to "since submit" with the wall-clock moment of the submit frame.
    sub = next(f["t"] for f in c.frames if f["dir"] == "send" and f["frame"].get("method") == "prompt.submit"
               and f["frame"]["params"]["session_id"] == sid and f["frame"]["params"]["text"] == text)
    for k in ("first_token", "sentence", "complete"):
        if f"{k}_abs" in m:
            m[k] = m.pop(f"{k}_abs") - sub
    m["events_first_seen"] = {k: round(v - sub, 3) for k, v in sorted(events.items(), key=lambda kv: kv[1])}
    if first_audio is not None:
        m["first_audio"] = first_audio
    m["answer_chars"] = len(answer)
    m["answer"] = answer[:140]
    return m


def filler(kb):
    root = Path.home() / ".hermes" / "hermes-agent"
    out, size = [], 0
    for p in sorted(root.glob("**/*.md")):
        if "node_modules" in p.parts or ".git" in p.parts:
            continue
        try:
            t = p.read_text(errors="replace")
        except OSError:
            continue
        out.append(f"\n## {p.name}\n{t}")
        size += len(t)
        if size >= kb * 1024:
            break
    return "".join(out)[: kb * 1024]


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:9120")
    ap.add_argument("--model", default="claude-haiku-5-5")
    ap.add_argument("--provider", default="claude-subscription-directsdk-experimental")
    ap.add_argument("--effort", default="low")
    ap.add_argument("--filler-kb", type=int, default=250)
    ap.add_argument("--only", default="fresh,long")
    ap.add_argument("--out", default="")
    a = ap.parse_args()
    sc.TOKEN = sc.load_token()
    rest = sc.Rest(a.base)
    cfg = Path.home() / ".hermes" / "config.yaml"
    before = hashlib.md5(cfg.read_bytes()).hexdigest()
    results = {"model": a.model, "effort": a.effort, "runs": []}
    created = []
    q = "Nenne mir zwei Vorteile von Haferflocken zum Frühstück. Antworte in zwei kurzen Sätzen, ohne Werkzeuge."

    try:
        if "fresh" in a.only:
            c = await sc.new_conn(a.base, rest)
            sid, setup = await new_session(c, a.model, a.provider, a.effort)
            created.append(sid)
            r1 = await turn(c, a.base, rest, sid, q + " (1)", "fresh, 1. Turn, Sprechsocket erst beim 1. Satz", warm_dial=False)
            r1["setup"] = setup
            r2 = await turn(c, a.base, rest, sid, q + " (2)", "fresh, 2. Turn, Sprechsocket vorgewärmt", warm_dial=True)
            r3 = await turn(c, a.base, rest, sid, q + " (3)", "fresh, 3. Turn, Sprechsocket erst beim 1. Satz", warm_dial=False)
            results["runs"] += [r1, r2, r3]
            await c.close()
        if "long" in a.only:
            c = await sc.new_conn(a.base, rest)
            sid, setup = await new_session(c, a.model, a.provider, a.effort)
            created.append(sid)
            text = "Lies diesen langen Text nur und antworte danach mit dem einen Wort ok. Fragen kommen später.\n" + filler(a.filler_kb)
            r0 = await turn(c, a.base, rest, sid, text, f"long, Füller {a.filler_kb} KB (Kontext ohne Cache)", warm_dial=False)
            r0["setup"] = setup
            r0["answer"] = r0.get("answer", "")[:40]
            r1 = await turn(c, a.base, rest, sid, q + " (L1)", "long, danach kurze Frage (Cache warm), Sprechsocket erst beim 1. Satz", warm_dial=False)
            r2 = await turn(c, a.base, rest, sid, q + " (L2)", "long, nochmal, Sprechsocket vorgewärmt", warm_dial=True)
            results["runs"] += [r0, r1, r2]
            await c.close()
    finally:
        # delete the probe sessions
        try:
            c = await sc.new_conn(a.base, rest)
            for sid in created:
                rs = await c.call("session.resume", {"session_id": sid, "profile": "default"})
                res = rs.get("result") or {}
                r = await c.call("session.mutate", {"session_id": res.get("session_id", sid), "profile": "default", "request_id": str(uuid.uuid4()),
                                                    "expected_revision": res.get("revision", 0), "expected_generation": res.get("execution_generation", 0),
                                                    "operation": "delete", "payload": {}})
                results.setdefault("deleted", []).append({"sid_prefix": sid[:6], "ok": "result" in r, "detail": str(r.get("error"))[:200] if "error" in r else ""})
            await c.close()
        except Exception as e:  # noqa: BLE001
            results["delete_error"] = repr(e)
    results["config_unchanged"] = before == hashlib.md5(cfg.read_bytes()).hexdigest()
    text = json.dumps(results, ensure_ascii=False, indent=1)
    assert not (sc.TOKEN and sc.TOKEN in text)
    print(text)
    if a.out:
        Path(a.out).write_text(text)


if __name__ == "__main__":
    asyncio.run(main())
