#!/usr/bin/env python3
"""kiro-app 0.9 probe: does \"Denken aus\" (reasoning effort `none`) arrive, and what does it save before the first token?

Own probe sessions only (title prefix \"Kiro-App Probe\"), deleted afterwards. Model and depth go through session.mutate
(never config.set); config.yaml is checked to be unchanged. Per run: a fresh session, model + effort mutate, ONE short
turn. Efforts are interleaved (low, none, low, none ...) so server drift hits both the same. Records, in seconds since
the submit: first event of any type, first thinking/reasoning delta (if any), first answer token, complete, plus a count
of every event type and the effort the session reports back.

    ~/.hermes/hermes-agent/venv/bin/python -I spike/probe_thinking.py --runs 3 --efforts low,none --out /path/result.json
"""
import argparse
import asyncio
import hashlib
import json
import statistics
import sys
import time
import uuid
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import spike_canonical as sc  # noqa: E402
from probe_latency import new_session  # noqa: E402

Q = "Nenne mir zwei Vorteile von Haferflocken zum Frühstück. Antworte in zwei kurzen Sätzen, ohne Werkzeuge."


async def one(base, rest, model, provider, effort, q=Q):
    c = await sc.new_conn(base, rest)
    sid, setup = await new_session(c, model, provider, effort)
    # What the server reports back for this session (does the value arrive?).
    rs = await c.call("session.resume", {"session_id": sid, "profile": "default"})
    res = rs.get("result") or {}
    info = res.get("info") or res.get("status") or {}
    seen = len(c.frames)
    r = await sc.submit(c, sid, "default", q, voice_turn=True)
    assert "result" in r, r
    sub = next(f["t"] for f in reversed(c.frames) if f["dir"] == "send" and f["frame"].get("method") == "prompt.submit")
    counts, first, first_thinking, first_token, complete, answer = {}, None, None, None, None, ""
    think_text, usage = [], {}
    deadline = time.time() + 120
    while time.time() < deadline and complete is None:
        for fr in [f for f in c.frames[seen:] if f["dir"] == "recv"]:
            e = sc.ev(fr["frame"])
            if not e or e.get("session_id") not in (sid, None, ""):
                continue
            ty, p, at = e.get("type"), e.get("payload") or {}, fr["t"] - sub
            counts[ty] = counts.get(ty, 0) + 1
            first = at if first is None else first
            if ty == "session.usage":
                usage = {k: v for k, v in p.items() if "reason" in k or k in ("output", "total")}
            if "thinking" in ty or "reasoning" in ty:
                think_text.append(f"{ty}: {str(p.get('text'))[:60]}")
                first_thinking = at if first_thinking is None else first_thinking
            if ty == "message.delta" and p.get("text"):
                first_token = at if first_token is None else first_token
                answer += p["text"]
            if ty == "message.complete":
                complete = at
        seen = len(c.frames)
        await asyncio.sleep(0.01)
    await c.close()
    return sid, {"effort_set": effort, "setup": {k: round(v, 2) for k, v in setup.items()},
                 "reported": {k: v for k, v in info.items() if "model" in k or "reason" in k or "effort" in k},
                 "first_event": first, "first_thinking": first_thinking, "first_token": first_token, "complete": complete,
                 "event_counts": counts, "thinking_text": think_text[:4], "usage": usage, "answer": answer[:80]}


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:9120")
    ap.add_argument("--model", default="claude-haiku-5-5[1m]")
    ap.add_argument("--provider", default="claude-subscription-directsdk-experimental")
    ap.add_argument("--efforts", default="low,none")
    ap.add_argument("--runs", type=int, default=3)
    ap.add_argument("--q", default=Q)
    ap.add_argument("--out", default="")
    a = ap.parse_args()
    sc.TOKEN = sc.load_token()
    rest = sc.Rest(a.base)
    cfg = Path.home() / ".hermes" / "config.yaml"
    before = hashlib.md5(cfg.read_bytes()).hexdigest()
    efforts = a.efforts.split(",")
    out = {"model": a.model, "runs": []}
    created = []
    try:
        for i in range(a.runs):
            for e in efforts:
                sid, m = await one(a.base, rest, a.model, a.provider, e, a.q)
                created.append(sid)
                m["run"] = i + 1
                out["runs"].append(m)
                print(json.dumps({k: m[k] for k in ("effort_set", "run", "first_thinking", "first_token", "complete", "reported")}, ensure_ascii=False), flush=True)
    finally:
        try:
            c = await sc.new_conn(a.base, rest)
            for sid in created:
                rs = await c.call("session.resume", {"session_id": sid, "profile": "default"})
                res = rs.get("result") or {}
                r = await c.call("session.mutate", {"session_id": res.get("session_id", sid), "profile": "default", "request_id": str(uuid.uuid4()),
                                                    "expected_revision": res.get("revision", 0), "expected_generation": res.get("execution_generation", 0),
                                                    "operation": "delete", "payload": {}})
                out.setdefault("deleted", []).append({"sid_prefix": sid[:6], "ok": "result" in r})
            await c.close()
        except Exception as ex:  # noqa: BLE001
            out["delete_error"] = repr(ex)
    out["config_unchanged"] = before == hashlib.md5(cfg.read_bytes()).hexdigest()
    for e in efforts:
        rows = [r for r in out["runs"] if r["effort_set"] == e and r["first_token"] is not None]
        out.setdefault("summary", {})[e] = {
            "n": len(rows),
            "first_token_s": [round(r["first_token"], 2) for r in rows],
            "first_token_mean": round(statistics.mean(r["first_token"] for r in rows), 2) if rows else None,
            "model_reasoning_events": [sum(v for k, v in r["event_counts"].items() if k == "reasoning.delta") for r in rows],
            "thinking_events": [sum(v for k, v in r["event_counts"].items() if "thinking" in k or "reasoning" in k) for r in rows],
        }
    text = json.dumps(out, ensure_ascii=False, indent=1)
    assert not (sc.TOKEN and sc.TOKEN in text)
    print(text)
    if a.out:
        Path(a.out).write_text(text)


if __name__ == "__main__":
    asyncio.run(main())
