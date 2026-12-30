#!/usr/bin/env python3
"""Counterexamples and scoped invariants. Manually transcribed models, see README.md.
'base' is 76d8dff7. 'candidate' never implies that code shipped. No devices or network.
"""
import argparse
from collections import Counter, deque
from itertools import permutations, product
from pathlib import Path
import re
import subprocess
from typing import NamedTuple, Optional

import z3 as z

LO, HI = -(1 << 63), (1 << 63) - 1
counts = Counter()


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def check(name, domain, violation, *, witness=False):
    """Free variables are existential. Require a nonempty domain before UNSAT."""
    s = z.Solver()
    s.set(timeout=30000)
    s.add(*domain)
    require(s.check() == z.sat, f"{name}: empty or unknown domain")
    s.add(violation)
    result = s.check()
    if result == z.unknown:
        raise RuntimeError(f"{name}: {s.reason_unknown()}")
    if result == z.sat:
        m = s.model()
        values = {str(k): m[k].as_signed_long() if z.is_bv(m[k]) else str(m[k]) for k in m}
        require(witness, f"{name}: unexpected counterexample {values}")
        print(f"  SAT {name}: {values}")
    else:
        require(not witness, f"{name}: expected a counterexample")
        print(f"  UNSAT {name}")
    counts[str(result)] += 1


def minimum(a, b):
    return z.If(a < b, a, b)


def maximum(a, b):
    return z.If(a > b, a, b)


def wide(x):
    return z.SignExt(2, x)


def clipped(x):
    return minimum(maximum(x, LO), HI)


def sub_overflow(x, y):
    return ((x ^ y) & (x ^ (x - y))) < 0


