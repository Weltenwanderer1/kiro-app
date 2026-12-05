#!/usr/bin/env python3
"""kiro-app 0.3.1 live probes: slash commands (commands.catalog / slash.exec / command.dispatch), the session list
(sources, paging fields) and the resume of a Telegram-source session. Records redacted frames into
fixtures/canonical/<name>.json (same format as spike_canonical.py).

Safety rules (SPEC-0.3.1): Mistral models only (session.mutate to a Mistral pick before any turn); own probe
sessions only (title prefix "Kiro-App Probe"), deleted afterwards; NEVER `/restart`, never config.set; Günther's
real Telegram chat is only ever read (session.list / session.transcript), never resumed or written to.

Usage: venv/bin/python -I spike_slash.py --base http://100.89.227.22:9120 --scenarios catalog,sessions,slash
"""
from __future__ import annotations

import argparse
import asyncio
import json
import sys
from pathlib import Path

import spike_canonical as sc  # reuses Conn/redact/save/new_conn helpers

PROFILE = "default"
MISTRAL_MODEL = "mistral-small-latest"


async def mistral_provider(c):
    r = await c.call("model.options", {"profile": PROFILE}, 45)
    res = r.get("result") or {}
    for p in res.get("providers", []):
        slug = str(p.get("slug", ""))
        if "mistral" in slug.lower():
            return slug
    return "mistral"


async def pin_mistral(c, snap):
    prov = await mistral_provider(c)
    r = await c.call("session.mutate", {
        "session_id": snap["session_id"], "profile": PROFILE, "request_id": "probe-mut-1",
        "expected_revision": snap.get("revision", 0), "expected_generation": snap.get("execution_generation", 0),
        "operation": "model", "payload": {"model": MISTRAL_MODEL, "provider": prov}})
    assert "result" in r, r
    return r["result"]


def short(x, n=160):
    s = json.dumps(x, ensure_ascii=False)
    return s if len(s) <= n else s[:n] + "…"


async def sc_catalog(base, rest):
    c = await sc.new_conn(base, rest, ticket=True)
    r = await c.call("commands.catalog", {"profile": PROFILE})
    res = r.get("result") or {}
    print("catalog keys:", list(res.keys()))
    pairs = res.get("pairs") or []
    print("pairs:", len(pairs), "first:", short(pairs[:3]))
    cats = res.get("categories") or []
    print("categories:", [(x.get("name"), len(x.get("pairs", []))) for x in cats][:12])
    print("canon n:", len(res.get("canon") or {}), "commands meta n:", len(res.get("commands") or {}))
    print("skill_count:", res.get("skill_count"), "warning:", res.get("warning"))
    print("restart in pairs:", any(p[0] == "/restart" for p in pairs), "meta:", (res.get("commands") or {}).get("/restart"))
    print("new meta:", (res.get("commands") or {}).get("/new"), "help meta:", (res.get("commands") or {}).get("/help"))
    sc.save("14_commands", only_rpc(c.frames), notes="commands.catalog for profile default (no session)")
    await c.close()


async def sc_sessions(base, rest):
    c = await sc.new_conn(base, rest, ticket=True)
    r = await c.call("session.list", {"profile": PROFILE, "scope": "stored", "picker": True, "limit": 100})
    rows = (r.get("result") or {}).get("sessions") or []
    print("rows:", len(rows))
    keys = set()
    for x in rows:
        keys |= set(x.keys())
    print("row keys:", sorted(keys))
    from collections import Counter
    print("sources:", Counter(x.get("source") for x in rows))
    print("result keys:", list((r.get("result") or {}).keys()))
    # paging: does a cursor/offset exist?
    r2 = await c.call("session.list", {"profile": PROFILE, "scope": "stored", "picker": True, "limit": 5, "offset": 5})
    rows2 = (r2.get("result") or {}).get("sessions") or []
    print("offset=5 limit=5 ->", [x.get("id") for x in rows2][:5], "same as first rows[5:10]?",
          [x.get("id") for x in rows2] == [x.get("id") for x in rows[5:10]])
    print("running field present:", [x.get("running") for x in rows[:5]], "last_active:", [x.get("last_active_at") for x in rows[:3]])
    sc.sanitize_session_rows(c.frames)
    sc.save("16_sessions", only_rpc(c.frames), notes="session.list as the app sends it (picker, stored, limit 100); free text blanked")
    await c.close()


