#!/usr/bin/env python3
"""
Probe which Anova Precision Cooker commands a Personal Access Token (PAT) may actually use.

Anova's docs say a PAT may only send CMD_APC_START, CMD_APC_STOP and
CMD_APC_SET_TEMPERATURE_UNIT. This script checks whether the undocumented commands the app
relies on (CMD_APC_SET_TARGET_TEMP, CMD_APC_SET_TIMER) are really refused, by sending them
and reading both the server's RESPONSE status and the next state push.

Safety:
  * The token is read from a file (default ~/.anova_pat) and is never printed.
  * Default mode only runs when the cooker is IDLE (not heating): it nudges the setpoint by
    +1 °C and changes the idle timer, then puts both back. Nothing heats.
  * --cooking mode only runs while a cook is ALREADY running (you started it, cooker in
    water). It nudges the setpoint by +0.5 °C, adds an hour via SET_TIMER, then tries
    re-sending CMD_APC_START with a longer timer, restoring everything afterwards.
  * It never starts a cook from idle and never stops one.

Usage:
  python3 scripts/anova_pat_probe.py               # idle test
  python3 scripts/anova_pat_probe.py --cooking     # running-cook test
  python3 scripts/anova_pat_probe.py --token-file /path/to/file
Requires: pip install websockets
"""
import argparse
import asyncio
import json
import os
import stat
import sys
import time
import uuid
from datetime import datetime, timezone

import websockets

URL = "wss://devices.anovaculinary.io?token={token}&supportedAccessories=APC&platform=android"


def log(msg):
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


class Probe:
    def __init__(self, ws):
        self.ws = ws
        self.cooker = None          # {cookerId, type, name}
        self.state = None           # latest parsed state
        self.state_seq = 0
        self.responses = {}         # requestId -> payload
        self.reader = None

    # ── receiving ────────────────────────────────────────────────────────
    async def read_loop(self):
        async for raw in self.ws:
            try:
                msg = json.loads(raw)
            except ValueError:
                log(f"non-JSON message: {raw[:200]}")
                continue
            cmd = msg.get("command", "")
            payload = msg.get("payload")
            if cmd == "EVENT_APC_WIFI_LIST":
                if isinstance(payload, list) and payload and self.cooker is None:
                    c = payload[0]
                    self.cooker = {"cookerId": c.get("cookerId"), "type": c.get("type"), "name": c.get("name")}
                    log(f"device list: {len(payload)} cooker(s); using '{c.get('name')}' type={c.get('type')}")
            elif cmd == "EVENT_APC_STATE":
                if self.cooker and payload and payload.get("cookerId") not in (None, self.cooker["cookerId"]):
                    continue
                self.state = parse_state(payload or {})
                self.state_seq += 1
            elif cmd.startswith("RESPONSE"):
                self.responses[msg.get("requestId")] = payload
            else:
                log(f"other message: {cmd}")

    # ── helpers ──────────────────────────────────────────────────────────
    async def wait_for(self, cond, timeout):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            if cond():
                return True
            await asyncio.sleep(0.2)
        return cond()

    async def send(self, command, extra, timeout=10):
        rid = str(uuid.uuid4())
        payload = {"cookerId": self.cooker["cookerId"], "type": self.cooker["type"], **extra}
        await self.ws.send(json.dumps({"command": command, "requestId": rid, "payload": payload}))
        log(f"→ {command} {json.dumps(extra)}")
        got = await self.wait_for(lambda: rid in self.responses, timeout)
        resp = self.responses.get(rid) if got else None
        log(f"← RESPONSE {json.dumps(resp) if resp is not None else '(none within %ds)' % timeout}")
        return resp

    async def state_after(self, seq_before, cond, timeout=15):
        """Wait for a state push newer than seq_before that satisfies cond."""
        return await self.wait_for(lambda: self.state_seq > seq_before and cond(self.state), timeout)


def to_c(v):
    if not isinstance(v, dict):
        return None
    if v.get("celsius") is not None:
        return float(v["celsius"])
    if v.get("fahrenheit") is not None:
        return (float(v["fahrenheit"]) - 32) * 5 / 9
    return None


def parse_state(p):
    st = p.get("state") or {}
    nodes = st.get("nodes") or {}
    sensor = nodes.get("waterTemperatureSensor") or {}
    timer = nodes.get("timer") or {}
    started = timer.get("startedAtTimestamp")
    remaining = None
    if started and timer.get("initial") is not None:
        try:
            t0 = datetime.fromisoformat(started.replace("Z", "+00:00"))
            remaining = timer["initial"] - (datetime.now(timezone.utc) - t0).total_seconds()
        except ValueError:
            pass
    return {
        "mode": ((st.get("state") or {}).get("mode") or "").lower(),
        "current": to_c(sensor.get("current")),
        "setpoint": to_c(sensor.get("setpoint")),
        "timer_initial": timer.get("initial"),
        "timer_started": started,
        "timer_remaining": remaining,
        "online": (st.get("systemInfo") or {}).get("online"),
    }