def clocks():
    # Two's-complement division truncates toward zero. Z3 % is NOT Java %.
    a, b = z.BitVecs("a b", 64)
    exact = (wide(a) + wide(b)) / 2
    check("W1a before 76d8dff7: midpoint", [], wide((a + b) / 2) != exact, witness=True)
    q = a / 2 + b / 2
    r = z.SRem(a, 2) + z.SRem(b, 2)
    mid = z.If(z.And(q > 0, r == -1), q - 1,
               z.If(z.And(q < 0, r == 1), q + 1, q + r / 2))
    check("W1a base+common: midpoint (two i64 deltas)", [], wide(mid) != exact)
    # Swift takes the quotient/remainder branch only for same-sign overflow.
    overflow = wide(a + b) != wide(a) + wide(b)
    swift_mid = z.If(overflow, q + r / 2, (a + b) / 2)
    check("W1a 7549e4e4: Swift midpoint and fallback intermediate fit", [],
          z.Or(wide(swift_mid) != exact,
               z.And(overflow, wide(q) != wide(a / 2) + wide(b / 2))))

    t1, t2, t3, t4 = z.BitVecs("t1 t2 t3 t4", 64)
    elapsed, processing = t4 - t1, t3 - t2
    local, peer = wide(t4) - wide(t1), wide(t3) - wide(t2)
    da, db = wide(t2) - wide(t1), wide(t3) - wide(t4)
    rtt = elapsed - processing
    times_ok = z.And(peer >= 0, peer <= local, local <= HI)
    valid = z.And(times_ok, da >= LO, da <= HI, db >= LO, db <= HI)
    check("W1a base: invalid RTT accepted on empty window", [t1 == HI, t4 == LO, t2 == 0, t3 == 0],
          z.And(rtt >= 0, z.Not(times_ok)), witness=True)
    check("W1a base: cross-clock wrap despite valid RTT", [times_ok, t1 == LO, t4 == LO, t2 == 0, t3 == 0],
          z.And(rtt >= 0, wide(t2 - t1) != da), witness=True)
    guard = z.And(t4 >= t1, t3 >= t2, elapsed >= 0, processing >= 0, processing <= elapsed,
                  z.Not(sub_overflow(t2, t1)), z.Not(sub_overflow(t3, t4)))
    check("W1a common: sample guard iff wide spec (four i64 times)", [], guard != valid)
    swift_guard = z.And(wide(elapsed) == local, wide(processing) == peer, wide(t2 - t1) == da,
                        wide(t3 - t4) == db, elapsed >= processing, processing >= 0)
    check("W1a 7549e4e4 vs common: identical invalid samples", [], guard != swift_guard)
    check("W1a common: accepted RTT and midpoint inputs exact", [guard],
          z.Or(wide(rtt) != local - peer, wide(t2 - t1) != da, wide(t3 - t4) != db))

    best, sample = z.BitVecs("best sample", 64)
    threshold = maximum(wide(best) * 3, wide(best) + 10_000)
    old = maximum(best * 3, best + 10_000)
    check("W1a before 76d8dff7: false outlier", [best >= 0, sample >= 0],
          z.And(sample > old, wide(sample) <= threshold), witness=True)
    limit3 = z.If(best > HI // 3, HI, 3 * best)
    margin = z.If(best > HI - 10_000, HI, best + 10_000)
    limit = maximum(limit3, margin)
    rejects = z.Int("rejects")
    swift_test = z.And(best <= HI // 3, sample > old, rejects < 8)
    check("W1a 7549e4e4 vs common: same outlier decision and safe evaluated operands",
          [best >= 0, sample >= 0, rejects >= 0, rejects <= 8],
          z.Or(swift_test != z.And(sample > limit, rejects < 8),
               z.And(best <= HI // 3, z.Or(wide(best) * 3 > HI, wide(best) + 10000 > HI))))
    check("W1a base+common: exact saturated limits and strict rejection", [best >= 0, sample >= 0],
          z.Or(wide(limit3) != minimum(wide(best) * 3, HI),
               wide(margin) != minimum(wide(best) + 10_000, HI),
               (sample > limit) != (wide(sample) > threshold)))
    # Explicit BitVecVal keeps both branches at 64 bits.
    endpoint = z.If(a < 0, z.BitVecVal(LO, 64), z.BitVecVal(HI, 64))
    sub = z.If(sub_overflow(a, b), endpoint, a - b)
    add = z.If(((a ^ (a + b)) & (b ^ (a + b))) >= 0, a + b, endpoint)
    check("W1a base: conversion wraps", [], wide(a + b) != clipped(wide(a) + wide(b)), witness=True)
    check("W1a common: both conversions saturate (time, offset i64)", [],
          z.Or(wide(add) != clipped(wide(a) + wide(b)), wide(sub) != clipped(wide(a) - wide(b))))


def network():
    # ACK is monotone. Assume prevAck <= prevSent <= sent. Compare same report.
    raw, ack, sent, prev, dt = z.Ints("report ack sent prevSent dt")
    domain = [LO <= raw, raw <= HI, 0 <= ack, ack <= prev, prev <= sent, sent <= HI]
    android = maximum(ack, raw)
    ios = maximum(ack, minimum(raw, sent))
    check("W1b base Android: ACK exceeds sent", domain, android > sent, witness=True)
    check("W1b base Swift: ACK bounded and monotone", domain, z.Or(ios < ack, ios > sent))
    delivered = ios - ack
    busy = [*domain, dt >= 50_000, dt <= 500_000, delivered + 1500 <= HI,
            prev - ack > delivered + 1500]
    # This witness even satisfies the Swift sent clamp. Both paths can reach
    # the expression in this arithmetic model, not necessarily on a real link.
    check("W1b base both: busy product exceeds i64 despite sent clamp", busy,
          delivered * 8_000_000 > HI, witness=True)
    check("W1b base Swift: delivered+1500 itself may exceed i64", [*domain, dt >= 50000, dt <= 500000],
          delivered + 1500 > HI, witness=True)
    bounded = minimum(delivered, HI // 8_000_000)
    check("W1b candidate: bound delta before busy comparison and scaling", domain,
          z.Or(bounded < 0, bounded + 1500 > HI, bounded * 8_000_000 > HI))
    # Connection.sendBufferBytes: nonnegative int32 video input, all i64 RTT.
    video, rtt = z.Ints("videoBps rttUs")
    rate = (video + 1_548_800) / 8
    used = z.If(rtt > 0, rtt, 100_000)
    args = [video >= 0, video <= 2**31 - 1, rtt >= LO, rtt <= HI]
    check("W1c base Android: RTT product overflow", [*args, video == 8_000_000],
          rate * used * 2 > HI, witness=True)
    product_cap = rate * minimum(used, 10_000_000) * 2
    size = maximum(65536, minimum(maximum(rate * 50 / 1000, product_cap / 1_000_000), 1 << 20))
    ideal = rate * maximum(50000, 2 * used) / 1_000_000
    check("W1c base Swift: products fit, equals exact clamped buffer", args,
          z.Or(rate * 50 > HI, product_cap > HI, size != minimum(1 << 20, maximum(65536, ideal))))


def media():
    frames, pending = z.Ints("frames pending")
    domain = [frames >= 1, frames <= 2**31 - 1, pending >= 1, pending <= HI]
    old = minimum(pending, maximum(0, frames - 240))
    cut = minimum(pending, z.If(frames > 240, frames - 240, frames - frames / 2))
    check("S2 base: cut can stall on one block", [*domain, frames == 240], old == 0, witness=True)
    # Independent specification in terms of the frames that must be left.
    # Z3 Int addition is unbounded. The implementation never adds 1 to INT_MAX.
    budget = z.If(frames <= 240, (frames + 1) / 2, frames - 240)
    expected = z.If(pending < budget, pending, budget)
    check("S2 12fd3451: exact cut, debt decreases, only a singleton may vanish", domain,
          z.Or(cut != expected, cut < 1, cut > frames, cut > pending, pending - cut >= pending,
               (frames == cut) != (frames == 1)))
    j = z.Int("outputFrame")
    remain = frames - cut
    fade = minimum(240, remain)
    check("S2 12fd3451: source indices and crossfade extent", [*domain, j >= 0, j < remain],
          z.Or(j + cut >= frames, j + cut <= j, fade <= 0, (j < fade) != (j < 240),
               z.And(frames <= 240, fade != remain), z.And(frames > 240, fade != 240)))
    # AudioCushion.late: two distinct stalls in 25s, initially STEADY, no slow extra.
    worst, out, extra = z.Ints("worst out extra")
    for mode, base, cap in [("quality", 220000, 620000), ("low_latency", 200000, 500000)]:
        inputs = [worst > 150000, worst <= 1000000, out >= 10000, out <= 100000]
        want = minimum(worst + out + 20000, cap) - base
        check(f"S3 base {mode}: second stall can enter HOLDING with zero extra", inputs,
              maximum(0, want) == 0, witness=True)
        held = z.If(want > 0, want, 0)
        check(f"S3 12fd3451 {mode}: positive entry iff demand exceeds base", inputs,
              z.Or((held > 0) != (worst + out + 20000 > base), held + base > cap))
    # RELEASING, immediately after tick. Slow extra cannot exceed the held extra.
    # A missing measurement stays missing, even if the base is lowered.
    raw, slow, age, resume = z.Ints("rawNeed slow quietUs resumeUs")
    known = z.Bool("knownNeed")
    need = z.If(z.And(known, raw >= 10000), raw, 0)
    release = minimum(extra, maximum(slow, need))
    allowed = z.Not(z.And(need > 150000, release > extra - 10000))
    for mode, base, cap, new_base, new_cap in [
            ("quality -> low", 220000, 620000, 200000, 500000),
            ("low -> quality", 200000, 500000, 220000, 620000)]:
        holding = [extra > 0, extra <= cap - base, slow >= 0, slow <= extra,
                   raw >= -base, raw <= 400000, age >= 0, age <= 50000000]
        enter = z.And(age >= 25000000, allowed)
        # Switch while still holding, with no slow extra to restore on reset.
        # The old cap may have clipped the observed demand. Refill on upgrade.
        wanted = maximum(base + extra, worst + out + 20000)
        kept = maximum(0, minimum(new_cap - new_base, wanted - new_base))
        total = minimum(new_cap, maximum(new_base, wanted))
        check(f"S3 {mode}: holding switch refills or returns to base",
              [*holding, *inputs, slow == 0, age < 25000000],
              z.Or(new_base + kept != total, (kept > 0) != (wanted > new_base)))

        # At exactly 25 s and exactly 10 ms of headroom release is permitted.
        check(f"S3 {mode}: release gate and retained depth", holding,
              z.Or(enter != z.And(age >= 25000000, z.Or(need <= 150000, extra - release >= 10000)),
                   release > extra, release < slow, release < minimum(extra, need)))
        releasing = [*holding, enter]
        if base > new_base:
            check("S3 base RELEASING: unchanged extra exceeds new cap", [*releasing, slow == 0],
                  new_base + release > new_cap, witness=True)
        previous = base + release
        rebased = raw + base - new_base
        new_need = z.If(z.And(known, rebased >= 10000), rebased, 0)
        floor = minimum(new_need, previous - new_base)
        after = minimum(maximum(release, floor), new_cap - new_base)

        # Independent absolute-time reference. Keep the old extra, but cover the
        # measured total as far as the previous total and the new cap permit.
        measured = base + raw
        demand = z.If(z.And(known, measured >= new_base + 10000), measured, new_base)
        target = minimum(new_cap, maximum(new_base + release, minimum(previous, demand)))
        check(f"S3 12fd3451 {mode}: exact target after rebasing", releasing,
              z.Or(new_base + after != target, after < 0, new_base + after > new_cap,
                   after < minimum(release, new_cap - new_base)))
        if base > new_base:
            check("S3 12fd3451: restore 20ms on measured floor up to low cap",
                  [*releasing, known, raw >= 10000, slow == 0],
                  after != minimum(release + 20000, 300000))

        # skipOnResume allows HOLDING to reach cap. Once releasing it stops at
        # the actual target, even when there is still room below the cap.
        bound = z.If(enter, new_base + after, cap)
        skip = maximum(0, resume - bound)
        check(f"S3 {mode}: resume before release or after switch", [*holding, resume >= 0, resume <= HI],
              z.Or(resume - skip != minimum(resume, z.If(enter, target, cap)),
                   skip < 0, skip > resume))


def frames():
    now, prev, last, src = z.Ints("now prev lastPts src")
    gap = z.Int("gap")
    fresh = z.Bool("newFrame")
    gaps = []
    for fps in (24, 30, 60, 120):
        interval = 10**9 // fps
        gaps.append(interval - min(2_000_000, interval // 12))
    check("S4 base both 60fps: next PTS >1s ahead",
          [prev == 10**9, now == prev + 10**9 // 60, src == prev + 10**10, gap == gaps[2]],
          maximum(now, src + gap) - now > 10**9, witness=True)
    inputs = [now > 0, now <= HI, src >= LO, src <= HI, z.Or(*(gap == g for g in gaps))]
    # Isolate the i64 floor calculation. Android guards before addition, Swift
    # uses addingReportingOverflow. Compare with an independent 66-bit sum.
    p, g = z.BitVecs("priorPts minGap", 64)
    top = z.BitVecVal(HI, 64)
    android_floor = z.If(g > top - p, top, p + g)
    swift_floor = z.If(wide(p + g) != wide(p) + wide(g), top, p + g)
    check("S4 80ba4b66/7549e4e4: identical saturated floor for positive i64 last and gap",
          [p > 0, g > 0], z.Or(android_floor != swift_floor,
                               wide(android_floor) != minimum(wide(p) + wide(g), HI)))
    for port, bound in (("Android 80ba4b66", 100_000_000), ("Swift 7549e4e4", 200_000_000)):
        # Positive now and positive src make Android's subtraction representable.
        # Swift's reporting subtraction rejects overflow even on unused input.
        keep = z.And(fresh, src > 0, src - now <= bound)
        if port.startswith("Swift"):
            keep = z.And(keep, now - src <= bound)
        chosen = z.If(keep, src, now)
        check(f"S4 {port}: initial upper bound {bound}ns", inputs, chosen > now + bound)
        step = [*inputs, prev > 0, now >= prev + gap, last > 0, last <= prev + bound, last <= HI]
        pts = maximum(chosen, minimum(HI, last + gap))
        check(f"S4 {port}: saturated gap and inductive upper bound", step,
              z.Or(pts > now + bound, pts - last < minimum(gap, HI - last),
                   pts > HI, z.And(last < HI, pts <= last)))
        check(f"S4 {port}: removing draw-gap assumption allows drift",
              [*inputs, now == prev, last == prev + bound, last <= HI - gap],
              pts > now + bound, witness=True)
    # Historical model only. Current cross_check.py must reject this behavior.
    check("S4 historical Android 35a0763c: i64 endpoint permitted a backward step",
          [*inputs, gap == gaps[2], prev == HI - 100_000_000, last == HI, now == prev + 10**9 // 60],
          maximum(now, last + gap - 2**64) < last, witness=True)


def enumeration(name, cases, fails, *, witness=False):
    cases = list(cases)
    bad = [case for case in cases if fails(case)]
    require(cases and bool(bad) == witness, f"{name}: unexpected violations {bad[:1]}")
    print(f"  ENUM {name}: {len(bad)}/{len(cases)} violations" + (f", e.g. {bad[0]}" if bad else ""))
    counts["enum"] += 1


def discovery():
    # Single original record r0=(A,1), pinned at 1. No anonymous history.
    # Both applyDiscovery functions ignore unmatched strangers (no insertion).
    rounds = [tuple(zip(ids, ips)) for n in range(3)
              for ids in permutations("ABC", n) for ips in permutations((1, 2), n)]
    for android in (False, True):
        def lost(found):
            tv, ip = "A", 1
            known = [f for f in found if f[0] == "A"]
            order = known + ([f for f in found if f[0] != "A"] if android else list(found))
            for other, addr in order:
                if tv != other and addr != ip:
                    continue
                if android:
                    keep = ip == 1 and not any(t != other and a == 1 for t, a in found)
                else:
                    # TvBook.others also sees r0 itself when its ID differs.
                    keep = ip == 1 and tv == other
                tv = other
                if not keep:
                    ip = addr
            return bool(known) and tv != "A"
        enumeration("D1 base " + ("Android" if android else "Swift") + " one settled round",
                    rounds, lost, witness=not android)

    # Two identified records A and B. Delete A. Token-only credential has no
    # tvId, and can currently list either or both addresses.
    for android in (False, True):
        def wrong_delete(case):
            a, b, token_addrs = case
            deleted = a in token_addrs
            if android and b in token_addrs:
                deleted = False
            return deleted != (a in token_addrs and b not in token_addrs)
        enumeration("D2 base " + ("Android" if android else "Swift") + " address-only token",
                    product((1, 2), (1, 2), ((1,), (2,), (1, 2))), wrong_delete, witness=not android)


def bfs(name, initial, transitions, violation, goal, *, witness=False):
    """Exhaust finite graph, count distinct states, check goal reachability and shortest CE."""
    queue = deque([(initial, ())])
    seen = {initial}
    ce = None
    goals = edges = depth = 0
    while queue:
        state, path = queue.popleft()
        depth = max(depth, len(path))
        goals += int(goal(state))
        if violation(state) and ce is None:
            ce = path
        for event, successor in transitions(*state):
            edges += 1
            if successor not in seen:
                seen.add(successor)
                queue.append((successor, path + (event,)))
    require(goals > 0, f"{name}: missing positive control")
    require((ce is not None) == witness, f"{name}: unexpected result, CE={ce}")
    print(f"  BFS {name}: states={len(seen)}, edges={edges}, max shortest depth={depth}, "
          + ("CE=" + " -> ".join(ce) if ce is not None else "no violation"))
    counts["bfs"] += 1


def trust():
    # First accepted ACK with a new key. A PONG already sent can arrive after
    # the phone stops. Persist and commit are each abstract atomic successes.
    for ordered, failed_save, abort in [(False, False, False), (True, False, True),
                                        (True, True, False), (True, True, True)]:
        def step(started, attempted, saved, sent, committed, stopped):
            if sent and not committed:
                yield "TV hears PONG", (started, attempted, saved, sent, True, stopped)
            if stopped:
                return
            yield "phone stops", (started, attempted, saved, sent, committed, True)
            if not started and (not ordered or attempted) and (not abort or saved):
                yield "start", (True, attempted, saved, sent, committed, False)
            if not attempted and (ordered or started):
                yield "save fails" if failed_save else "save", (started, True, not failed_save, sent, committed, False)
            if started and not sent:
                yield "send PONG", (started, attempted, saved, True, committed, False)

        # 01f88047 distinguishes SAVE_FAILED from DELETED and INVALID_ACK.
        # Here the ACK is valid, the target exists, and only the save can fail.
        label = "base Swift" if not ordered else ("01f88047/a2fc72a7" if abort else "ignore failure")
        if abort and failed_save:
            bfs("P1 " + label + " abort on failed save", (False,) * 6, step,
                lambda s: s[0] or s[3] or s[4], lambda s: s[1] and s[5])
            continue
        bfs("P1 " + label + (" (failed save)" if failed_save else ""), (False,) * 6, step,
            lambda s: s[5] and s[4] and not s[2], lambda s: s[4] and s[5],
            witness=not ordered or failed_save)


def retry():
    # Original five-event projection. The baseline does not reset on loss/start.
    def step(phase, switch, conf):
        if phase == 0 and switch == 0:
            yield "observe first", (phase, 1, conf)
        if phase == 0:
            yield "connected", (1, switch, "NONE")
        if phase == 1:
            yield "lost", (2, switch, conf)
        if switch == 1:
            yield "withdraw", (phase, 2, confirmation(conf, "cancel")[0])
        if phase == 2:
            yield "need_confirm", (3, switch, confirmation(conf, "need")[0])
    bfs("S1 base RetryPolicy", (0, 0, "NONE"), step, lambda s: s[2] == "SENT",
        lambda s: s == (3, 2, "WAITING"), witness=True)

    # Insert one delayed first-only decision after observing the first attempt.
    # A switch captures pendingSocket, a candidate cancellation only calls the
    # policy here. Keep the socket identity even when close is delayed.
    def schedules():
        optional_retry = ((), ("need", "start"))
        for kind, prior, again in product(("switch", "candidate"), optional_retry, optional_retry):
            prefix = prior + ("connected", "lost", "start") + again
            for tail in (("need",), ("active", "need", "active"), ("need", "active", "active")):
                events = prefix + tail
                for pos in range(len(prior), len(events) + 1):
                    yield events[:pos] + (kind,) + events[pos:]

    def replay(events, fixed):
        ever = False
        conf = "NONE"
        socket, captured = "first", None
        sent = 0
        for event in events:
            if event in ("connected", "lost"):
                if event == "connected":
                    ever = True
                conf, socket, sent = "NONE", None, 0
                continue
            if event == "start":
                if conf != "WAITING":
                    conf = "NONE"
                socket = "reconnect" if ever else "first"
                continue
            if event == "switch":
                # Same policy, different target. After onConnected the locked
                # recheck fails even if current is null again after onLost.
                if fixed and ever:
                    continue
                captured = socket
            if event in ("candidate", "switch") and fixed and ever:
                continue  # withdrawFirstConfirmationRequest
            if event == "need":
                socket = None
            conf, send = confirmation(conf, event)
            sent += int(send)
        return conf, sent, captured

    def mismatch(events, fixed):
        # Check every prefix after connection. A late cancellation must
        # not pre-empt a later active one even if the final count is one.
        start = events.index("connected") + 1
        for end in range(start, len(events) + 1):
            current = events[start:end]
            need, active = "need" in current, "active" in current
            expected = {(False, False): "NONE", (True, False): "WAITING",
                        (False, True): "WITHDRAWN", (True, True): "SENT"}
            conf, sent, captured = replay(events[:end], fixed)
            if (conf, sent) != (expected[need, active], int(need and active)) or captured == "reconnect":
                return True
        return False

    traces = list(schedules())
    require(len(set(traces)) == 176 and max(map(len, traces)) == 11, "S1 schedule domain changed")
    for fixed in (False, True):
        enumeration("S1 " + ("e440c223" if fixed else "80ba4b66") + " reconnect",
                    traces, lambda events: mismatch(events, fixed), witness=not fixed)

    late = ("connected", "lost", "start", "switch", "need")
    require(replay(late, False) == ("SENT", 1, "reconnect"), "S1 missing pre-fix late switch")
    require(replay(late, True) == ("WAITING", 0, None), "S1 late switch changed reconnect")
    # Positive controls: a guard rejecting every cancellation would fail.
    for kind in ("switch", "candidate"):
        for pair in ((kind, "need"), ("need", kind)):
            require(replay(pair, True)[:2] == ("SENT", 1), f"S1 first pair {pair}")
        for tail, expected in [(("need",), ("WAITING", 0)), (("active", "need"), ("SENT", 1)),
                               (("need", "active"), ("SENT", 1))]:
            events = ("connected", "lost", "start", kind) + tail
            require(replay(events, True) == (*expected, None), f"S1 reconnect {events}")
    require(replay(("connected", "lost", "start", "need", "start", "active"), True)[:2]
            == ("SENT", 1), "S1 WAITING must survive retry")
    for prior in (("active",), ("active", "need")):
        require(replay(("connected", "lost", "start") + prior + ("start", "need"), True)[:2]
                == ("WAITING", 0 if len(prior) == 1 else 1), "S1 stale cancellation across attempts")
    print("  S1 reachable: first cancellation, reconnect WAITING, active before/after NEED, retry WAITING")
    # 9c9f45a2 and a2fc72a7 map both replies to the same policy event.
    # No further attempt is scheduled once cancellation has been requested.
    for reply in ("busy", "need"):
        for prefix in ((), ("busy", "start"), ("need", "start")):
            for tail in (("active", reply), (reply, "active")):
                trace = prefix + tail + ("active",)
                require(replay(trace, True)[:2] == ("SENT", 1), f"S1 cancel exactly once: {trace}")
    withdrawal_rounds()
    withdrawal_orderings()
    withdrawal_settlement()


def confirmation(conf, event):
    # RetryPolicy.sawConfirmationRequest vs withdrawConfirmationRequest.
    if event in ("need", "busy"):
        if conf == "WITHDRAWN":
            return "SENT", True
        return ("WAITING" if conf == "NONE" else conf), False
    if conf == "WAITING":
        return "SENT", True
    return ("WITHDRAWN" if conf == "NONE" else conf), False


def withdrawal_settlement():
    # One approval, already admitted. The same phone may use that approval in
    # a different round. Compare the right to refund, not whether the TV is idle.
    paths = [(), ("fail",), ("ack",), ("ack", "lost"), ("ack", "heard", "lost")]
    cases = []
    for grant, attempt in (("A", "A"), ("A", "B"), (None, None)):
        for path, valid in product(paths, (True, False)):
            cases.append((grant, attempt, path, valid, "absent"))
            byes = ("match", "other-phone", "mixed") + (("other-round",) if attempt else ())
            for pos, bye in product(range(len(path) + 1), byes):
                cases.append((grant, attempt, path[:pos] + ("bye",) + path[pos:], valid, bye))

    def mismatch(case, policy):
        grant, attempt, events, valid, bye = case
        other = "B" if attempt == "A" else "A"
        tag = {"match": attempt, "other-round": other, "other-phone": attempt,
               "mixed": None if attempt else "A", "absent": None}[bye]
        owner = grant if policy == "ac4023b9" else attempt
        held = "pending"
        for event in events:
            if event == "bye":
                if bye == "other-phone" or tag != owner:
                    continue
                if (held == "approved" or policy == "settlement"
                        or policy == "pending-only" and held == "pending"):
                    held = None
            elif event == "ack" and held == "pending":
                held = "unheard"
            elif event == "heard":
                held = None
            elif event in ("fail", "lost") and held:
                held = "approved"
        # Two observations on separate runs: immediately retry, or leave the TV.
        # Expired grants are cleared before either observation.
        actual = (valid and held == "approved", valid and held in ("pending", "approved"))
        eligible = valid and bye != "match" and "heard" not in events
        restored = eligible and ("fail" in events or "lost" in events)
        expected = (restored, restored or (eligible and "ack" not in events))
        return actual != expected

    for policy in ("ac4023b9", "pending-only", "settlement"):
        enumeration("P8 approval refund and silent loss, " + policy, cases,
                    lambda case: mismatch(case, policy), witness=policy != "settlement")
    successor_settlement()


def successor_settlement():
    # A is active, approved and unheard. B (same source, new waitId) has
    # already been admitted. closeA publishes the disconnect before cleanupA
    # takes the Hub lock. Include failB while A is still live as a control.
    cases = []
    for bye in (("byeB",), ()):
        for events in permutations(("closeA", "cleanupA", "failB") + bye):
            if events.index("cleanupA") < events.index("closeA"):
                continue
            cases.append(events)
            cases.append(events + ("exit",))
            # Also leave after the failed handoff but before delayed cleanup.
            if events[-1] == "cleanupA" and events.index("closeA") < events.index("failB"):
                cases.append(events[:-1] + ("exit", "cleanupA"))

    def trace(events, *, settle_failure=True, page="owner", settle_pending=True,
              settle_single=True, heard=False, bye_written=False):
        pending = successor = True
        awaiting = not heard
        closed = exit_denied = exited = acked = False
        current = "A"
        leave = True  # M1 calls onTvExit directly. R2 first checks the page.
        consumed = approved = None

        def finish_approval():
            nonlocal awaiting, consumed, approved
            if not awaiting:
                return
            awaiting = False
            if not pending:
                approved = "A"
            elif successor:
                consumed = "B"

        for event in events:
            if event == "closeA":
                closed = True
            elif event == "cleanupA" and current == "A":
                finish_approval()
                current = None
            elif event == "byeB":
                successor = False
                if consumed == "B":
                    consumed = None
                if approved == "B":
                    approved = None
            elif event == "ackB":
                acked = True
            elif event == "activate":
                if acked and not exited:
                    finish_approval()
                    consumed = None
                    current = "B"
                pending = False
            elif event == "failB":  # cancelAdmit, separate from the failed write
                if settle_failure and closed and current == "A":
                    finish_approval()
                if consumed:
                    approved, consumed = consumed, None
                successor = pending = False
            elif event == "stop":
                leave = page == "owner" or current is not None or (page == "replacement" and pending)
            elif event == "exit" and leave:
                if closed and current == "A" and (settle_pending if pending else settle_single):
                    finish_approval()
                exited = True  # exit generation, even before the socket closes
                exit_denied = bool(consumed or approved)
                if pending and bye_written:
                    exit_denied = False
                awaiting = False
                approved = consumed = current = None
        return approved, exit_denied, exited, current == "B"

    def mismatch(events, fixed):
        # Specification depends on when A disconnected, never on cleanup.
        # Only a failed handoff of a closed A moves the refund right to B.
        owner = "B" if events.index("closeA") < events.index("failB") else "A"
        if owner == "B" and "byeB" in events:
            owner = None
        expected = (None, bool(owner)) if "exit" in events else (owner, False)
        # The historical M1 branch also predates settlement at exit.
        return trace(events, settle_failure=fixed, settle_single=fixed)[:2] != expected

    enumeration("P8 M1 delayed cleanup before fix", cases,
                lambda events: mismatch(events, False), witness=True)
    enumeration("P8 M1 settle closed A before refunding B", cases,
                lambda events: mismatch(events, True))

    # R2: separate the page decision (ordinary Home, no end card, saver or
    # newer page) from the Hub exit. Interleave both with every handshake
    # phase. closeA can be spontaneous or initiated by activate itself.
    homes = []
    for ack, completion in (("ackB", "activate"), ("writeFailed", "failB")):
        for bye in ((), ("byeB",)):
            for events in permutations(("closeA", "cleanupA", ack, completion, "stop", "exit") + bye):
                at = events.index
                if at("closeA") > at("cleanupA") or at(ack) > at(completion) or at("stop") > at("exit"):
                    continue
                if completion == "activate" and at("activate") < min(at("closeA"), at("exit")):
                    continue  # activation commits only after closing A, or aborts on exit
                # Exit can win even before the ACK write. When it does, the
                # pending socket may successfully send tv_exit instead.
                can_deliver = at("exit") < at(completion) and (ack == "ackB" or at("exit") < at(ack))
                for heard, delivered in product((False, True), (False, True) if can_deliver else (False,)):
                    homes.append((events, heard, delivered))

    def home_mismatch(case, **policy):
        events, heard, delivered = case
        before = events[:events.index("exit")]
        # The last page is still showing A. Even if B already failed and
        # refunded the approval, the page must settle it on Home.
        # Healthy current phones are excluded. A disconnected while B was
        # pending transfers its right to B regardless of cleanup timing.
        eligible = not heard and "closeA" in before and "activate" not in before
        # If B already failed before A disconnected, A owns the refund.
        # Its eligibility never depends on when cleanup obtains the lock.
        if "failB" not in events[:events.index("closeA")]:
            eligible &= "byeB" not in before
        _, denied, exited, active = trace(events, heard=heard, bye_written=delivered, **policy)
        return active or not exited or denied != (eligible and not delivered)

    enumeration("P8 R2-1 page checks current only", homes,
                lambda case: home_mismatch(case, page="current"), witness=True)
    enumeration("P8 R2-2 exit skips pending transfer", homes,
                lambda case: home_mismatch(case, settle_pending=False), witness=True)
    enumeration("P8 R3 page checks current or pending replacement", homes,
                lambda case: home_mismatch(case, page="replacement"), witness=True)
    enumeration("P8 R4 exit skips closed A after B already failed", homes,
                lambda case: home_mismatch(case, settle_single=False), witness=True)
    enumeration("P8 R2 Home, ACK, activation and exit delivery", homes, home_mismatch)
    player_notifications()


def player_notifications():
    # A is shown, with one valid approval and no first message. The same
    # phone can retry before or after cleanup, including a second handoff
    # while the UI still shows A. Drain the main queue at each boundary.
    paths = [("cleanupA",)]
    for prefix in (("cleanupA", "admitB"), ("admitB", "cleanupA")):
        for tail in ((), ("refundB",), ("activateB",), ("activateB", "closeB"),
                     ("activateB", "closeB", "cleanupB"),
                     ("activateB", "admitC", "closeB", "cleanupB")):
            paths.append(prefix + tail)
    cases = set()
    for path in paths:
        for drains in product((False, True), repeat=len(path)):
            steps = ()
            for event, drain in zip(path, drains):
                steps += (event,)
                if drain and event.startswith(("cleanup", "refund", "activate", "close")):
                    steps += ("drain",)
            for mode in ("home", "saver", "stay"):
                events = (("cover",) if mode == "saver" else ()) + steps
                if mode != "stay":
                    events += ("home" if mode == "home" else "watchTick",)
                if "admitC" in path:
                    events += ("activateC",)
                elif "admitB" in path and "activateB" not in path and "refundB" not in path:
                    events += ("activateB",)
                elif path[-1] in ("cleanupA", "refundB") and mode != "stay":
                    events += ("retry",)
                events += ("drain",)
                if mode != "stay":
                    events += ("freshCast", "drain")
                cases.add(events)

    # No B. A closes first, but cleanup can run before exit, between exit
    # and retry, or after the retry. Include a first message or withdrawal
    # before disconnect as controls (neither leaves a refundable approval).
    single = []
    for prior in ((), ("heardA",), ("withdrawA",)):
        for cover, leave in (((), "home"), (("cover",), "watchTick")):
            for steps in (("cleanupA", leave, "retry"), (leave, "cleanupA", "retry"),
                          (leave, "retry", "cleanupA")):
                single.append(cover + prior + ("closeA",) + steps + ("drain", "freshCast", "drain"))

    def mismatch(events, *, owned=True, check_live=True, settle_single=True):
        current = shown = "A"
        pending = replacing = None
        approval = "live"
        generation = 0
        admitted = {"A": generation}
        closed = set()
        queue = deque()
        watching = end_card = left = denied = False
        launches = []
        for event in events:
            if event.startswith("admit"):
                pending, replacing = event[-1], current
                admitted[pending] = generation
                if approval == "refunded":
                    approval = "consumed"
            elif event in ("heardA", "withdrawA"):
                approval = None
            elif event in ("closeA", "closeB"):
                closed.add(event[-1])
            elif event.startswith("cleanup"):
                session = event[-1]
                closed.add(session)
                current = None
                if approval == "live" and admitted[session] == generation:
                    approval = "consumed" if pending else "refunded"
                if not pending:
                    queue.append("end")
            elif event == "refundB":
                if replacing:
                    queue.append("end")
                pending = replacing = None
                approval = "refunded"
            elif event.startswith("activate"):
                if admitted[pending] == generation and pending not in closed:
                    current = pending
                    approval = "live"
                    queue.append(current)
                pending = replacing = None
            elif event == "cover":
                watching = True  # screen saver covers A, listener detached
            elif event in ("home", "watchTick"):
                left = True
                responsible = admitted[shown] == generation if owned else current is not None or replacing == shown
                if end_card or responsible:
                    if current in closed and approval == "live" and (pending or settle_single):
                        approval = "consumed" if pending else "refunded"
                    generation += 1
                    denied = approval in ("refunded", "consumed")
                    approval = None
                    if pending:
                        closed.add(pending)
                        denied = False  # writable ACK path, tv_exit delivered
                    if current:
                        closed.add(current)
                        current = None
            elif event == "retry":
                # Only silent, unwithdrawn loss should receive an idle denial.
                # For withdrawal the next request belongs to a fresh round.
                if denied != ("heardA" not in events and "withdrawA" not in events):
                    return True
                denied = False
            elif event == "freshCast":
                if current:
                    return True
                current = "new"  # separately authorized after Home
                admitted[current] = generation
                queue.append(current)
            elif event == "drain":
                while queue:
                    session = queue.popleft()
                    if session == "end":
                        if not watching and not left:
                            end_card = True
                    elif admitted[session] == generation:
                        if check_live and (session != current or session in closed):
                            continue
                        launches.append(session)
                        if session in closed or (left and session != "new"):
                            return True
                        if not watching and not left:
                            shown, end_card = session, False
        if left:
            return generation != 1 or launches.count("new") != 1
        return current is not None and current not in closed and launches.count(current) != 1

    histories = sorted(cases)
    enumeration("P8 R3 cleanup before page delivery, old ownership", histories,
                lambda events: mismatch(events, owned=False), witness=True)
    enumeration("P8 R3 queued launch with generation check only", histories,
                lambda events: mismatch(events, check_live=False), witness=True)
    enumeration("P8 R3 page ownership, refund retry and live launch", histories, mismatch)
    enumeration("P8 R4 single A, exit skips settlement", single,
                lambda events: mismatch(events, settle_single=False), witness=True)
    enumeration("P8 R4 single A, close, exit, cleanup and retry", single, mismatch)


def withdrawal_orderings():
    # One source, no eviction. Admit A once or leave its first
    # already-read HELLO pending. The later B is visible before the TV action.
    # Histories differ only in when the TV learns that A cannot return.
    def trace(case, policy):
        initial, target, events = case
        owner = approved = spent = None
        active = None
        retired = set()
        first_read = {}
        states = []
        for step, event in enumerate(events):
            if event in ("A", "B", "retryA", "retryB"):
                tag = event[-1]
                read = {"A": 1, "B": 3, "retryA": 4 if initial == "later-read" else 2, "retryB": 5}[event]
                # Specification: after B or A's BYE, omit the old A packet entirely.
                if policy == "oracle" and event == "retryA":
                    prior = events[:step]
                    if "B" in prior or "byeA" in prior:
                        states.append(states[-1])
                        continue
                if policy == "history" and tag != active and read < max(first_read.values(), default=0):
                    retired.add(tag)
                if tag not in retired:
                    if policy == "history" and active and active != tag:
                        retired.add(active)
                    first_read.setdefault(tag, read)
                    active = tag
                    if approved:
                        spent, approved = tag, None
                    else:
                        owner = (tag, "busy" if target == "busy" else "prompt", step)
            elif event == "approve":
                if owner and owner[1] == "prompt":
                    approved, owner = owner[0], None
            else:
                tag = event[-1]
                if policy in ("bye-only", "history"):
                    retired.add(tag)
                if owner and owner[0] == tag:
                    owner = None
                if approved == tag:
                    approved = None
            # A15 would include any surviving prompt, queued entry or unused approval.
            states.append((owner, approved, spent))
        return states

    cases = []
    for initial, target in product(("held-retry", "later-read", "held-first"), ("prompt", "busy", "approval")):
        action = "approve" if target == "approval" else "byeB"
        for order in permutations(("retryA", "byeA", "B", action)):
            if order.index("B") < order.index(action):
                events = (() if initial == "held-first" else ("A",)) + order
                if action == "approve":
                    events += ("retryB",)
                cases.append((initial, target, events))
    for policy in ("last-hello", "bye-only", "history"):
        enumeration("P8 reordered HELLO and BYE, " + policy, cases,
                    lambda case: trace(case, policy) != trace(case, "oracle"),
                    witness=policy != "history")


def withdrawal_rounds():
    # Independent P8 connections. Fix one source key, two distinct rounds.
    # After refresh a prompt and its unused approval carry the latest tag.
    # A queued entry uses the last HELLO tag, even with no visible prompt.
    def mismatch(case):
        sender, receiver, record, late = case
        old, new = ("sleep", "wake") if sender else (None, None)
        incoming = old if late else new
        prompt = seen = old
        if record == "busy":
            seen = new
        else:
            prompt = new
        approval = prompt if record == "approved" else None
        stored = {"busy": seen, "prompt": prompt, "approved": approval}[record]
        removed = not receiver or stored == incoming
        # The ideal outcome depends on causal order, including on legacy peers.
        return removed == late

    def cases(both_new):
        return [c for c in product((False, True), (False, True), ("prompt", "approved", "busy"),
                                  (False, True)) if (c[0] and c[1]) == both_new]

    enumeration("P8 tagged phone and TV", cases(True), mismatch)
    legacy = cases(False)
    require(all(mismatch(c) == c[3] for c in legacy), "P8 legacy: only stale delivery must fail")
    enumeration("P8 at least one legacy peer, delayed withdrawal can erase next round",
                legacy, mismatch, witness=True)


def approval():
    # s is admitted with unexpired approval, not forgotten. Exit processes
    # consumed approvals for a non-current/closed s. It does NOT null current.
    for policy in ("base", "candidate current only", "candidate exit generation"):
        def step(current, heard, exit_seen, ended, approved):
            if not exit_seen and not current:
                yield "exit clears consumed", (current, heard, True, ended, False)
            if not ended:
                if current:
                    yield "replace", (False, heard, exit_seen, False, approved)
                if not heard:
                    yield "phone heard", (current, True, exit_seen, False, approved)
                restore = not heard
                if policy == "candidate current only":
                    restore &= current
                if policy == "candidate exit generation":
                    restore &= not exit_seen
                yield "disconnect callback", (False, heard, exit_seen, True, approved or restore)
        bfs("P3 " + policy + " (replaced s)", (True, False, False, False, False), step,
            lambda s: s[2] and s[4], lambda s: s[3] and s[4] and not s[2], witness=policy == "base")

    # If already closed but current still points to s, exit passes null to the
    # policy. Being current alone then cannot distinguish the stale callback.
    for generation in (False, True):
        def closed(exited, ended, approved):
            if not exited:
                yield "exit sees closed s", (True, ended, False)
            if not ended:
                yield "disconnect while current", (exited, True, not (generation and exited))
        bfs("P3 closed s " + ("candidate generation" if generation else "current check alone"),
            (False, False, False), closed, lambda s: s[0] and s[2], lambda s: s[2], witness=not generation)


def compensation():
    # Only durable steps, with initially nonzero setting. Unpair and recovery
    # succeed. Atomic metadata still leaves the external write ambiguous.
    for atomic in (False, True):
        def step(pc, orig, by_us, pending, owner):
            if pc in ("init", "saved", "marked", "prepared", "written"):
                yield "interrupt", ("stop", orig, by_us, pending, owner)
            if pc == "init":
                if atomic:
                    yield "atomic metadata", ("prepared", True, True, "ON", owner)
                else:
                    yield "save original", ("saved", True, False, None, owner)
            if pc == "saved":
                yield "byUs", ("marked", orig, True, None, owner)
            if pc == "marked":
                yield "pending ON", ("prepared", orig, by_us, "ON", owner)
            if pc == "prepared":
                yield "helper writes zero", ("written", orig, by_us, pending, "app")
            if pc == "written":
                yield "clear pending", ("stop", orig, by_us, None, owner)
            if pc == "stop":
                if owner is None:
                    yield "user sets zero", ("stop", orig, by_us, pending, "user")
                yield "beginUnpair", ("unpair", orig, by_us, "OFF" if by_us or pending == "ON" else pending, owner)
            if pc == "unpair" and pending == "OFF" and owner:
                yield "resumeNoExpiry restores original", ("restored", orig, False, None, owner)
        bfs("V1 " + ("candidate atomic metadata" if atomic else "base three writes"),
            ("init", False, False, None, None), step,
            lambda s: s[0] == "restored" and s[4] == "user",
            lambda s: s[0] == "restored" and s[4] == "app", witness=True)


    expiry_checks()


DEFAULT = "\x00default"  # VdBuiltinEngine.Prefs encodes an absent system key.


class Expiry(NamedTuple):
    # Observable timeout and durable Prefs projection. None means system default.
    actual: Optional[str]
    original: Optional[str] = None
    confirmed: bool = False
    pending: Optional[str] = None

    @classmethod
    def reload(cls, actual, prefs):
        # 9430f57c ExpiryRecord. Presence of a legacy false flag also matters.
        source = prefs.get("no_expiry_confirmed")
        raw = prefs.get("no_expiry_original")
        step = prefs.get("no_expiry_pending")
        legacy = "no_expiry_by_us" in prefs
        suspect = prefs.get("no_expiry") in ("ON_BY_MIRROR", "ON_UNVERIFIED")
        valid = raw == DEFAULT or (isinstance(raw, str) and
                                   re.fullmatch("[0-9]{1,18}", raw) is not None and int(raw) > 0)
        original = raw if valid and raw != DEFAULT else None
        if source is True and not legacy and valid and step in (None, "OFF"):
            return cls(actual, original, True, step)
        if not legacy and "no_expiry_confirmed" not in prefs and "no_expiry_original" not in prefs and step == "OFF":
            return cls(actual, pending="DEFAULT_OFF")
        if source is False and not legacy and valid:
            if step in ("OFF", "DEFAULT_OFF"):
                return cls(actual, original, False, "DEFAULT_OFF")
            if step == "ON":
                return cls(actual, original, False, "ON")
            if step is None and raw == DEFAULT and not suspect:
                return cls(actual)
        if legacy or source is not None or raw is not None or step is not None or suspect:
            return cls(actual, original, False, "VERIFY")
        return cls(actual)


def unpair(s):
    if s.pending == "ON":
        return s._replace(pending="VERIFY")
    if s.confirmed:
        return s._replace(pending="OFF")
    return s  # retain VERIFY and explicit DEFAULT_OFF


def resume(s):
    """Yield crash boundaries. Successful helper write includes readback."""
    if s.pending == "VERIFY":
        if s.actual != "0":
            yield "CLEAR", Expiry(s.actual)
    elif s.pending == "ON":
        yield "CHECK", s
        if s.actual != s.original:
            yield "CHANGED", s._replace(pending="VERIFY") if s.actual == "0" else Expiry(s.actual)
            return
        s = s._replace(actual="0")
        yield "WRITE_ZERO", s
        yield "CONFIRM", s._replace(confirmed=True, pending=None)
    elif s.pending in ("OFF", "DEFAULT_OFF"):
        yield from restore(s, manual=False)


def restore(s, manual):
    # VdCompensation.restore. Model only helper values in the numeric input domain.
    if not manual and not s.confirmed and s.pending != "DEFAULT_OFF":
        return
    s = s._replace(pending="OFF" if s.confirmed else "DEFAULT_OFF")
    yield "PLAN_RESTORE", s
    yield "READ_RESTORE", s
    if s.actual == "0" or (manual and s.actual is not None and int(s.actual) == 0):
        if s.actual != "0" and s.confirmed:
            s = Expiry(s.actual, pending="DEFAULT_OFF")
            yield "REPLAN_DEFAULT", s
        s = s._replace(actual=s.original if s.confirmed else None)
        yield "RESTORE", s
    yield "CLEAR", Expiry(s.actual)


def expiry_prefix(original):
    # VdExpiryCrashTest.Cut, no external changes until the interruption.
    yield "READ", Expiry(original)
    s = Expiry(original, original, False, "ON")
    yield "PLAN", s
    for cut, s in resume(s):
        yield cut, s
    s = unpair(s)
    yield "PLAN_UNPAIR", s
    yield "REVOKE_AUTO", s  # independent auto setting omitted
    yield from resume(s)


def recover(s, reopen):
    writes = []
    for action in (("resume",) if reopen else ()) + ("unpair", "resume", "resume"):
        if action == "unpair":
            s = unpair(s)
        else:
            for cut, s in resume(s):
                if cut in ("WRITE_ZERO", "RESTORE"):
                    writes.append(cut)
    return s, writes


def expiry_checks():
    originals = (None, "604800000")
    unconfirmed = ("READ", "PLAN", "CHECK", "WRITE_ZERO")
    before_restore = ("CONFIRM", "PLAN_UNPAIR", "REVOKE_AUTO", "PLAN_RESTORE", "READ_RESTORE")
    cuts = unconfirmed + before_restore + ("RESTORE", "CLEAR")
    prefixes = {v: dict(expiry_prefix(v)) for v in originals}
    for original, states in prefixes.items():
        require(tuple(states) == cuts, "V1 missing interruption boundary")
        require(states["WRITE_ZERO"] == Expiry("0", original, False, "ON")
                and states["CONFIRM"] == Expiry("0", original, True)
                and states["RESTORE"] == Expiry(original, original, True, "OFF"),
                "V1 write, confirmation and clearing must remain distinct")

    def mismatch(case):
        original, cut, change, reopen = case
        saved = prefixes[original][cut]
        s = Expiry.reload(saved.actual, {"no_expiry_original": saved.original or DEFAULT,
                                         "no_expiry_confirmed": saved.confirmed,
                                         "no_expiry_pending": saved.pending})
        require(s == saved, f"V1 new-format reload changed state at {cut}")
        if change != "unchanged":
            s = s._replace(actual=change)
        end, writes = recover(s, reopen)
        if change != "unchanged":
            if change == "0" and cut in ("PLAN", "CHECK", "WRITE_ZERO"):
                return bool(writes) or end != Expiry("0", original, False, "VERIFY")
            return bool(writes) or end != Expiry(change)
        if cut == "WRITE_ZERO":
            return bool(writes) or end != Expiry("0", original, False, "VERIFY")
        expected = original
        if cut in ("PLAN", "CHECK") and reopen:
            return writes != ["WRITE_ZERO", "RESTORE"] or end != Expiry(expected)
        return writes != (["RESTORE"] if cut in before_restore else []) or end != Expiry(expected)

    def cases(changes, boundaries=cuts):
        return product(originals, boundaries, changes, (False, True))

    enumeration("V1 9430f57c no change / different nonzero",
                cases(("unchanged", "900000000")), mismatch)
    enumeration("V1 9430f57c user zero before confirmation or after clear",
                cases(("0",), unconfirmed + ("CLEAR",)), mismatch)

    # Compare histories with the same *observations*, not just equal outputs.
    # With ON but no confirmation the app's zero remains; once confirmed,
    # a user's zero looks like the app's and gets overwritten, even if a
    # previous restore succeeded but crashed before clearing OFF.
    for original in originals:
        states = prefixes[original]
        require(states["PLAN"]._replace(actual="0") == states["WRITE_ZERO"],
                "V1 pending histories differ")
        require(states["RESTORE"]._replace(actual="0") == states["READ_RESTORE"],
                "V1 OFF histories differ")
    ambiguous = list(cases(("0",), before_restore + ("RESTORE",)))
    for original, cut, change, reopen in ambiguous:
        s = prefixes[original][cut]._replace(actual=change)
        require(recover(s, reopen) == (Expiry(original), ["RESTORE"]),
                f"V1 missing same-value CE at {cut}")
    enumeration("V1 9430f57c preserve user zero after confirmation before clear",
                ambiguous, mismatch, witness=True)

    def legacy_mismatch(case):
        actual, by_us, pending, reopen = case
        s = Expiry.reload(actual, {"no_expiry_by_us": by_us, "no_expiry_original": "604800000",
                                   "no_expiry_pending": pending})
        end, writes = recover(s, reopen)
        expected = Expiry(actual, "604800000", False, "VERIFY")
        return s != expected or bool(writes) or end != (expected if actual == "0" else Expiry(actual))

    enumeration("V1 9430f57c legacy flag (including false), never write",
                product((None, "0", "900000000"), (False, True), (None, "ON", "OFF"), (False, True)),
                legacy_mismatch)
    def default_off_mismatch(case):
        prefs, actual, reopen = case
        s = Expiry.reload(actual, prefs)
        expected = (Expiry(None), ["RESTORE"]) if actual == "0" else (Expiry(actual), [])
        return s.pending != "DEFAULT_OFF" or s.confirmed or recover(s, reopen) != expected

    explicit = [{"no_expiry_pending": "OFF"}]
    explicit.extend({"no_expiry_confirmed": False, "no_expiry_original": original,
                     "no_expiry_pending": step}
                    for original, step in product((DEFAULT, "604800000"), ("OFF", "DEFAULT_OFF")))
    enumeration("V1 9430f57c explicit OFF survives upgrade and unpair",
                product(explicit, (None, "0", "00", "900000000"), (False, True)), default_off_mismatch)

    def uncertain_mismatch(case):
        prefs, actual, reopen = case
        s = Expiry.reload(actual, prefs)
        end, writes = recover(s, reopen)
        return (s.confirmed or s.pending != "VERIFY" or bool(writes)
                or end != (s if actual == "0" else Expiry(actual)))

    uncertain = [{"no_expiry_original": DEFAULT, "no_expiry_pending": "OFF"},
                 {"no_expiry": "ON_BY_MIRROR"}, {"no_expiry": "ON_UNVERIFIED"}]
    for step in ("ON", "OFF", "garbage"):
        for fields in ({"no_expiry_confirmed": False}, {"no_expiry_confirmed": True},
                       {"no_expiry_original": 0},
                       {"no_expiry_confirmed": "true", "no_expiry_original": "604800000"},
                       {"no_expiry_confirmed": True, "no_expiry_original": "0"}):
            uncertain.append(dict(fields, no_expiry_pending=step))
    enumeration("V1 9430f57c ambiguous history, cache or malformed record",
                product(uncertain, (None, "0", "900000000"), (False, True)), uncertain_mismatch)

    def manual_mismatch(case):
        prior, actual = case
        path = list(restore(prior._replace(actual=actual), manual=True))
        written = [s.actual for step, s in path if step == "RESTORE"]
        if actual == "0":
            expected = [prior.original if prior.confirmed else None]
        elif actual == "00":
            expected = [None]
        else:
            expected = []
        return written != expected or path[-1] != ("CLEAR", Expiry(expected[0] if expected else actual))

    prior = [Expiry(None), Expiry(None, "604800000", False, "VERIFY"),
             Expiry(None, "604800000", True), Expiry(None, None, True)]
    enumeration("V1 9430f57c manual off now",
                product(prior, (None, "0", "00", "900000000")), manual_mismatch)
    readback_checks()


def readback_checks():
    """VdExpiryReplayTest: a different helper sample precedes reselection and reload."""
    def observe(s, value):
        if s.pending == "ON":
            if value == s.original:
                return s
            if value == "0":
                return s._replace(pending="VERIFY")
        return Expiry(s.actual) if value != "0" and (s.confirmed or s.pending) else s

    def replay(case, raw):
        action, reply = case
        # Start just after persisting the write plan. The user then selects
        # the pre-write value again before refresh (or before the next load).
        original = "3600000"
        if action == "on":
            s = Expiry(original, original, False, "ON")
        else:
            owned = Expiry("0", original, True)
            s = unpair(owned) if action == "unpair" else owned._replace(pending="OFF")
        before = s.actual
        # A missing reply is not the helper's literal "null" (confirmed absence).
        if raw and reply is not None:
            s = observe(s, None if reply == "null" else reply)
        if action != "unpair":
            s = observe(s, before)
        prefs = {"no_expiry_original": s.original or DEFAULT,
                 "no_expiry_confirmed": s.confirmed, "no_expiry_pending": s.pending}
        loaded = Expiry.reload(before, prefs)
        writes = [step for step, _ in resume(loaded) if step in ("WRITE_ZERO", "RESTORE")]
        return bool(writes)

    actions = ("on", "off", "unpair")
    cases = list(product(actions, ("7200000", "00", "null")))
    require(all(replay(case, False) for case in cases), "V1 lost legacy readback witness")
    enumeration("V1 c73b4542 boolean loses different sample", cases,
                lambda case: replay(case, False), witness=True)
    enumeration("V1 efcfdaab observed change prevents stale replay", cases,
                lambda case: replay(case, True))
    # No intermediate information: the same plan and current value can also
    # result from a write that never took effect. Retrying it is intentional.
    missing = list(product(actions, (None,)))
    require(all(replay(case, True) for case in missing), "V1 missing unobserved reselection witness")
    enumeration("V1 efcfdaab lost reply cannot exclude reselection", missing,
                lambda case: replay(case, True), witness=True)


def nonce_slots():
    # Abstract distinct symbols only. One issue, one accept attempt, inspect slots.
    # Test both prior slots, TTL boundaries and boot changes with a reliable store.
    def mismatch(case):
        age, reboot, offered = case
        resume, launch = "R", None if reboot else "L"
        active = launch if 0 <= age <= 30000 else None
        accepted = offered in (resume, active)
        if accepted:
            resume, launch = "new", None
        expected = offered == "R" or (offered == "L" and not reboot and age in (0, 29999, 30000))
        return accepted != expected or (accepted and any(old in (resume, launch) for old in ("L", "R")))
    enumeration("V3 base slot rotation, single accept", product(
        (-1, 0, 29999, 30000, 30001), (False, True), ("R", "L", "other")), mismatch)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", action="store_true", help="also run V3 against checked-out Java sources")
    args = parser.parse_args()
    print(f"Z3 {z.get_version_string()} | handwritten models | base=76d8dff7 | S1=e440c223 "
          "P8=9c9f45a2/a2fc72a7+c73b4542/0f2158ef+ac4023b9/868a17b4 V1=9430f57c+efcfdaab | candidates hypothetical")
    print("SAT = expected witness, UNSAT = no violation in stated domain. See README for assumptions.")
    for group in (clocks, network, media, frames, discovery, trust, retry, approval, compensation, nonce_slots):
        group()
    print("Completed model checks:", dict(counts))
    if args.java:
        print("Running V3 Java checks on the current checkout.", flush=True)
        subprocess.run(["sh", str(Path(__file__).with_name("java_checks.sh"))], check=True)
    else:
        print("SKIPPED V3 Java checks (lifecycle, CastLease, PrepareGate, nonce slots). Use --java.")
    print("These results are not a production proof.")


if __name__ == "__main__":
    main()
