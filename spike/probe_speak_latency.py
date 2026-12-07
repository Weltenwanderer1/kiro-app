#!/usr/bin/env python3
"""kiro-app 0.9: how long does the gateway's speak-stream need from "text sent" to "first PCM frame", by sentence length?
No LLM, no session: only /api/audio/speak-stream (edge TTS on this server). Token from ~/.hermes/.env, never printed.

    ~/.hermes/hermes-agent/venv/bin/python -I spike/probe_speak_latency.py --base http://127.0.0.1:9120
"""
import argparse
import asyncio
import json
import statistics
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import spike_canonical as sc  # noqa: E402
import websockets  # noqa: E402

TEXTS = {
    "12 Zeichen": "Gern, Günther.",
    "46 Zeichen (unter min_len 60)": "Es ist ungefähr Viertel nach sieben am Morgen.",
    "100 Zeichen": "Haferflocken halten lange satt, weil sie viele Ballaststoffe und komplexe Kohlenhydrate enthalten.",
    "210 Zeichen (2 Sätze)": "Haferflocken halten lange satt, weil sie viele Ballaststoffe und komplexe Kohlenhydrate enthalten. Außerdem sind sie günstig und lassen sich vielseitig zubereiten, zum Beispiel als Porridge oder Müsli.",
}


async def once(base, rest, text, sentence_only):
    st, body = rest.call("POST", "/api/auth/ws-ticket", {})
    url = base.replace("http", "ws", 1).rstrip("/") + "/api/audio/speak-stream"
    ws = await websockets.connect(url, subprotocols=["hermes-gateway-v1", "hermes-gateway-ticket." + body["ticket"]])
    t0 = time.perf_counter()
    await ws.send(json.dumps({"text": text + " "}))
    if not sentence_only:
        await ws.send(json.dumps({"done": True}))
    first = None
    end = None
    while True:
        m = await asyncio.wait_for(ws.recv(), 30)
        if isinstance(m, bytes):
            first = first or time.perf_counter() - t0
            if sentence_only:
                break
        elif json.loads(m).get("type") in ("end", "fallback"):
            end = time.perf_counter() - t0
            break
    if sentence_only:
        await ws.send(json.dumps({"stop": True}))
    await ws.close()
    return first, end


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:9120")
    ap.add_argument("--reps", type=int, default=4)
    a = ap.parse_args()
    sc.TOKEN = sc.load_token()
    rest = sc.Rest(a.base)
    out = {}
    for label, text in TEXTS.items():
        firsts, ends = [], []
        for _ in range(a.reps):
            f, e = await once(a.base, rest, text, sentence_only=False)
            if f: firsts.append(f)
            if e: ends.append(e)
        out[label] = {"first_pcm_median_s": round(statistics.median(firsts), 2) if firsts else None,
                      "first_pcm_all": [round(x, 2) for x in firsts], "end_median_s": round(statistics.median(ends), 2) if ends else None}
        print(label, out[label])
    print(json.dumps(out, ensure_ascii=False))


if __name__ == "__main__":
    asyncio.run(main())