async def sc_slash(base, rest):
    c = await sc.new_conn(base, rest, ticket=True)
    snap = await sc.create(c, PROFILE, title=None)
    sid = snap["session_id"]
    print("session", sid)
    try:
        print("mutate:", short(await pin_mistral(c, snap)))
        # catalog bound to the session (skills of the profile)
        cat = await c.call("commands.catalog", {"profile": PROFILE, "session_id": sid})
        names = [p[0] for p in (cat.get("result") or {}).get("pairs", [])]
        print("catalog w/ session:", len(names), "skills sample:", [n for n in names if n not in ("/help", "/new")][-5:])

        async def run(label, method, params):
            r = await c.call(method, {"session_id": sid, "profile": PROFILE, **params}, 60)
            print(f"{label}: {short(r.get('result') if 'result' in r else r.get('error'), 400)}")
            return r

        await run("slash /help", "slash.exec", {"command": "/help"})
        await run("slash /status", "slash.exec", {"command": "/status"})
        await run("slash /usage", "slash.exec", {"command": "/usage"})
        await run("slash /model", "slash.exec", {"command": "/model"})
        await run("slash /nonsense", "slash.exec", {"command": "/nonsense_xyz"})
        await run("dispatch nonsense", "command.dispatch", {"name": "nonsense_xyz", "arg": ""})
        await run("slash /queue hi", "slash.exec", {"command": "/queue Antworte nur mit OK"})
        await run("slash /plan", "slash.exec", {"command": "/plan Test"})
        await run("dispatch plan", "command.dispatch", {"name": "plan", "arg": "Test"})
        await run("slash /title", "slash.exec", {"command": "/title Kiro-App Probe slash"})
        await run("slash /new (probe session only)", "slash.exec", {"command": "/new"})
        # a skill command, if any skill is installed
        skills = [n for n in names if n.startswith("/") and n not in ("/help",)]
        sk = next((n for n in names if n in ("/grill-me", "/plan", "/loop", "/goal")), None)
        print("candidate skill/turn commands in catalog:", [n for n in names if n in ("/grill-me", "/plan", "/loop", "/goal", "/learn", "/init")])
        await run("slash /goal status", "slash.exec", {"command": "/goal status"})
        await run("slash /loop", "slash.exec", {"command": "/loop"})
        sc.save("15_slash", only_rpc(c.frames), notes="slash.exec / command.dispatch answers on an own Mistral probe session; /restart deliberately not probed")
    finally:
        try:
            d = await c.call("session.delete", {"session_id": sid, "profile": PROFILE})
            print("delete:", short(d.get("result") or d.get("error")))
        except Exception as e:  # noqa: BLE001
            print("delete failed", e)
        await c.close()


KEEP_EVENTS = {"gateway.ready", "sessions.changed"}


def only_rpc(frames):
    """Drop live-session events of OTHER chats that arrive on the shared socket; blank local paths of listed rows."""
    out = []
    for fr in frames:
        f = fr["frame"]
        if f.get("method") == "event" and (f.get("params") or {}).get("type") not in KEEP_EVENTS:
            continue
        res = f.get("result")
        if isinstance(res, dict):
            for x in res.get("sessions", []):
                for k in ("cwd", "workspace", "git_branch"):
                    if x.get(k):
                        x[k] = "<path>"
        out.append(fr)
    return out


def scrub_row(x):
    """Keep only the structure of a transcript row of someone else's chat: free text is blanked, every other
    key (tool args, reasoning, ids of tool calls, names) is dropped."""
    for k in list(x.keys()):
        if k not in ("role", "text", "timestamp", "row_id", "row_kind", "display_kind"):
            x.pop(k)
    if isinstance(x.get("text"), str):
        x["text"] = "<private>"


