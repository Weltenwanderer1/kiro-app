#!/usr/bin/env python3
"""kiro-app 0.3.1: which parameters make `session.mutate delete` / `rename` work on an own probe session?
Usage: PYTHONPATH=. venv/bin/python probe_delete.py --base URL SESSION_ID [SESSION_ID ...]   (own probe sessions only!)"""
import argparse
import asyncio
import json
import uuid

import spike_canonical as sc


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    ap.add_argument("ids", nargs="+")
    a = ap.parse_args()
    sc.TOKEN = sc.load_token()
    c = await sc.new_conn(a.base, sc.Rest(a.base), ticket=True)
    for sid in a.ids:
        rs = await c.call("session.resume", {"session_id": sid, "profile": "default"})
        res = rs.get("result") or {}
        print(sid[:14], "resume rev", res.get("revision"), "gen", res.get("execution_generation"), "err", rs.get("error"))
        rev, gen = res.get("revision", 0), res.get("execution_generation", 0)
        for variant in ("rev", "rev+gen"):
            p = {"session_id": res.get("session_id", sid), "profile": "default", "request_id": str(uuid.uuid4()),
                 "expected_revision": rev, "operation": "delete", "payload": {}}
            if variant == "rev+gen":
                p["expected_generation"] = gen
            r = await c.call("session.mutate", p)
            print(" ", variant, "->", json.dumps(r.get("result") or r.get("error"))[:300])
            if "result" in r:
                break
    sc.save("19_delete", [f for f in c.frames if not (f["frame"].get("method") == "event" and f["frame"]["params"].get("type") not in ("gateway.ready",))],
            notes="session.mutate delete variants on own probe sessions")
    await c.close()


asyncio.run(main())
