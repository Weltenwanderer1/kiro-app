#!/usr/bin/env python3
"""kiro-app 0.10 read-only probe: `profiles.list` (the agent list of the server).

Only reads: one RPC, nothing is created, resumed or changed. Free text and paths are blanked in the fixture.
Writes fixtures/canonical/27_profiles_list.json.

Usage: PYTHONPATH=. ~/.hermes/hermes-agent/venv/bin/python probe_profiles_list.py --base http://127.0.0.1:9120
(the server address comes from the command line; it never lands in the repository)
"""
from __future__ import annotations

import argparse
import asyncio
import json

import spike_canonical as sc
from spike_slash import only_rpc

BLANK_KEYS = {"path", "description", "preview", "title", "root_title", "model", "provider", "id", "resolved_id", "install_id"}


def blank(o, key=None):
    """Free text, paths and ids become <private>; structure, numbers and booleans stay."""
    if isinstance(o, dict):
        return {k: blank(v, k) for k, v in o.items()}
    if isinstance(o, list):
        return [blank(x, key) for x in o]
    if isinstance(o, str) and key in BLANK_KEYS and o:
        return "<private>"
    return o


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    ap.add_argument("--dump", help="also print the shape of the answer")
    a = ap.parse_args()
    sc.TOKEN = sc.load_token()
    rest = sc.Rest(a.base)
    c = await sc.new_conn(a.base, rest, ticket=True)
    r = await c.call("profiles.list", {"include_sessions": False})
    res = r.get("result") or {}
    print("error:", r.get("error"), "result keys:", sorted(res.keys()))
    rows = res.get("profiles") or []
    print("profiles:", len(rows))
    keys = set()
    for x in rows:
        keys |= set(x.keys())
    print("row keys:", sorted(keys))
    for x in rows:
        print("  ", x.get("name"), "default" if x.get("is_default") else "", "| display_name:", repr(x.get("display_name")), "| description set:", bool(x.get("description")),
              "| ui_meta:", sorted((x.get("ui_meta") or {}).keys()), "| has_avatar:", x.get("has_avatar"))
    out = []
    for fr in only_rpc(c.frames):
        out.append({**fr, "frame": blank(fr["frame"])})
    sc.save("27_profiles_list", out, notes="profiles.list with include_sessions=false, read-only; names kept, free text, paths and ids blanked")
    await c.close()


if __name__ == "__main__":
    asyncio.run(main())