async def sc_telegram(base, rest):
    """READ-ONLY: lists sessions and reads the transcript of the newest Telegram row (session.transcript is a
    stored read, it neither resumes nor mounts the row on the Telegram lane). Free text is blanked in the fixture."""
    c = await sc.new_conn(base, rest, ticket=True)
    r = await c.call("session.list", {"profile": PROFILE, "scope": "stored", "picker": True, "limit": 100})
    rows = (r.get("result") or {}).get("sessions") or []
    tg = [x for x in rows if x.get("source") == "telegram"]
    print("telegram rows:", len(tg), "running flags:", [x.get("running") for x in tg[:5]])
    row = tg[0]
    t = await c.call("session.transcript", {"session_id": row["id"], "profile": PROFILE, "limit": 6, "order": "latest"})
    res = t.get("result") or t.get("error")
    if "rows" in (res or {}):
        print("transcript keys:", list(res.keys()), "rows:", len(res["rows"]), "row keys:", sorted(res["rows"][0].keys()) if res["rows"] else None)
        print("roles:", [x.get("role") for x in res["rows"]], "next_cursor:", bool(res.get("next_cursor")))
        for x in res["rows"]:
            scrub_row(x)
    else:
        print("transcript error:", short(res, 400))
    for fr in c.frames:
        f = fr["frame"]
        res2 = f.get("result") if isinstance(f, dict) else None
        if isinstance(res2, dict):
            for x in res2.get("rows", []):
                scrub_row(x)
    sc.sanitize_session_rows(c.frames)
    sc.save("17_telegram_transcript_readonly", only_rpc(c.frames), notes="read-only transcript of a Telegram-source row; text blanked; NOT resumed")
    await c.close()


async def sc_turn(base, rest):
    """A skill/prompt command end to end on an own Mistral probe session: slash.exec -> {type:send} -> prompt.submit
    -> transcript (how does the user row look after a reload?), then rename + delete through session.mutate."""
    import uuid
    c = await sc.new_conn(base, rest, ticket=True)
    snap = await sc.create(c, PROFILE, title=None)
    sid = snap["session_id"]
    print("session", sid)
    try:
        print("mutate:", short(await pin_mistral(c, snap), 120))
        r = await c.call("slash.exec", {"session_id": sid, "profile": PROFILE, "command": "/plan Antworte nur mit dem Wort OK"}, 60)
        res = r.get("result") or {}
        print("slash /plan keys:", sorted(res.keys()), "type:", res.get("type"), "display:", res.get("display"), "notice:", res.get("notice"))
        g = await c.call("slash.exec", {"session_id": sid, "profile": PROFILE, "command": "/grill-me hallo"}, 60)
        gr = g.get("result") or g.get("error") or {}
        print("slash /grill-me:", short({k: (v if k != "message" else "<msg %d chars>" % len(v)) for k, v in gr.items()}, 300))
        d = await c.call("command.dispatch", {"session_id": sid, "profile": PROFILE, "name": "grill-me", "arg": "hallo"}, 60)
        dr = d.get("result") or d.get("error") or {}
        print("dispatch grill-me:", short({k: (v if k != "message" else "<msg %d chars>" % len(v)) for k, v in dr.items()}, 300))
        sub = await c.call("prompt.submit", {"session_id": sid, "profile": PROFILE, "text": res["message"], "submission_id": str(uuid.uuid4())}, 60)
        print("submit:", short(sub.get("result") or sub.get("error"), 200))
        await c.wait(sc.complete_for(sid), 150)
        await c.settle(1.0)
        t = await c.call("session.transcript", {"session_id": sid, "profile": PROFILE, "limit": 20, "order": "latest"})
        rows = (t.get("result") or {}).get("rows", [])
        for x in rows:
            print("row:", x.get("role"), x.get("display_kind"), x.get("row_kind"), repr((x.get("text") or "")[:110]))
        # rename + delete via session.mutate (fenced by the revision)
        res0 = await c.call("session.resume", {"session_id": sid, "profile": PROFILE})
        rev = (res0.get("result") or {}).get("revision", 0)
        rn = await c.call("session.mutate", {"session_id": sid, "profile": PROFILE, "request_id": str(uuid.uuid4()), "expected_revision": rev,
                                             "operation": "rename", "payload": {"title": "Kiro-App Probe umbenannt"}})
        print("rename:", short(rn.get("result") or rn.get("error"), 300))
        lst = await c.call("session.list", {"profile": PROFILE, "scope": "stored", "picker": True, "limit": 5})
        print("list after rename:", [(x.get("id") == sid, x.get("title")) for x in (lst.get("result") or {}).get("sessions", []) if x.get("id") == sid])
        rev2 = (rn.get("result") or {}).get("revision", rev)
        dl = await c.call("session.mutate", {"session_id": sid, "profile": PROFILE, "request_id": str(uuid.uuid4()), "expected_revision": rev2,
                                             "operation": "delete", "payload": {}})
        print("delete:", short(dl.get("result") or dl.get("error"), 300))
        lst = await c.call("session.list", {"profile": PROFILE, "scope": "stored", "picker": True, "limit": 5})
        print("still listed after delete:", any(x.get("id") == sid for x in (lst.get("result") or {}).get("sessions", [])))
        sc.save("18_skill_turn", only_rpc(c.frames), notes="/plan via slash.exec -> send directive -> prompt.submit; rename/delete via session.mutate; own Mistral probe session")
    finally:
        await c.close()


