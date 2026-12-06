#!/usr/bin/env python3
"""kiro-app 0.7.2 probe for `/queue`: `prompt.submit` with `queued: true` while a turn runs.

Own probe session only, Mistral model (per-chat pick), deleted at the end. Never touches a real chat.
Writes fixtures/canonical/23_queue_submit.json (redacted by spike_canonical).

Usage: ~/.hermes/hermes-agent/venv/bin/python probe_queue.py --base http://100.89.227.22:9120
"""
from __future__ import annotations

import argparse
import asyncio
import json
import uuid

import spike_canonical as sc
from spike_slash import only_rpc

PROFILE = "default"


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    a = ap.parse_args()
    sc.TOKEN = sc.load_token()
    rest = sc.Rest(a.base)
    c = await sc.new_conn(a.base, rest, ticket=True)
    snap = await sc.create(c, PROFILE, title=f"{sc.PROBE_TITLE} queue {uuid.uuid4().hex[:4]}")
    sid, rev, gen = snap["session_id"], snap["revision"], snap["execution_generation"]
    print("created", sid[:14])
    try:
        r = await c.call("session.mutate", {"session_id": sid, "profile": PROFILE, "request_id": str(uuid.uuid4()),
                                            "expected_revision": rev, "expected_generation": gen, "operation": "model",
                                            "payload": {"model": "mistral-small-latest", "provider": "mistral"}}, timeout=120)
        print("model pick ->", json.dumps(r.get("result") or r.get("error"))[:200])
        r1 = await sc.submit(c, sid, PROFILE, "Zähle langsam von 1 bis 40, jede Zahl in einer eigenen Zeile, ohne weiteren Text.")
        print("first submit ->", json.dumps(r1.get("result") or r1.get("error"))[:200])
        await c.wait(sc.is_ev("message.delta"), 90)
        r2 = await sc.submit(c, sid, PROFILE, "Antworte nur mit dem Wort: QUEUEPROBE", queued=True)
        print("queued submit while running ->", json.dumps(r2.get("result") or r2.get("error"))[:300])
        try:
            await c.wait(lambda f: len([1 for fr in c.frames if fr["dir"] == "recv" and sc.complete_for(sid)(fr["frame"])]) >= 2, 150)
        except asyncio.TimeoutError:
            print("(no second complete within timeout)")
        await c.settle(1.5)
        completes = [sc.ev(fr["frame"], "message.complete") for fr in c.frames if fr["dir"] == "recv" and sc.complete_for(sid)(fr["frame"])]
        for i, d in enumerate(completes):
            p = (d or {}).get("payload") or {}
            print(f"complete {i}: status={p.get('status')} len={len(p.get('text', ''))} tail={p.get('text', '')[-30:]!r}")
        # Idle session: the same flag must simply run the prompt.
        r3 = await sc.submit(c, sid, PROFILE, "Antworte nur mit dem Wort: IDLEPROBE", queued=True)
        print("queued submit while idle ->", json.dumps(r3.get("result") or r3.get("error"))[:300])
        await c.wait(lambda f: len([1 for fr in c.frames if fr["dir"] == "recv" and sc.complete_for(sid)(fr["frame"])]) >= 3, 90)
        await c.settle(1.0)
        sc.save("23_queue_submit", only_rpc(c.frames), notes="prompt.submit queued:true while a turn runs (and idle); own probe session, mistral-small-latest, deleted afterwards")
    finally:
        rs = await c.call("session.resume", {"session_id": sid, "profile": PROFILE})
        res = rs.get("result") or {}
        rv, gv = res.get("revision", 0), res.get("execution_generation", 0)
        d = await c.call("session.mutate", {"session_id": res.get("session_id", sid), "profile": PROFILE, "request_id": str(uuid.uuid4()),
                                            "expected_revision": rv, "expected_generation": gv, "operation": "delete", "payload": {}})
        print("delete ->", json.dumps(d.get("result") or d.get("error"))[:200])
        await c.close()


asyncio.run(main())
