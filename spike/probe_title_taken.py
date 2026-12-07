#!/usr/bin/env python3
"""kiro-app 0.8.2 probe: which RPC says "this title is taken", and what does a rename into a taken title answer?

Reads Günther's list only (title lookups). Writes only on two own, empty probe sessions that are deleted at the end.
Writes fixtures/canonical/24_title_taken.json (free text of foreign rows blanked).

Usage: PYTHONPATH=. ~/.hermes/hermes-agent/venv/bin/python -I probe_title_taken.py --base http://100.89.227.22:9120 --existing "Kiro App"
"""
from __future__ import annotations

import argparse
import asyncio
import json
import uuid

import spike_canonical as sc
from spike_slash import only_rpc

PROFILE = "default"


def short(x, n=500):
    return json.dumps(x, ensure_ascii=False)[:n]


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    ap.add_argument("--existing", default="Kiro App", help="a title that is known to exist (read-only lookups)")
    a = ap.parse_args()
    sc.TOKEN = sc.load_token()
    c = await sc.new_conn(a.base, sc.Rest(a.base), ticket=True)
    created = []

    async def lookup(title, **extra):
        r = await c.call("session.list", {"profile": PROFILE, "title": title, **extra})
        res = r.get("result") or {}
        rows = res.get("sessions") or []
        print(f"lookup {title!r:34} {extra or ''} -> error={short(r.get('error'), 200)} rows={[(x.get('id', '')[:12], x.get('source'), x.get('title'), x.get('resolved_id', '')[:12]) for x in rows]}")
        return rows

    def mut(sid, title, rev, gen):
        return {"session_id": sid, "profile": PROFILE, "request_id": str(uuid.uuid4()), "expected_revision": rev,
                "expected_generation": gen, "operation": "rename", "payload": {"title": title}}

    async def rename(sid, title):
        r = await c.call("session.mutate", mut(sid, title, 0, 0))
        d = (r.get("error") or {}).get("data") or {}
        if d.get("revision") is not None:
            r = await c.call("session.mutate", mut(sid, title, d["revision"], d.get("execution_generation", 0)))
        return r

    try:
        print("== read-only lookups on existing title", repr(a.existing))
        await lookup(a.existing)
        await lookup(a.existing.lower())
        await lookup(a.existing.upper())
        await lookup("  " + a.existing + "  ")
        await lookup(a.existing + " #2")
        await lookup("Kiro-App Probe does not exist 0.8.2")
        await lookup(a.existing, scope="stored")
        await lookup(a.existing, scope="stored", picker=True)

        print("== own probe sessions")
        s1 = (await sc.create(c, PROFILE, title=None))["session_id"]
        created.append(s1)
        s2 = (await sc.create(c, PROFILE, title=None))["session_id"]
        created.append(s2)
        print("created", s1[:14], s2[:14])
        r = await rename(s1, "Kiro-App Probe Titel")
        print("rename s1 ->", short(r.get("result") or r.get("error")))
        rows = await lookup("Kiro-App Probe Titel")
        await lookup("kiro-app probe titel")
        r = await rename(s2, "Kiro-App Probe Titel")
        print("rename s2 into taken title ->", short(r.get("error") or r.get("result"), 800))
        r = await rename(s2, "Kiro-App Probe Titel #2")
        print("rename s2 -> '#2' ->", short(r.get("error") or r.get("result")))
        await lookup("Kiro-App Probe Titel #2")
        r = await rename(s1, "Kiro-App Probe Titel")
        print("rename s1 into its own title ->", short(r.get("error") or r.get("result")))
    finally:
        for sid in created:
            r = await c.call("session.mutate", mut(sid, "", 0, 0) | {"operation": "delete", "payload": {}})
            d = (r.get("error") or {}).get("data") or {}
            if d.get("revision") is not None:
                r = await c.call("session.mutate", mut(sid, "", d["revision"], d.get("execution_generation", 0)) | {"operation": "delete", "payload": {}})
            print("delete", sid[:14], "->", short(r.get("result") or r.get("error"), 200))
        left = await lookup("Kiro-App Probe Titel")
        left2 = await lookup("Kiro-App Probe Titel #2")
        print("probe titles left:", len(left) + len(left2))
        sc.sanitize_session_rows(c.frames)
        sc.save("24_title_taken", only_rpc(c.frames), notes="session.list title lookup + rename into a taken title; own probe sessions only")
        await c.close()


if __name__ == "__main__":
    asyncio.run(main())
