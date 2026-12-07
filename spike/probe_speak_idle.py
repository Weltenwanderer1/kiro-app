#!/usr/bin/env python3
"""kiro-app 0.9: how long may an opened speak-stream socket sit idle before the first text? (for pre-warming it during the LLM wait)
    ~/.hermes/hermes-agent/venv/bin/python -I spike/probe_speak_idle.py --base http://127.0.0.1:9120 --idle 5,15,30,60"""
import argparse
import asyncio
import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import spike_canonical as sc  # noqa: E402
import websockets  # noqa: E402


async def one(base, rest, idle):
    st, body = rest.call("POST", "/api/auth/ws-ticket", {})
    url = base.replace("http", "ws", 1).rstrip("/") + "/api/audio/speak-stream"
    ws = await websockets.connect(url, subprotocols=["hermes-gateway-v1", "hermes-gateway-ticket." + body["ticket"]])
    await asyncio.sleep(idle)
    t0 = time.perf_counter()
    try:
        await ws.send(json.dumps({"text": "Es ist ungefähr Viertel nach sieben. "}))
        await ws.send(json.dumps({"done": True}))
        while True:
            m = await asyncio.wait_for(ws.recv(), 30)
            if isinstance(m, bytes):
                return f"idle {idle}s: ok, first PCM {time.perf_counter() - t0:.2f}s after text"
    except Exception as e:  # noqa: BLE001
        return f"idle {idle}s: FAILED {type(e).__name__} {str(e)[:100]}"
    finally:
        await ws.close()


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:9120")
    ap.add_argument("--idle", default="5,15,30,60")
    a = ap.parse_args()
    sc.TOKEN = sc.load_token()
    rest = sc.Rest(a.base)
    for i in a.idle.split(","):
        print(await one(a.base, rest, float(i)), flush=True)


if __name__ == "__main__":
    asyncio.run(main())
