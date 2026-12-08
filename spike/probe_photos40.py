#!/usr/bin/env python3
"""kiro-app 0.9.8 probe: 40 realistic phone photos in ONE message, sized with the app's new per-message budget.

What it does (own probe session only, Mistral model, the turn is interrupted at once, the session deleted at the end):
  1. makes 40 synthetic 4032x3024 "phone photos" (multi-scale texture, shapes, sensor noise: a hard case for JPEG),
  2. runs them through a port of the app's pipeline (`ImageBudget.target` + `AttachmentReader.downscaleToJpeg`:
     sample size, scale to the target edge, quality steps, edge steps) with the 10 MB total budget,
     and also through the OLD pipeline (2048 px / q85) for comparison,
  3. session.create -> image.attach_bytes x40 -> prompt.submit with 40 attachments (the exact calls of `ChatController.submitTo`),
  4. confirms the gateway accepted, interrupts the turn at once, deletes the session.
Writes fixtures/canonical/26_photos40.json (frames redacted, base64 cut; sizes under "extra").

Usage: ~/.hermes/hermes-agent/venv/bin/python -I probe_photos40.py --base http://100.89.227.22:9120 [--dry]
(--dry: only the size part, no server.)  Needs Pillow + numpy (both in the Hermes venv).
"""
from __future__ import annotations
import argparse, asyncio, base64, io, json, sys, time, uuid
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFilter

# ---- port of ImageBudget.kt (keep in step) -------------------------------------------------------------------------------
TOTAL = 10 * 1024 * 1024
MAX_EDGE, MIN_EDGE, MAX_Q, MIN_Q = 1568, 1024, 85, 70
FULL_AT, FLOOR_AT = 700 * 1024, 160 * 1024
HARD_MIN_EDGE = 512


def target(images_total: int, images_left: int, bytes_left: int):
    share = TOTAL // max(images_total, 1)  # edge and quality from the fair share: every photo of a message looks alike
    cap = max(bytes_left, 0) // max(images_left, 1)  # hard cap: what is left of the budget
    t = min(max((share - FLOOR_AT) / (FULL_AT - FLOOR_AT), 0.0), 1.0)
    return dict(max_edge=int(MIN_EDGE + t * (MAX_EDGE - MIN_EDGE)), quality=int(MIN_Q + t * (MAX_Q - MIN_Q)), max_bytes=cap)


def sample_size(w, h, max_edge):
    s, edge = 1, max(w, h)
    while edge // 2 >= max_edge:
        edge //= 2
        s *= 2
    return s


def encode(img: Image.Image, tg) -> bytes:
    """AttachmentReader.downscaleToJpeg: decode at sample size, scale to the edge, lower quality, then the edge, until it fits."""
    s = sample_size(img.width, img.height, tg["max_edge"])
    bmp = img.reduce(s) if s > 1 else img
    edge, quality = tg["max_edge"], tg["quality"]
    while True:
        e = max(bmp.size)
        if e > edge:
            f = edge / e
            bmp = bmp.resize((round(bmp.width * f), round(bmp.height * f)), Image.BILINEAR)
        while True:
            buf = io.BytesIO()
            bmp.save(buf, "JPEG", quality=quality)
            if buf.tell() <= tg["max_bytes"] or quality <= MIN_Q:
                break
            quality = max(MIN_Q, quality - 5)
        smaller = int(max(bmp.size) * 0.85)
        if buf.tell() <= tg["max_bytes"] or smaller < HARD_MIN_EDGE:
            return buf.getvalue()
        edge = smaller


def old_encode(img: Image.Image) -> bytes:
    s = sample_size(img.width, img.height, 2048)
    bmp = img.reduce(s) if s > 1 else img
    if max(bmp.size) > 2048:
        f = 2048 / max(bmp.size)
        bmp = bmp.resize((round(bmp.width * f), round(bmp.height * f)), Image.BILINEAR)
    buf = io.BytesIO()
    bmp.save(buf, "JPEG", quality=85)
    return buf.getvalue()