async def sc_paging(base, rest):
    """session.list paging: limit=30, then `cursor` of the first answer (same filters)."""
    c = await sc.new_conn(base, rest, ticket=True)
    p1 = await c.call("session.list", {"profile": PROFILE, "scope": "stored", "picker": True, "limit": 30})
    r1 = p1.get("result") or {}
    ids1 = [x["id"] for x in r1.get("sessions", [])]
    print("page1:", len(ids1), "cursor:", bool(r1.get("next_cursor")))
    p2 = await c.call("session.list", {"profile": PROFILE, "scope": "stored", "picker": True, "limit": 30, "cursor": r1.get("next_cursor")})
    r2 = p2.get("result") or p2.get("error")
    ids2 = [x["id"] for x in (r2 or {}).get("sessions", [])] if isinstance(r2, dict) else []
    print("page2:", len(ids2), "overlap:", len(set(ids1) & set(ids2)), "cursor2:", bool((r2 or {}).get("next_cursor")) if isinstance(r2, dict) else r2)
    from collections import Counter
    print("sources p1:", Counter(x.get("source") for x in r1.get("sessions", [])), "p2:", Counter(x.get("source") for x in (r2 or {}).get("sessions", [])))
    p3 = await c.call("session.list", {"profile": PROFILE, "scope": "stored", "picker": True, "limit": 10, "cursor": r1.get("next_cursor")})
    print("cursor with other limit:", short(p3.get("error") or {"n": len((p3.get("result") or {}).get("sessions", []))}, 200))
    sc.sanitize_session_rows(c.frames)
    sc.save("20_sessions_paging", only_rpc(c.frames), notes="session.list limit 30 + cursor (page 2); free text blanked")
    await c.close()


SCENARIOS = {"paging": sc_paging, "turn": sc_turn, "catalog": sc_catalog, "sessions": sc_sessions, "slash": sc_slash, "telegram": sc_telegram}


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    ap.add_argument("--scenarios", default="catalog,sessions,slash")
    a = ap.parse_args()
    sc.TOKEN = sc.load_token()
    rest = sc.Rest(a.base)
    for name in a.scenarios.split(","):
        print("==", name)
        await SCENARIOS[name](a.base, rest)


if __name__ == "__main__":
    asyncio.run(main())
