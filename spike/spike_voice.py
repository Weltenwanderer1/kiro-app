"""Live probe for the talk mode (Kiro App 0.2.0, part B).

Proves against the real server, with the cheap Mistral model in the chat (never the Claude quota):
  1. speak-stream dials with the ticket subprotocols and delivers start / PCM / end,
  2. a `prompt.submit` with voice_turn:true is answered, the answer's deltas can be streamed into speak-stream,
  3. `{"stop":true}` cuts the speech off,
  4. config.yaml is untouched.
The session token is read from ~/.hermes/.env at run time and never printed.

    ~/.hermes/hermes-agent/venv/bin/python -I spike/spike_voice.py [--base http://127.0.0.1:9120]
"""
import argparse
import asyncio
import hashlib
import json
import os
import sys
import time
import uuid
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import spike_canonical as sc  # noqa: E402
import websockets  # noqa: E402

MODEL = {"model": "deepseek-v4-1-flash-1017", "provider": "mistral"}


async def dial_speak(base, rest):
    st, body = rest.call("POST", "/api/auth/ws-ticket", {})
    assert st == 200, (st, body)
    url = base.replace("http", "ws", 1).rstrip("/") + "/api/audio/speak-stream"
    return await websockets.connect(url, subprotocols=["hermes-gateway-v1", "hermes-gateway-ticket." + body["ticket"]])


async def speak_probe(base, rest):
    print("== speak-stream (ticket dial)")
    t0 = time.time()
    ws = await dial_speak(base, rest)
    await ws.send(json.dumps({"text": "Servus Günther. "}))
    await ws.send(json.dumps({"text": "Das ist ein kurzer Test der Sprachausgabe."}))
    await ws.send(json.dumps({"done": True}))
    start, pcm, frames, first = None, 0, 0, None
    while True:
        m = await asyncio.wait_for(ws.recv(), 30)
        if isinstance(m, bytes):
            frames += 1; pcm += len(m); first = first or time.time() - t0
        else:
            j = json.loads(m)
            if j.get("type") == "start": start = j
            if j.get("type") in ("end", "fallback"):
                kind = j["type"]; break
    await ws.close()
    print(f"  start={start} frames={frames} pcm_bytes={pcm} first_audio={first and round(first, 2)}s end={kind}")
    assert start and start["sample_rate"] == 24000 and start["channels"] == 1 and frames >= 1 and pcm > 20000 and kind == "end"

    print("== speak-stream stop (barge-in)")
    ws = await dial_speak(base, rest)
    await ws.send(json.dumps({"text": "Das ist ein ziemlich langer Satz, der nie zu Ende gesprochen werden soll. Und noch einer."}))
    await asyncio.sleep(0.3)
    await ws.send(json.dumps({"stop": True}))
    got = []
    try:
        while True:
            m = await asyncio.wait_for(ws.recv(), 10)
            got.append("pcm" if isinstance(m, bytes) else json.loads(m).get("type"))
    except websockets.ConnectionClosed as e:
        print(f"  closed after stop: code={e.code} frames-before-close={got}")
    except asyncio.TimeoutError:
        print("  !! no close within 10 s after stop")
        raise


async def voice_turn_probe(base, rest):
    print("== voice_turn:true on the Mistral model, answer streamed into speak-stream")
    cfg = Path.home() / ".hermes" / "config.yaml"
    before = hashlib.md5(cfg.read_bytes()).hexdigest()
    c = await sc.new_conn(base, rest)
    snap = await sc.create(c, "default", title="Kiro-App Probe (Sprache)")
    sid, rev, gen = snap["session_id"], snap["revision"], snap["execution_generation"]
    r = await c.call("session.mutate", {"session_id": sid, "profile": "default", "request_id": str(uuid.uuid4()),
                                        "expected_revision": rev, "expected_generation": gen,
                                        "operation": "model", "payload": MODEL}, timeout=120)
    assert "result" in r, r
    ws = await dial_speak(base, rest)
    t_submit = time.time()
    r = await sc.submit(c, sid, "default", "Wie spät ist es ungefähr am Vormittag? Antworte in zwei kurzen Sätzen.", voice_turn=True)
    assert "result" in r, r
    print("  submit admitted:", json.dumps(r["result"])[:120])

    spoken, pcm, frames, first_pcm = [], 0, 0, None
    audio_done = asyncio.Event()

    async def reader():
        nonlocal pcm, frames, first_pcm
        while True:
            m = await ws.recv()
            if isinstance(m, bytes):
                frames += 1; pcm += len(m); first_pcm = first_pcm or time.time() - t_submit
            elif json.loads(m).get("type") in ("end", "fallback"):
                audio_done.set(); return

    rt = asyncio.create_task(reader())
    answer, usage_model = "", None
    deadline = time.time() + 120
    seen = 0
    while time.time() < deadline:
        frames_now = [f["frame"] for f in c.frames if f["dir"] == "recv"][seen:]
        seen += len(frames_now)
        for fr in frames_now:
            e = sc.ev(fr)
            if not e or e.get("session_id") not in (sid, None, ""):
                continue
            p = e.get("payload") or {}
            if e.get("type") == "message.delta" and p.get("text"):
                answer += p["text"]; spoken.append(p["text"])
                await ws.send(json.dumps({"text": p["text"]}))
            if e.get("type") == "message.complete":
                usage_model = (p.get("usage") or {}).get("model")
                await ws.send(json.dumps({"done": True}))
                deadline = 0
        await asyncio.sleep(0.05)
    await asyncio.wait_for(audio_done.wait(), 60)
    rt.cancel()
    await ws.close()
    print(f"  answer ({len(answer)} chars): {answer[:160]!r}")
    print(f"  usage.model={usage_model} frames={frames} pcm_bytes={pcm} first_audio_after_submit={first_pcm and round(first_pcm, 2)}s")
    assert answer.strip() and frames >= 1 and pcm > 20000, "no answer or no audio"
    await c.close()
    after = hashlib.md5(cfg.read_bytes()).hexdigest()
    print("  config.yaml unchanged:", before == after)
    assert before == after


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:9120")
    a = ap.parse_args()
    sc.TOKEN = sc.load_token()
    rest = sc.Rest(a.base)
    await speak_probe(a.base, rest)
    await voice_turn_probe(a.base, rest)
    print("OK")


if __name__ == "__main__":
    asyncio.run(main())