def fake_photo(seed: int, w=4032, h=3024) -> Image.Image:
    """A synthetic phone photo: coarse-to-fine texture, a few shapes, sensor noise. Detailed enough that JPEG does real work."""
    rng = np.random.default_rng(seed)
    acc = np.zeros((h, w, 3), np.float32)
    for scale, amp in ((16, 70), (64, 40), (256, 22), (1024, 10)):
        small = rng.random((h // scale + 2, w // scale + 2, 3), dtype=np.float32)
        im = Image.fromarray((small * 255).astype(np.uint8)).resize((w, h), Image.BICUBIC)
        acc += (np.asarray(im, np.float32) - 127.5) * (amp / 127.5)
    base = rng.integers(60, 190, 3).astype(np.float32)
    acc += base
    img = Image.fromarray(np.clip(acc, 0, 255).astype(np.uint8))
    d = ImageDraw.Draw(img)
    for _ in range(25):
        x, y = int(rng.integers(0, w)), int(rng.integers(0, h))
        r = int(rng.integers(40, 500))
        d.ellipse((x - r, y - r, x + r, y + r), fill=tuple(int(c) for c in rng.integers(0, 255, 3)))
    img = img.filter(ImageFilter.GaussianBlur(2))
    noise = rng.normal(0, 6.0, (h, w, 3)).astype(np.float32)
    return Image.fromarray(np.clip(np.asarray(img, np.float32) + noise, 0, 255).astype(np.uint8))


def make_set(n=40, cache: Path | None = None):
    if cache and (cache / "summary.json").exists():
        meta = json.loads((cache / "summary.json").read_text())
        print(f"  using cached photos from {cache}")
        return [(cache / f"p{i:02d}.jpg").read_bytes() for i in range(n)], meta["old"], meta["src"]
    new, old, src = [], [], []
    left = TOTAL
    t0 = time.time()
    for i in range(n):
        img = fake_photo(1000 + i)
        buf = io.BytesIO(); img.save(buf, "JPEG", quality=92); src.append(buf.tell())
        tg = target(n, n - i, left)
        jpg = encode(img, tg)
        left -= len(jpg)
        new.append(jpg)
        old.append(len(old_encode(img)))
        print(f"  photo {i + 1:2d}: source {src[-1] // 1024:5d} KB  -> {len(jpg) // 1024:4d} KB (target {tg['max_edge']} px q{tg['quality']}, allowance {tg['max_bytes'] // 1024} KB)   old 2048/q85: {old[-1] // 1024} KB")
    print(f"  made in {time.time() - t0:.0f}s")
    if cache:
        cache.mkdir(parents=True, exist_ok=True)
        for i, j in enumerate(new):
            (cache / f"p{i:02d}.jpg").write_bytes(j)
        (cache / "summary.json").write_text(json.dumps({"old": old, "src": src}))
    return new, old, src


def summary(new, old, src):
    b64 = sum(len(base64.b64encode(j)) for j in new)
    return {
        "photos": len(new),
        "source_total_bytes": sum(src),
        "new_jpeg_total_bytes": sum(len(j) for j in new),
        "new_base64_total_chars": b64,
        "new_jpeg_max_bytes": max(len(j) for j in new),
        "budget_bytes": TOTAL,
        "old_pipeline_jpeg_total_bytes": sum(old),
        "old_pipeline_base64_total_chars": sum(old) // 3 * 4,
        "per_image_new_bytes": [len(j) for j in new],
    }


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base")
    ap.add_argument("--dry", action="store_true")
    ap.add_argument("-n", type=int, default=40)
    ap.add_argument("--cache", help="folder to keep the generated photos in between runs (generating 40 takes ~2 min)")
    a = ap.parse_args()
    new, old, src = make_set(a.n, Path(a.cache) if a.cache else None)
    info = summary(new, old, src)
    print(json.dumps({k: v for k, v in info.items() if k != "per_image_new_bytes"}, indent=1))
    assert info["new_jpeg_total_bytes"] <= TOTAL, "budget exceeded"
    if a.dry or not a.base:
        return
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import spike_canonical as sc
    sc.TOKEN = sc.load_token()
    c = await sc.new_conn(a.base, sc.Rest(a.base), ticket=True)
    snap = await sc.create(c, "default", title=f"{sc.PROBE_TITLE} photos40 {uuid.uuid4().hex[:4]}")
    sid, rev, gen = snap["session_id"], snap["revision"], snap["execution_generation"]
    print("created", sid[:14])
    result = {}
    try:
        r = await c.call("session.mutate", {"session_id": sid, "profile": "default", "request_id": str(uuid.uuid4()),
             "expected_revision": rev, "expected_generation": gen, "operation": "model",
             "payload": {"model": "mistral-small-latest", "provider": "mistral"}}, timeout=120)
        print("model ->", json.dumps(r.get("result") or r.get("error"))[:120])
        t0 = time.time()
        atts = []
        for i, jpg in enumerate(new):
            r = await c.call("image.attach_bytes", {"session_id": sid, "profile": "default",
                 "content_base64": base64.b64encode(jpg).decode(), "filename": f"foto{i + 1:02d}.jpg"}, timeout=60)
            res = r.get("result") or {}
            if not res.get("path"):
                raise SystemExit(f"attach {i + 1} failed: {r.get('error')}")
            atts.append({"path": res["path"], "mime": res.get("mime", "image/jpeg")})
        print(f"40 attach_bytes ok in {time.time() - t0:.1f}s")
        # The gateway counts attachments per message (`session_ingress_media._ATTACHMENT_LIMIT`): try 40, then 11, then 10.
        # An accepted turn is interrupted at once (we only wanted to know that the gateway takes it).
        tries = []
        for n in (40, 11, 10):
            sub = await sc.submit(c, sid, "default", "Wie viele Bilder siehst du? Antworte mit einer Zahl.", attachments=atts[:n])
            res = sub.get("result") or {}
            print(f"prompt.submit with {n} attachments ->", json.dumps(res or sub.get("error"))[:200])
            row = {"attachments": n, "accepted": "error" not in sub, "result": res, "error": sub.get("error")}
            if row["accepted"]:
                # The submit answer carries no generation: the turn's `message.start` event does.
                st = await c.wait(lambda f: bool((sc.ev(f, "message.start") or {}).get("session_id") == sid), 30)
                g = sc.ev(st)["execution_generation"]
                for _ in range(3):
                    ir = await c.call("session.interrupt", {"session_id": sid, "profile": "default", "execution_generation": g})
                    print("  interrupt ->", json.dumps(ir.get("result") or ir.get("error"))[:200])
                    e = (ir.get("error") or {}).get("data") or {}
                    if "result" in ir or e.get("execution_generation") is None or e.get("execution_generation") == g:
                        break
                    g = e["execution_generation"]
                try:
                    done = await c.wait(sc.complete_for(sid), 60)
                    p = sc.ev(done)["payload"]
                    print("  turn ended:", p.get("status"), p.get("outcome"))
                    row["turn_end"] = {"status": p.get("status"), "outcome": p.get("outcome")}
                except asyncio.TimeoutError:
                    print("  no completion within 60 s after interrupt")
                    row["turn_end"] = None
                await c.settle(1.0)
            tries.append(row)
            if row["accepted"]:
                break
        result = {"attached": len(atts), "tries": tries}
        await c.settle(1.0)
    finally:
        rs = await c.call("session.resume", {"session_id": sid, "profile": "default"})
        rr = rs.get("result") or {}
        d = await c.call("session.mutate", {"session_id": rr.get("session_id", sid), "profile": "default", "request_id": str(uuid.uuid4()),
             "expected_revision": rr.get("revision", 0), "expected_generation": rr.get("execution_generation", 0), "operation": "delete", "payload": {}})
        print("delete ->", json.dumps(d.get("result") or d.get("error"))[:150])
        result["deleted"] = "result" in d
        frames = [f for f in c.frames if not (f["frame"].get("method") == "event" and sid not in json.dumps(f["frame"])
                                              and (f["frame"].get("params") or {}).get("type") != "gateway.ready")]
        sc.save("26_photos40", frames, notes="0.9.8: 40 photos sized by the per-message budget (10 MB) in one prompt.submit; interrupted at once; own probe session, mistral-small-latest, deleted afterwards",
                extra={"sizes": info, "outcome": result})
        await c.close()


asyncio.run(main())
