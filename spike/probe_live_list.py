#!/usr/bin/env python3
"""kiro-app 0.7.2 read-only probe: `session.list` with scope "live" (picker, limit 50) next to scope "stored".

Only reads: no session is created, resumed or changed. Free text of every row is blanked in the fixture.
Writes fixtures/canonical/22_sessions_live.json.

Usage: PYTHONPATH=. ~/.hermes/hermes-agent/venv/bin/python -I probe_live_list.py --base http://100.89.227.22:9120
"""
from __future__ import annotations

import argparse
import asyncio
from collections import Counter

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
    live = await c.call("session.list", {"profile": PROFILE, "scope": "live", "picker": True, "limit": 50})
    stored = await c.call("session.list", {"profile": PROFILE, "scope": "stored", "picker": True, "limit": 30})
    for name, r in (("live", live), ("stored", stored)):
        res = r.get("result") or {}
        rows = res.get("sessions") or []
        keys = set()
        for x in rows:
            keys |= set(x.keys())
        print(name, "error:", r.get("error"), "result keys:", sorted(res.keys()), "rows:", len(rows))
        print("  row keys:", sorted(keys))
        print("  sources:", dict(Counter(x.get("source") for x in rows)))
        print("  running:", [x.get("running") for x in rows][:10], "next_cursor:", res.get("next_cursor"))
    live_ids = {x.get("id") for x in (live.get("result") or {}).get("sessions") or []}
    stored_ids = {x.get("id") for x in (stored.get("result") or {}).get("sessions") or []}
    print("ids in both:", len(live_ids & stored_ids), "live only:", len(live_ids - stored_ids))
    sc.sanitize_session_rows(c.frames)
    sc.save("22_sessions_live", only_rpc(c.frames), notes="session.list scope live (picker, limit 50) and stored (limit 30), read-only; free text blanked")
    await c.close()


if __name__ == "__main__":
    asyncio.run(main())
