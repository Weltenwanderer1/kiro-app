#!/usr/bin/env python3
"""kiro-app 0.9.5 probe for `/compress`: canonical `session.mutate` operation `compress` (the legacy `session.compress`
is `unknown_method` on the canonical listener), plain and with `focus`.

Own probe session only, Mistral model, deleted at the end. Writes fixtures/canonical/25_session_compress.json.
Usage: ~/.hermes/hermes-agent/venv/bin/python probe_compress.py --base http://100.89.227.22:9120
"""
from __future__ import annotations
import argparse, asyncio, json, uuid
import spike_canonical as sc
from spike_slash import only_rpc

PROFILE = "default"

async def turn(c, sid, text, n):
    r = await sc.submit(c, sid, PROFILE, text)
    print("submit ->", json.dumps(r.get("result") or r.get("error"))[:120])
    await c.wait(lambda f: len([1 for fr in c.frames if fr["dir"] == "recv" and sc.complete_for(sid)(fr["frame"])]) >= n, 120)
    await c.settle(1.0)

async def main():
    ap = argparse.ArgumentParser(); ap.add_argument("--base", required=True); a = ap.parse_args()
    sc.TOKEN = sc.load_token()
    c = await sc.new_conn(a.base, sc.Rest(a.base), ticket=True)
    snap = await sc.create(c, PROFILE, title=f"{sc.PROBE_TITLE} compress {uuid.uuid4().hex[:4]}")
    sid, rev, gen = snap["session_id"], snap["revision"], snap["execution_generation"]
    print("created", sid[:14])
    try:
        r = await c.call("session.mutate", {"session_id": sid, "profile": PROFILE, "request_id": str(uuid.uuid4()),
             "expected_revision": rev, "expected_generation": gen, "operation": "model",
             "payload": {"model": "mistral-small-latest", "provider": "mistral"}}, timeout=120)
        print("model ->", json.dumps(r.get("result") or r.get("error"))[:150])
        await turn(c, sid, "Merk dir: Das Passwort für die Probe ist Kiwi. Antworte nur mit OK.", 1)
        await turn(c, sid, "Nenne drei Obstsorten, je ein Wort.", 2)
        await turn(c, sid, "Nenne drei Gemüsesorten, je ein Wort.", 3)
        for i, t in enumerate(["drei Farben", "drei Tiere", "drei Städte", "drei Berufe", "drei Werkzeuge"], start=4):
            await turn(c, sid, f"Nenne {t}, je ein Wort.", i)
        async def compress(payload):
            rs = await c.call("session.resume", {"session_id": sid, "profile": PROFILE})
            rr = rs.get("result") or {}
            rv, gv = rr.get("revision", 0), rr.get("execution_generation", 0)
            for _ in range(2):
                r = await c.call("session.mutate", {"session_id": sid, "profile": PROFILE, "request_id": str(uuid.uuid4()),
                     "expected_revision": rv, "expected_generation": gv, "operation": "compress", "payload": payload}, timeout=240)
                e = r.get("error") or {}
                d = e.get("data") if isinstance(e.get("data"), dict) else {}
                if d.get("revision") is not None and "conflict" in str(d.get("reason", "")):
                    rv, gv = d["revision"], d.get("execution_generation", gv); continue
                return r
            return r
        for payload in ({"focus": "--preview"}, {"focus": "Passwort"}, {}):
            r = await compress(payload)
            res = r.get("result") or {}
            print("compress", payload, "err:", r.get("error"))
            print("   keys:", sorted(res.keys()))
            print("   ", json.dumps({k: v for k, v in res.items() if k not in ("messages",)}, ensure_ascii=False)[:900])
            await c.settle(1.5)
        evs = sorted({(fr["frame"].get("params") or {}).get("type") or fr["frame"].get("method") for fr in c.frames if fr["dir"] == "recv" and "method" in fr["frame"]} - {None})
        print("events seen:", evs)
        await turn(c, sid, "Wie war das Passwort? Nur das Wort.", 9)
        last = [sc.ev(fr["frame"], "message.complete") for fr in c.frames if fr["dir"] == "recv" and sc.complete_for(sid)(fr["frame"])][-1]
        print("after compress answer:", ((last or {}).get("payload") or {}).get("text", "")[:60])
        sc.save("25_session_compress", only_rpc(c.frames), notes="session.mutate compress on an idle probe session ({}, focus, --preview); mistral-small-latest; deleted afterwards")
    finally:
        rs = await c.call("session.resume", {"session_id": sid, "profile": PROFILE})
        res = rs.get("result") or {}
        d = await c.call("session.mutate", {"session_id": res.get("session_id", sid), "profile": PROFILE, "request_id": str(uuid.uuid4()),
             "expected_revision": res.get("revision", 0), "expected_generation": res.get("execution_generation", 0), "operation": "delete", "payload": {}})
        print("delete ->", json.dumps(d.get("result") or d.get("error"))[:150])
        await c.close()

asyncio.run(main())
