#!/usr/bin/env python3
"""kiro-app 0.3.1: rename/delete of a listed session the app has NOT resumed: stale fences (0/0) -> conflict error with
fresh values -> retry. Own probe session only (created empty here, deleted at the end)."""
import os
import asyncio, json, uuid
import spike_canonical as sc

BASE = os.environ.get("KIRO_BASE", "http://100.64.0.1:9120")


async def main():
    sc.TOKEN = sc.load_token()
    c = await sc.new_conn(BASE, sc.Rest(BASE), ticket=True)
    snap = await sc.create(c, "default", title=None)
    sid = snap["session_id"]
    print("created", sid[:14])

    def mut(op, payload, rev, gen):
        return {"session_id": sid, "profile": "default", "request_id": str(uuid.uuid4()), "expected_revision": rev,
                "expected_generation": gen, "operation": op, "payload": payload}
    r = await c.call("session.mutate", mut("rename", {"title": "Kiro-App Probe fence"}, 0, 0))
    print("rename 0/0 ->", json.dumps(r.get("result") or r.get("error"))[:400])
    err = r.get("error") or {}
    d = err.get("data") or {}
    rev, gen = d.get("revision"), d.get("execution_generation")
    if rev is not None:
        r = await c.call("session.mutate", mut("rename", {"title": "Kiro-App Probe fence 2"}, rev, gen))
        print("rename fresh ->", json.dumps(r.get("result") or r.get("error"))[:300])
        res = r.get("result") or {}
        rev, gen = res.get("revision", rev), res.get("execution_generation", gen)
    r = await c.call("session.mutate", mut("delete", {}, 0, 0))
    print("delete 0/0 ->", json.dumps(r.get("result") or r.get("error"))[:400])
    d = (r.get("error") or {}).get("data") or {}
    if d.get("revision") is not None:
        r = await c.call("session.mutate", mut("delete", {}, d["revision"], d["execution_generation"]))
        print("delete fresh ->", json.dumps(r.get("result") or r.get("error"))[:300])
    lst = await c.call("session.list", {"profile": "default", "scope": "stored", "picker": True, "limit": 10})
    print("still listed:", any(x.get("id") == sid for x in (lst.get("result") or {}).get("sessions", [])))
    sc.save("21_mutate_fence", [f for f in c.frames if not (f["frame"].get("method") == "event" and f["frame"]["params"].get("type") != "gateway.ready")],
            notes="rename/delete of a not-resumed own probe session: stale fences -> conflict -> fresh values")
    await c.close()

asyncio.run(main())