def fmt_state(s):
    rem = s["timer_remaining"]
    return (f"mode={s['mode']} water={s['current']} setpoint={s['setpoint']} "
            f"timer_initial={s['timer_initial']} remaining={'%.0f' % rem if rem is not None else None} "
            f"online={s['online']}")


def verdict(resp, applied):
    status = (resp or {}).get("status") if isinstance(resp, dict) else None
    if applied:
        return "WORKS (cooker state changed)"
    if status and status.lower() != "ok":
        return f"REFUSED (server status '{status}')"
    if status == "ok":
        return "ACKED but NOT applied (no state change seen)"
    return "NO RESPONSE and no state change"


async def test_idle(p, results):
    s0 = dict(p.state)
    orig_sp = round(s0["setpoint"], 1)
    new_sp = round(min(orig_sp + 1.0, 95.0) if orig_sp < 94 else orig_sp - 1.0, 1)

    log(f"TEST 1: CMD_APC_SET_TARGET_TEMP {orig_sp} → {new_sp} °C (idle, nothing heats)")
    seq = p.state_seq
    resp = await p.send("CMD_APC_SET_TARGET_TEMP", {"targetTemperature": new_sp, "unit": "C"})
    ok = await p.state_after(seq, lambda s: s["setpoint"] is not None and abs(s["setpoint"] - new_sp) < 0.15)
    results["SET_TARGET_TEMP (idle)"] = verdict(resp, ok)
    if ok:
        log("restoring setpoint")
        seq = p.state_seq
        await p.send("CMD_APC_SET_TARGET_TEMP", {"targetTemperature": orig_sp, "unit": "C"})
        await p.state_after(seq, lambda s: abs(s["setpoint"] - orig_sp) < 0.15)

    orig_timer = s0["timer_initial"]
    new_timer = 5400 if orig_timer != 5400 else 7200
    log(f"TEST 2: CMD_APC_SET_TIMER initial {orig_timer} → {new_timer} s (idle)")
    seq = p.state_seq
    resp = await p.send("CMD_APC_SET_TIMER", {"timer": new_timer})
    ok = await p.state_after(seq, lambda s: s["timer_initial"] == new_timer)
    results["SET_TIMER (idle)"] = verdict(resp, ok)
    if ok and orig_timer is not None:
        log("restoring timer")
        await p.send("CMD_APC_SET_TIMER", {"timer": orig_timer})


async def test_cooking(p, results):
    s0 = dict(p.state)
    orig_sp = round(s0["setpoint"], 1)
    new_sp = round(orig_sp + 0.5 if orig_sp <= 94.5 else orig_sp - 0.5, 1)

    log(f"TEST 1: CMD_APC_SET_TARGET_TEMP {orig_sp} → {new_sp} °C during the cook")
    seq = p.state_seq
    resp = await p.send("CMD_APC_SET_TARGET_TEMP", {"targetTemperature": new_sp, "unit": "C"})
    ok = await p.state_after(seq, lambda s: s["setpoint"] is not None and abs(s["setpoint"] - new_sp) < 0.15)
    results["SET_TARGET_TEMP (cooking)"] = verdict(resp, ok)
    if ok:
        log("restoring setpoint")
        seq = p.state_seq
        await p.send("CMD_APC_SET_TARGET_TEMP", {"targetTemperature": orig_sp, "unit": "C"})
        await p.state_after(seq, lambda s: abs(s["setpoint"] - orig_sp) < 0.15)

    rem = p.state["timer_remaining"]
    if rem is None:
        log("no running timer — skipping timer tests (start the cook with a timer to test +1h)")
        return
    target_rem = int(rem + 3600)
    log(f"TEST 2: CMD_APC_SET_TIMER remaining {rem:.0f} → {target_rem} s (+1 hour)")
    seq = p.state_seq
    resp = await p.send("CMD_APC_SET_TIMER", {"timer": target_rem})
    ok = await p.state_after(seq, lambda s: s["timer_remaining"] is not None and abs(s["timer_remaining"] - target_rem) < 120)
    results["SET_TIMER (cooking)"] = verdict(resp, ok)
    if ok:
        log("restoring timer")
        await p.send("CMD_APC_SET_TIMER", {"timer": int(p.state["timer_remaining"] - 3600)})
        await asyncio.sleep(3)

    rem = p.state["timer_remaining"]
    sp = round(p.state["setpoint"], 1)
    target_rem = int(rem + 3600)
    log(f"TEST 3: re-send CMD_APC_START (same {sp} °C) with timer {target_rem} s during the cook")
    seq = p.state_seq
    resp = await p.send("CMD_APC_START", {"targetTemperature": sp, "unit": "C", "timer": target_rem})
    ok = await p.state_after(seq, lambda s: s["mode"] == "cook" and s["timer_remaining"] is not None
                             and abs(s["timer_remaining"] - target_rem) < 120)
    results["START while cooking (update timer)"] = verdict(resp, ok)
    if p.state["mode"] != "cook":
        log("!! cooker is no longer cooking after the START test — check it")
    if ok:
        log("restoring timer via CMD_APC_START")
        await p.send("CMD_APC_START", {"targetTemperature": sp, "unit": "C", "timer": int(p.state["timer_remaining"] - 3600)})
        await asyncio.sleep(3)

    await test_start_temp(p, results)


async def test_start_temp(p, results):
    """Change the setpoint of a running cook by re-sending CMD_APC_START, keeping the timer."""
    sp = round(p.state["setpoint"], 1)
    new_sp = round(sp + 0.5 if sp <= 94.5 else sp - 0.5, 1)
    rem = p.state["timer_remaining"]
    t_before = time.monotonic()
    extra = {"timer": int(rem)} if rem is not None else {}
    log(f"TEST 4: re-send CMD_APC_START {sp} → {new_sp} °C during the cook (timer kept)")
    seq = p.state_seq
    resp = await p.send("CMD_APC_START", {"targetTemperature": new_sp, "unit": "C", **extra})
    ok = await p.state_after(seq, lambda s: s["mode"] == "cook" and s["setpoint"] is not None
                             and abs(s["setpoint"] - new_sp) < 0.15)
    results["START while cooking (change temp)"] = verdict(resp, ok)
    if p.state["mode"] != "cook":
        log("!! cooker is no longer cooking after the START test — check it")
    # Restore with the remaining time captured BEFORE the test: right after a START the
    # state push can briefly show no running timer, and a START without a timer while
    # cooking left the cooker idle when this was first run (10:50, 2026-12-17).
    log("restoring setpoint via CMD_APC_START")
    seq = p.state_seq
    if rem is not None:
        extra = {"timer": int(rem - (time.monotonic() - t_before))}
    await p.send("CMD_APC_START", {"targetTemperature": sp, "unit": "C", **extra})
    await p.state_after(seq, lambda s: s["mode"] == "cook" and s["setpoint"] is not None
                        and abs(s["setpoint"] - sp) < 0.15)
    if p.state["mode"] != "cook":
        log("!! cooker is not cooking after restore — restart it from the Anova app")


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cooking", action="store_true", help="test during a running cook")
    ap.add_argument("--only-start-temp", action="store_true", help="with --cooking: run only the START temperature test")
    ap.add_argument("--token-file", default=os.path.expanduser("~/.anova_pat"))
    args = ap.parse_args()

    try:
        token = open(args.token_file).read().strip()
    except OSError as e:
        sys.exit(f"Can't read token file {args.token_file}: {e.strerror}")
    if not token.startswith("anova-"):
        sys.exit("Token file doesn't contain a personal access token (should start with 'anova-').")
    if os.stat(args.token_file).st_mode & (stat.S_IRGRP | stat.S_IROTH):
        log(f"note: {args.token_file} is readable by other users — consider: chmod 600 {args.token_file}")

    log("connecting with personal access token (token not shown)")
    try:
        ws = await websockets.connect(URL.format(token=token), ping_interval=None, open_timeout=15)
    except Exception as e:
        sys.exit(f"Connection failed: {type(e).__name__}: {e}")

    results = {}
    async with ws:
        p = Probe(ws)
        p.reader = asyncio.create_task(p.read_loop())
        try:
            await run_tests(p, ws, args, results)
        finally:
            p.reader.cancel()
            try:
                await p.reader
            except BaseException:
                pass

    print("\n=== RESULTS (personal access token) ===")
    for k, v in results.items():
        print(f"  {k:38} {v}")


async def run_tests(p, ws, args, results):
    if True:
        if not await p.wait_for(lambda: p.cooker is not None, 20):
            code = ws.close_code
            sys.exit(f"No device list within 20 s (socket close code: {code}). "
                     "A close with code 1005 right after connecting means the token was rejected.")
        if not await p.wait_for(lambda: p.state is not None, 20):
            sys.exit("Connected, but no state push within 20 s — is the cooker online?")
        log("state: " + fmt_state(p.state))

        if p.state["online"] is False:
            sys.exit("The cloud reports the cooker as offline — power it on and retry.")
        if args.cooking:
            if p.state["mode"] != "cook":
                sys.exit("--cooking needs a cook already running (start one in water first). Nothing was sent.")
            if args.only_start_temp:
                await test_start_temp(p, results)
            else:
                await test_cooking(p, results)
        else:
            if p.state["mode"] != "idle":
                sys.exit("Cooker is cooking — the idle test won't touch a running cook. "
                         "Use --cooking for that, or stop the cook first. Nothing was sent.")
            await test_idle(p, results)

        log("final state: " + fmt_state(p.state))


if __name__ == "__main__":
    asyncio.run(main())
