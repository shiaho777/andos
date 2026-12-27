import argparse
from bisect import bisect_left, bisect_right
from collections import Counter, defaultdict
from contextlib import contextmanager
import json
import math
import os
import re
import shlex
import shutil
import subprocess
import time
import uuid
from pathlib import Path

from install import available_mib
from soak import springboard_maps

GLASS = re.compile(r"^gpu-host: on glass: image=\d+ ns=([1-9]\d*)"
                   r"(?: sent=(\d+) ready_age=(\d+) lead=(\d+)"
                   r"(?: stages=(\d+),(\d+),(\d+)(?: queued=(\d+)(?: swap_id=(\d+)"
                   r"(?: overlap=([01])(?: deadline=([01]))?)?)?)?)?)?$", re.M)


def timestamps(output):
    return sorted({int(row[1]) for line in output.splitlines() if len(row := line.split()) == 3
                   and row[1].isdigit() and 0 < int(row[1]) < 2**63 - 1})


def collect_frames(latency, last, settle, period_ns):
    deadline = time.monotonic() + settle
    step = min(1.25, 80 * (period_ns or 8333333) / 1e9)
    frames = []
    while True:
        remaining = deadline - time.monotonic()
        time.sleep(max(0, min(remaining, step)))
        after = latency()
        if last not in after:
            raise SystemExit("Panel changed or frame history overflowed")
        frames.extend(t for t in after if t > last)
        last = after[-1]
        if remaining <= step or time.monotonic() >= deadline:
            return frames


def report(samples, period_ns=None):
    intervals = []
    longest = 0
    for swipe, sample in enumerate(samples, 1):
        frames = sorted(set(sample))
        if len(frames) < 2:
            raise ValueError("At least two distinct SurfaceFlinger presentations required per sample")
        for a, b in zip(frames, frames[1:]):
            intervals.append((b - a) / 1e6)
            if b - a > longest:
                longest = b - a
                gap = dict(swipe=swipe, start_ns=a, end_ns=b)
    if not intervals:
        raise ValueError("No samples")
    intervals.sort()
    n = len(intervals)
    result = dict(samples=len(samples), intervals=n, fps=round(1000 * n / sum(intervals), 2),
                  p50_ms=round(intervals[math.ceil(.50 * n) - 1], 2),
                  p95_ms=round(intervals[math.ceil(.95 * n) - 1], 2),
                  p99_ms=round(intervals[math.ceil(.99 * n) - 1], 2),
                  max_ms=round(intervals[-1], 2), over_50ms=sum(t > 50 for t in intervals))
    if period_ns and period_ns > 0:
        result["period_ns"] = period_ns
        result["over_1_5_periods"] = sum(t > 1.5 * period_ns / 1e6 for t in intervals)
    result["longest_gap"] = gap
    return result


def compare_fences(samples, trace):
    fences = {int(match[1]) for match in GLASS.finditer(trace)}
    actual = {t for sample in samples for t in sample}
    return dict(presented=len(actual), matched=len(fences & actual))


def unique_glass_swaps(trace):
    stamps = Counter()
    swaps = Counter()
    ids = {}
    for match in GLASS.finditer(trace):
        stamp, swap = int(match[1]), int(match[9] or 0)
        stamps[stamp] += 1
        if swap:
            swaps[swap] += 1
            ids[stamp] = swap
    return {stamp: swap for stamp, swap in ids.items() if stamps[stamp] == swaps[swap] == 1}


def swap_coverage(result):
    gaps = result["presentation_gaps"]
    active = [gap for gap in gaps if gap["offset_ms"] < 1000]
    return dict(presented=result["presented"], timed=result["stages"].get("swap_to_glass", {}).get("count", 0),
                gaps=len(gaps), identified=sum("swap_ns" in gap for gap in gaps),
                first_second_gaps=len(active), first_second_identified=sum("swap_ns" in gap for gap in active))


def first_second(samples):
    counts = []
    for sample in samples:
        start = min(sample)
        counts.append(sum(start < frame <= start + 1_000_000_000 for frame in set(sample)))
    return dict(per_swipe=counts, fps=round(sum(counts) / len(counts), 2))


def input_second(samples, inputs, settle):
    events = inputs.get("per_swipe", [])
    if settle < 1 or not inputs.get("verified") or not samples or len(samples) != len(events):
        return None
    counts = []
    gaps = []
    for sample, event in zip(samples, events):
        start = event["start_ns"]
        end = start + 1_000_000_000
        frames = sorted({t for t in sample if start <= t < end})
        counts.append(len(frames))
        bounds = [start, *frames, end]
        gaps.append(max(b - a for a, b in zip(bounds, bounds[1:])))
    return dict(fps=round(sum(counts) / len(counts), 2), per_swipe=counts,
                max_gap_ms=[round(g / 1e6, 3) for g in gaps],
                at_least_60=sum(n >= 60 for n in counts),
                over_25ms=sum(g > 25_000_000 for g in gaps))


def input_gaps(samples, inputs):
    if not inputs.get("verified") or len(samples) != len(inputs.get("per_swipe", [])):
        return []
    gaps = []
    for i, (sample, event) in enumerate(zip(samples, inputs["per_swipe"]), 1):
        start = event["start_ns"]
        first = min(t for t in sample if t >= start)
        if first > start:
            gaps.append(dict(swipe=i, start_ns=start, end_ns=first))
    return gaps


def swipe_report(frames, index=1):
    count = len(set(frames))
    if count < 2:
        return dict(presented=count, fps=None)
    result = report([frames])
    result["longest_gap"]["swipe"] = index
    return result


def measure_intervals(samples, periods, settle):
    missing = [i for i, frames in enumerate(samples, 1) if len(set(frames)) < 2]
    if missing:
        result = dict(samples=len(samples), insufficient_swipes=missing, fps=None)
    else:
        result = report(samples, next(iter(periods)) if len(periods) == 1 else None)
        if settle >= 2:
            result["first_second"] = first_second(samples)
    result["per_swipe"] = [swipe_report(frames, i) for i, frames in enumerate(samples, 1)]
    result["settle_s"] = settle
    return result


def copy_receipts(trace, swaps, unmatched):
    for state, seq, swap in re.findall(r"^gpu-host: (late|retired|refused) copy: seq=(\d+) swap=(\d+)", trace, re.M):
        if swap == "0" or swaps.get(seq, swap) != swap:
            unmatched.add(int(seq))
            continue
        yield state, seq


def surface_totals(trace):
    rows = re.findall(r"IOSurface totals queued=(\d+) completed=(\d+) bytes=(\d+) retained=(\d+)", trace)
    if rows:
        return dict(zip(("queued", "completed", "bytes", "retained"), map(int, rows[-1])))


def surface_releases(trace):
    pending, released = Counter(), Counter()
    for identifier, state, size in re.findall(r"IOSurface (\d+) (deferred|reclaimed) (\d+) bytes", trace):
        counts = pending if state == "deferred" else released
        counts[int(identifier), int(size)] += 1
    recovered = pending & released
    waiting = pending - recovered
    return dict(deferred=sum(pending.values()), recovered=sum(recovered.values()),
                reclaimed_bytes=sum(size * count for (_, size), count in recovered.items()),
                outstanding_bytes=sum(size * count for (_, size), count in waiting.items()),
                unresolved=sorted({identifier for identifier, _ in waiting}))


def copy_report(trace):
    states = defaultdict(set)
    swaps = {}
    for seq, state, tail in re.findall(r"^gpu-host: frame: op=present .*? seq=([1-9]\d*) state=(\w+) (.*)$", trace, re.M):
        states[state].add(seq)
        if swap := re.search(r"\bswap_id=(\d+)", tail):
            swaps[seq] = swap[1]
    unmatched = set()
    for state, seq in copy_receipts(trace, swaps, unmatched):
        states[state].add(seq)
    confirmed = states["drawn"] | states["late"]
    ended = states["retired"] | states["refused"]
    pending = states["pending"]
    waits = re.findall(r"^gpu-host: copy wait: seq=(\d+) swap=\d+ us=(\d+)", trace, re.M)
    return dict(drawn=len(states["drawn"]), pending=len(pending), confirmed_late=len(pending & states["late"]),
                unresolved=sorted(map(int, pending - confirmed - ended)), unmatched_swaps=sorted(unmatched),
                conflicting=sorted(map(int, (confirmed & ended) | (states["retired"] & states["refused"])
                                       | (pending & states["drawn"]))),
                retired=len(states["retired"]), refused=len(states["refused"]),
                extended=len(waits), extended_confirmed=sum(seq in confirmed for seq, _ in waits),
                longest_extended_ms=max((int(us) for _, us in waits), default=0) / 1000,
                stalls=trace.count("gpu-host: copy stall:"), resets=trace.count(" state=reset "),
                producer_timeouts=trace.count(" state=producer "), backpressure=trace.count(" state=backpressure "),
                merged=sum(map(int, re.findall(r"^gpu-host: swap queue: swap_ns=\d+ merged=(\d+)", trace, re.M))))


def producer_streams(trace):
    streams = defaultdict(set)
    for pid, name, stamp in re.findall(r"^gpu-host: producer: (\d+) (SpringBoard|backboardd) "
                                       r"(?:publish|bell) ns=(\d+)$", trace, re.M):
        streams[f"{name}/{pid}"].add(int(stamp))
    streams["swaps"] = {int(t) for t in re.findall(r"^gpu-host: frame: op=present surface=[1-9]\d* "
                                                   r"swap_ns=([1-9]\d*) ", trace, re.M)}
    return {name: sorted(stamps) for name, stamps in streams.items()}


def board_notifications(pid, previous, streams):
    name = f"SpringBoard/{pid}"
    prior = previous.get(name, [])
    current = streams.get(name, [])
    comp = sum(len(times) for key, times in streams.items() if key.startswith("backboardd/"))
    return dict(pid=pid, previous=len(prior), last_prior_ns=prior[-1] if prior else None,
                captured=len(current), compositor=comp, swaps=len(streams["swaps"]))


def board_draws(pid, prior, trace, publication):
    def completed(log):
        draws = Counter()
        for line in re.findall(rf"^gpu-host: cb {pid} SpringBoard: seq \d+ .* ran .*", log, re.M):
            for size, commands, count in re.findall(r"R(\d+x\d+)/(.*?):(\d+)d\b", line):
                if int(count):
                    for shader in set(re.findall(r"\{(hakios_\w+)\}", commands)):
                        if shader == "hakios_card_content":
                            source = re.search(r"\{hakios_card_content\} t0=#[\da-fA-F]+:(\d+)x(\d+)/f80", commands)
                            if not source or min(map(int, source.groups())) < 150 or min(map(int, size.split("x"))) < 1:
                                continue
                        draws[f"{shader}/{size}"] += 1
        return draws

    before, current = completed(prior), completed(trace)
    result = dict(previous=dict(before), captured=dict(current))
    textures = re.findall(rf"^gpu-host: cb {pid} SpringBoard: seq (\d+) .* ran .*? #([\da-fA-F]+)/f80iR\d+x\d+/-S "
                          r"\{hakios_card_content\} t0=#([\da-fA-F]+):\d+x\d+/f80p:[1-9]\d*d\b", trace, re.M)
    if textures:
        result["content_textures"] = dict(records=len(textures), commands=len({item[0] for item in textures}),
                                          outputs=len({item[1] for item in textures}),
                                          inputs=len({item[2] for item in textures}))
    card = re.fullmatch(r"SpringBoard hakios_card_shadow ([1-9]\d*)x([1-9]\d*) surface=([1-9]\d*)", publication.strip())
    if card and card[1] == card[2]:
        key = f"hakios_card_shadow/{card[1]}x{card[2]}"
        result["card"] = dict(side=int(card[1]), surface=int(card[3]), completed=before[key] + current[key],
                              new=current[key])
    return result


def card_motion(readings, draws):
    previous = None
    deltas = []
    for i, reading in enumerate(readings):
        match = re.fullmatch(r"([1-9]\d*) (\d+) (\d+) (\d+)", reading.strip())
        current = tuple(map(int, match.groups())) if match else None
        if current and current[2] > current[1]:
            current = None
        if i:
            delta = None
            if previous and current and previous[0] == current[0]:
                counts = [b - a for a, b in zip(previous[1:], current[1:])]
                if min(counts) >= 0 and counts[1] <= counts[0]:
                    delta = dict(zip(("submitted", "published", "busy"), counts))
            deltas.append(delta)
        previous = current
    completed = sum(count for name, count in draws.get("captured", {}).items()
                    if name.startswith("hakios_card_motion/"))
    published = sum(row["published"] for row in deltas if row)
    missing = [i for i, row in enumerate(deltas, 1) if not row or row["published"] < 2]
    return dict(per_swipe=deltas, completed=completed, published=published, insufficient=missing,
                verified=bool(deltas) and not missing and completed >= published)


def card_content(readings, draws):
    previous = None
    rows = []
    names = ("submitted", "published", "stale", "errors", "skipped", "uploads", "texture_hits",
             "shared_hits", "cancelled", "refills", "resumed", "refreshes", "busy_refreshes",
             "before_target", "after_target", "no_target")
    for index, reading in enumerate(readings):
        match = re.fullmatch(r"([1-9]\d*)(?: \d+){5}(?:(?: \d+){5,6}|(?: \d+){8}|(?: \d+){11})?", reading.strip())
        current = tuple(map(int, reading.split())) if match else None
        if current and sum(current[2:5]) > current[1]:
            current = None
        if index:
            row = None
            if previous and current and current[0] == previous[0] and len(previous) == len(current):
                delta = [b - a for a, b in zip(previous[1:], current[1:])]
                if min(delta) >= 0 and delta[1] <= delta[0]:
                    row = dict(zip(names, delta))
                    if len(delta) >= 13 and not delta[10] <= delta[12] <= delta[11]:
                        row = None
                    if len(delta) == 16 and sum(delta[13:]) != delta[1]:
                        row = None
                    if len(delta) >= 10 and (sum(delta[1:4]) != delta[0] or delta[9] > delta[5] or
                            sum(delta[6:8]) > delta[0] or not delta[0] <= sum(delta[5:8]) <= delta[0] + delta[8]):
                        row = None
            rows.append(row)
        previous = current
    completed = sum(count for key, count in draws.get("captured", {}).items()
                    if key.startswith("hakios_card_content/"))
    published = sum(row["published"] for row in rows if row)
    missing = [i for i, row in enumerate(rows, 1) if not row or row["errors"] or row["published"] < 2]
    totals = {key: sum(row[key] for row in rows if row and key in row)
              for key in names if any(row and key in row for row in rows)}
    required = totals["submitted"] if "uploads" in totals else published
    return dict(per_swipe=rows, totals=totals, completed=completed, published=published, insufficient=missing,
                verified=bool(rows) and not missing and completed >= required)


def switch_modes(count):
    if count <= 0 or count % 16:
        raise ValueError("Use a multiple of 16 swipes for balanced switch comparisons")
    return [mode for mode in (0, 1, 3, 2, 2, 3, 1, 0) for _ in range(count // 8)]


def switch_comparison(samples, trace, kernel, motion, load, period):
    modes = switch_modes(len(samples))
    readings = defaultdict(list)
    observed = []
    for mode, frames, timeline, adjusted, paced in re.findall(
            r"switch phase: mode=([0-3]) frames=(\d+) timeline=(\d+) adjusted=(\d+) paced=(\d+)", kernel):
        if not observed or observed[-1] != int(mode):
            observed.append(int(mode))
        readings[int(mode)].append(tuple(map(int, (frames, timeline, adjusted, paced))))
    groups = {}
    invalid = []
    if observed != [mode for i, mode in enumerate(modes) if not i or mode != modes[i-1]]:
        invalid.append("mode_order")
    streams = producer_streams(trace)
    for mode in range(4):
        indices = [i for i, m in enumerate(modes) if m == mode]
        frames = [samples[i] for i in indices]
        shadow, phase = bool(mode & 1), bool(mode & 2)
        values = readings[mode]
        if (not values or any(t or a or p for _, t, a, p in values) != phase
                or phase and not any(t for _, t, _, _ in values)):
            invalid.append(f"phase_{mode}")
        rows = [motion["per_swipe"][i] for i in indices]
        if any(not row or (row["published"] < 2 if shadow else row["submitted"] or row["published"]) for row in rows):
            invalid.append(f"shadow_{mode}")
        stats = measure_intervals(frames, {period} if period else set(), 2)
        stages = pipeline_report(frames, trace, presented_only=True)
        if any(stages.get(stage, {}).get("count") != sum(map(len, frames))
               for stage in ("swap_to_glass", "device_to_show")):
            invalid.append(f"swaps_{mode}")
        groups[str(mode)] = dict(shadow=shadow, adaptive=phase, swipes=[i+1 for i in indices],
            host_peak=max(load["per_swipe"][i]["host_peak"] for i in indices),
            published=sum(row["published"] for row in rows if row),
            feedback=values, fps=stats["fps"], first_second=stats.get("first_second", {}).get("fps"),
            p95_ms=stats.get("p95_ms"), p99_ms=stats.get("p99_ms"), stages=stages,
            swap_intervals=producer_cadence(frames, trace, streams)["swaps"])
    if motion["completed"] < motion["published"]:
        invalid.append("draws")
    return dict(groups=groups, invalid=invalid, verified=not invalid)


def producer_cadence(samples, trace, streams=None):
    if streams is None:
        streams = producer_streams(trace)
    result = {}
    for name, stamps in streams.items():
        counts, gaps, silence = [], [], []
        for frames in samples:
            if not frames:
                counts.append(None)
                silence.append(None)
                continue
            start = min(frames)
            end = start + 1_000_000_000
            events = stamps[bisect_left(stamps, start):bisect_left(stamps, end)]
            counts.append(len(events))
            intervals = [b - a for a, b in zip(events, events[1:])]
            gaps.extend(intervals)
            bounds = [start, *events, end]
            silence.append(round(max(b - a for a, b in zip(bounds, bounds[1:])) / 1e6, 3))
        gaps.sort()
        result[name] = dict(per_swipe=counts, longest_silence_ms=silence, intervals=len(gaps),
                            over_25ms=sum(g > 25_000_000 for g in gaps),
                            p95_ms=round(gaps[math.ceil(.95 * len(gaps)) - 1] / 1e6, 3) if gaps else None)
    return result


def presentation_gaps(samples, trace, streams, threshold_ns=50_000_000):
    anchors = sorted({(int(t), (int(s) * 1000 + int(ms)) * 1_000_000)
                      for s, ms, t in re.findall(r"summary at (\d+)\.(\d{3}) trace ([1-9]\d*)\b", trace)})
    ids = unique_glass_swaps(trace)
    queued = defaultdict(list)
    for stamp, swap in re.findall(r"^gpu-host: frame: op=present .*?swap_ns=([1-9]\d*) .*?state=drawn "
                                  r"result=0 .*?swap_id=([1-9]\d*)$", trace, re.M):
        queued[int(swap)].append(int(stamp))
    gaps = []
    for index, sample in enumerate(samples, 1):
        frames = sorted(set(sample))
        for start, end in zip(frames, frames[1:]):
            if end - start <= threshold_ns:
                continue
            events = {name: bisect_right(times, end) - bisect_right(times, start) for name, times in streams.items()}
            row = dict(swipe=index, start_ns=start, end_ns=end, gap_ms=round((end - start) / 1e6, 3),
                       offset_ms=round((start - frames[0]) / 1e6, 3), events=events)
            if anchors:
                t, wall = min(anchors, key=lambda a: abs(a[0] - end))
                if abs(t - end) <= 15_000_000_000:
                    row["estimated_wall_ms"] = (wall + end - t) // 1_000_000
            swap = ids.get(end)
            times = queued.get(swap, [])
            if len(times) == 1 and times[0] <= end:
                row.update(swap_id=swap, swap_ns=times[0], swap_to_glass_ms=round((end - times[0]) / 1e6, 3),
                           before_swap_ms=round(max(0, times[0] - start) / 1e6, 3))
            gaps.append(row)
    return gaps


def refresh_delays(gaps, period_ns):
    counts = dict(already_queued=0, within_period=0, after_period=0, unknown=0)
    for gap in gaps:
        if gap["offset_ms"] >= 1000 or gap["end_ns"] - gap["start_ns"] <= 1.5 * period_ns:
            continue
        if "swap_ns" not in gap:
            counts["unknown"] += 1
        elif gap["swap_ns"] <= gap["start_ns"]:
            counts["already_queued"] += 1
        elif gap["swap_ns"] <= gap["start_ns"] + period_ns:
            counts["within_period"] += 1
        else:
            counts["after_period"] += 1
    return counts


def gap_query(gaps, board_pid, registrations):
    if not gaps:
        return None
    tids = {int(board_pid)}
    tids.update(map(int, re.findall(r"^gpu-host: frame thread: pid=\d+ tid=([1-9]\d*) compositor=1$",
                                    registrations, re.M)))
    rows = sorted((int(g["start_ns"]), int(g["end_ns"]), int(g["swipe"]), int(g.get("swap_ns", 0))) for g in gaps)
    if any(a >= b or i and a < rows[i - 1][1] for i, (a, b, _, _) in enumerate(rows)):
        raise ValueError("Overlapping or nonpositive presentation gaps")
    if any(q < 0 or q > b for _, b, _, q in rows):
        raise ValueError("Swap outside presentation time")
    values = ",\n".join(f"({swipe}, {a}, {b}, {q or 'NULL'})" for a, b, swipe, q in rows)
    return Path(__file__).with_name("gaps.sql").read_text().format(rows=values, tids=", ".join(map(str, sorted(tids))))


HINT_TIMING = re.compile(r"^gpu-host: hint timing: first=([01]) async=([01]) tid=(\d+) merged=(\d+) "
                         r"at=(\d+) delay=(\d+) cost=(\d+)$", re.M)


def hint_report(trace):
    merged = slow = longest = 0
    for record in HINT_TIMING.finditer(trace):
        merged += int(record[4])
        cost = int(record[7])
        if cost >= 2_000_000:
            slow += 1
            longest = max(longest, cost)
    return dict(merged=merged, over_or_equal_2ms=slow, longest_slow_ms=round(longest / 1e6, 3) if slow else None)


def startup_copy(trace):
    first = re.search(r"^gpu-host: frame: op=present surface=[1-9]\d* swap_ns=([1-9]\d*) .*?"
                      r"seq=([1-9]\d*) state=(\w+) result=\S+ ns=((?:\d+,){6}\d+) "
                      r"copy_ns=([\d,]+) window_ns=([\d,]+) swap_id=1$", trace, re.M)
    if not first:
        return None
    queued, seq = map(int, first.group(1, 2))
    start, ready, locked, posted, notified, returned, end = map(int, first[4].split(","))
    if not queued <= start <= ready <= locked <= posted <= notified <= returned <= end:
        return None
    data = dict(seq=seq, state=first[3], wait_ms=round((notified - posted) / 1e6, 3))
    hint = HINT_TIMING.search(trace)
    if hint and hint[1] == "1" and notified <= int(hint[5]) <= returned:
        data["hint"] = dict(asynchronous=hint[2] == "1", reporter_tid=int(hint[3]),
                            queue_ms=round(int(hint[6]) / 1e6, 3), cost_ms=round(int(hint[7]) / 1e6, 3))
    if first[3] == "pending":
        if not re.search(rf"^gpu-host: late copy: seq={seq} swap=1$", trace, re.M):
            return data
        data["state"] = "late"
        late = re.search(rf"^gpu-host: late timing: seq={seq} swap=1 copy_ns=([\d,]+) window_ns=([\d,]+)$",
                         trace, re.M)
        if not late:
            return data
        copy, window = late.groups()
    elif first[3] == "drawn":
        copy, window = first.group(5, 6)
    else:
        return data
    if not re.fullmatch(r"(?:\d+,){2}\d+", copy) or not re.fullmatch(r"(?:\d+,){3}\d+", window):
        return data
    taken, answered, received = map(int, copy.split(","))
    shown, begin, acquired, encoded = map(int, window.split(","))
    if locked <= taken <= answered <= received:
        data["queued_to_receipt_ms"] = round((received - queued) / 1e6, 3)
        data["queued_to_device_ms"] = round((taken - queued) / 1e6, 3)
        data["device_to_copy_ms"] = round((answered - taken) / 1e6, 3)
        data["notice_to_receipt_ms"] = round((received - answered) / 1e6, 3)
        if received <= returned:
            data["receipt_to_return_ms"] = round((returned - received) / 1e6, 3)
        if taken <= shown <= begin <= acquired <= encoded <= answered:
            data["device_to_show_ms"] = round((shown - taken) / 1e6, 3)
            data["show_to_acquire_start_ms"] = round((begin - shown) / 1e6, 3)
            data["acquire_ms"] = round((acquired - begin) / 1e6, 3)
            data["encode_ms"] = round((encoded - acquired) / 1e6, 3)
            data["encode_to_notice_ms"] = round((answered - encoded) / 1e6, 3)
    return data


def submission_report(trace):
    phases = re.findall(r"window writer hint: queue=\d+ seq=\d+ phase=(commit|present)\b", trace)
    windows = []
    gpu = []
    flow = []
    dispatch = []
    returned = []
    for line in trace.splitlines():
        if "reims_vgpu::summary:" not in line or " ms; submits " not in line:
            continue
        submit = re.search(r"; submits (\d+) in ([\d.]+) ms .*?; queue-lock waits ([\d.]+) ms,", line)
        scheduled = re.search(r"; commit to scheduled (\d+) in ([\d.]+) ms, past 32\.8 ms \[([\d:,]*)\],", line)
        holds = re.search(r"; event holds (\d+), past 32\.8 ms", line)
        if not (submit and scheduled and holds):
            continue
        bins = {int(i): int(n) for i, n in re.findall(r"(\d+):(\d+)", scheduled[3])}
        windows.append(dict(submits=int(submit[1]), submit_ms=float(submit[2]), lock_ms=float(submit[3]),
                            scheduled=int(scheduled[1]), schedule_ms=float(scheduled[2]),
                            past_32ms=sum(bins.values()), past_131ms=sum(v for k, v in bins.items() if k >= 17),
                            event_holds=int(holds[1])))
        queue = re.search(r"; scheduled to GPU (\d+) in ([\d.]+) ms, behind ([\d.]+) ms, "
                          r"past 32\.8 ms \[([\d:,]*)\], GPU run ([\d.]+) ms;", line)
        if queue:
            gpu.append(dict(timed=int(queue[1]), queue_ms=float(queue[2]), behind_ms=float(queue[3]),
                            queue_past_32ms=sum(map(int, re.findall(r":(\d+)", queue[4]))),
                            run_ms=float(queue[5])))
        wakes = re.search(r"; commit wakes (\d+) in (\d+) ns, slow (\d+), quiet (\d+), "
                          r"groups (\d+), members (\d+), joins (\d+);", line)
        if wakes:
            flow.append(tuple(map(int, wakes.groups())))
        detail = re.search(r"; room (\d+) hit (\d+) in (\d+) ns, polls (\d+) hit (\d+) in (\d+) ns, "
                           r"split (\d+) pre (\d+) post (\d+) ns, wake4 (\d+);", line)
        if detail:
            dispatch.append(tuple(map(int, detail.groups())))
        timing = re.search(r"; returned (\d+) delay (\d+) busy (\d+) ns, past4 (\d+) heads (\d+) in (\d+) ns, "
                           r"held (\d+) clocks (\d+) paired (\d+);", line)
        if timing:
            returned.append(tuple(map(int, timing.groups())))
    result = dict(hints_at_commit=phases.count("commit"), hints_at_present=phases.count("present"),
                  summary_windows=len(windows))
    if windows:
        result.update({key: round(sum(w[key] for w in windows), 2) for key in windows[0]})
        if result["scheduled"]:
            result["mean_schedule_ms"] = round(result["schedule_ms"] / result["scheduled"], 3)
            result["slow_percent"] = round(100 * result["past_32ms"] / result["scheduled"], 2)
    if gpu:
        result["gpu_windows"] = len(gpu)
        result.update({key: round(sum(w[key] for w in gpu), 2) for key in gpu[0]})
        if result["timed"]:
            result["mean_queue_ms"] = round(result["queue_ms"] / result["timed"], 3)
            result["mean_run_ms"] = round(result["run_ms"] / result["timed"], 3)
    if flow:
        count, ns, slow, quiet, groups, members, joins = map(sum, zip(*flow))
        result.update(flow_windows=len(flow), commit_wakes=count, wake_over_1ms=slow,
                      quiet_commits=quiet, groups=groups, members=members, joined=joins)
        if count:
            result["mean_wake_us"] = round(ns / count / 1000, 2)
        if members:
            result["join_percent"] = round(100 * joins / members, 2)
    if dispatch:
        probes, hits, probe_ns, polls, caught, poll_ns, split, before, after, tail = map(sum, zip(*dispatch))
        result.update(dispatch_windows=len(dispatch), room_probes=probes, room_hits=hits,
                      probe_ms=round(probe_ns / 1e6, 3), submit_polls=polls, poll_hits=caught,
                      poll_ms=round(poll_ns / 1e6, 3), split_count=split, wake_over_4ms=tail)
        if split:
            result["mean_pre_issue_ms"] = round(before / split / 1e6, 3)
            result["mean_post_issue_ms"] = round(after / split / 1e6, 3)
    if returned:
        count, delay, busy, late, heads, head_ns, held, clocks, pairs = map(sum, zip(*returned))
        result.update(return_windows=len(returned), return_count=count, return_over_4ms=late,
                      return_heads=heads, pressure_holds=held, calibrations=clocks, completion_pairings=pairs)
        if count:
            result["mean_return_to_gpu_ms"] = round(delay / count / 1e6, 3)
            result["mean_return_covered_ms"] = round(busy / count / 1e6, 3)
            result["mean_return_uncovered_ms"] = round(max(0, delay - busy) / count / 1e6, 3)
        if heads:
            result["mean_head_delay_ms"] = round(head_ns / heads / 1e6, 3)
    return result


def window_sources(trace):
    sources = defaultdict(set)
    for row in re.findall(r"window source: seq=([1-9]\d*) push=(\d+) writer=(\d+) observed=(\d+) path=(\d+) flags=(\d+)", trace):
        seq, *stamps = map(int, row)
        sources[seq].add(tuple(stamps))
    return {seq: next(iter(paths)) for seq, paths in sources.items() if len(paths) == 1}


def window_posts(trace):
    records = defaultdict(set)
    pattern = (r"window source: seq=([1-9]\d*) push=\d+ writer=\d+ observed=\d+ path=\d+ flags=\d+ "
               r"commit=(\d+) call=(\d+) returned=(\d+)$")
    for row in re.findall(pattern, trace, re.M):
        seq, *times = map(int, row)
        records[seq].add(tuple(times))
    return {seq: next(iter(times)) for seq, times in records.items() if len(times) == 1}


def switch_inputs(trace, samples):
    pattern = (r"switch input: start=(\d+) end=(\d+) arrived=(\d+) phase=(\d+) single=(\d+) "
               r"down=(\d+) moves=(\d+) drops=(\d+) lift=(\d+) queued=(\d+)$")
    events = [tuple(map(int, row)) for row in re.findall(pattern, trace, re.M)]
    result = dict(events=len(events), expected=len(samples), verified=False, per_swipe=[])
    if not samples or len(events) != len(samples) or trace.count("switch input:") != len(events):
        return result
    prior = 0
    for frames, (start, end, arrived, phase, single, down, moves, drops, lift, queued) in zip(samples, events):
        first = min((f for f in frames if f >= start), default=None)
        valid = (prior < start < end <= arrived and phase == 2 and single == down == queued == 1 and
                 moves > 0 and not drops and lift in (0, 1) and (not lift or moves == 1) and first is not None)
        result["per_swipe"].append(dict(start_ns=start, end_ns=end, moves=moves, drops=drops, phase=phase,
                                       at_lift=bool(lift), down=down, up=queued, verified=valid,
                                       delivery_ms=round((arrived - end) / 1e6, 3),
                                       first_present_ms=None if first is None else round((first - start) / 1e6, 3)))
        prior = max([arrived, *frames])
    result["verified"] = all(row["verified"] for row in result["per_swipe"])
    return result


def display_progress(gaps, trace, period_ns, ready_stages=None):
    counts = dict(before_swap=0, before_push=0, waiting_writer=0, after_writer=0,
                  no_writer=0, source_ready=0, unknown=0)
    sources = window_sources(trace)
    frames = defaultdict(list)
    glass = {}
    if ready_stages is not None:
        ids = unique_glass_swaps(trace)
        for m in GLASS.finditer(trace):
            end, sent, age, _, _, _, _, queued, swap, *_ = map(int, m.groups("0"))
            if ids.get(end) == swap:
                glass[swap] = (queued, sent, end - age if age else None, end)
    for seq, taken, answered, shown, begin, acquired, encoded, swap in re.findall(
            r"^gpu-host: frame: op=present .*? seq=(\d+) state=drawn result=0 .*? copy_ns=(\d+),(\d+),\d+ "
            r"window_ns=(\d+),(\d+),(\d+),(\d+) swap_id=([1-9]\d*)$", trace, re.M):
        frames[int(swap)].append((int(taken), int(shown), sources.get(int(seq)), int(begin),
                                  int(acquired), int(encoded), int(answered)))
    for gap in gaps:
        if gap["offset_ms"] >= 1000 or gap["end_ns"] - gap["start_ns"] <= 1.5 * period_ns:
            continue
        target = gap["start_ns"] + period_ns
        rows = frames.get(gap.get("swap_id"), [])
        if gap.get("swap_ns", 0) > target:
            counts["before_swap"] += 1
        elif len(rows) != 1 or rows[0][2] is None:
            counts["unknown"] += 1
        else:
            taken, shown, (push, writer, observed, path, flags), begin, acquired, encoded, answered = rows[0]
            if not 0 < gap.get("swap_ns", 0) <= taken <= push <= shown <= gap["end_ns"]:
                counts["unknown"] += 1
            elif shown <= target:
                counts["source_ready"] += 1
                if ready_stages is not None:
                    queued, sent, ready, end = glass.get(gap.get("swap_id"), (0, 0, None, 0))
                    phase = "unknown"
                    if shown <= begin <= acquired <= encoded <= answered <= queued <= sent <= end == gap["end_ns"]:
                        for name, until in (("window", begin), ("acquire", acquired), ("encode", encoded),
                                            ("notice", answered), ("image", queued), ("send", sent)):
                            if target < until:
                                phase = name
                                break
                        else:
                            if ready and sent <= ready <= end:
                                phase = "fence" if target < ready else "glass"
                    ready_stages[phase] = ready_stages.get(phase, 0) + 1
            elif target < push:
                counts["before_push"] += 1
            elif not flags & 1:
                counts["no_writer"] += 1
            elif path in (1, 2) and 0 < writer <= observed <= shown and push <= observed:
                counts["waiting_writer" if target < writer else "after_writer"] += 1
            else:
                counts["unknown"] += 1
    return counts


def late_sources(trace):
    receipts = set(re.findall(r"^gpu-host: late copy: seq=(\d+) swap=([1-9]\d*)$", trace, re.M))
    pending = set(re.findall(r"^gpu-host: frame: op=present .*? seq=(\d+) state=pending .*? swap_id=([1-9]\d*)$", trace, re.M))
    sources = window_sources(trace)
    result = []
    for seq, swap, taken, answered, shown in re.findall(
            r"^gpu-host: late timing: seq=(\d+) swap=(\d+) copy_ns=(\d+),(\d+),\d+ window_ns=(\d+),", trace, re.M):
        if (seq, swap) not in receipts or (seq, swap) not in pending or int(seq) not in sources:
            continue
        push, writer, observed, path, flags = sources[int(seq)]
        if (path in (1, 2) and flags & 1 and 0 < int(taken) <= push <= observed <= int(shown) <= int(answered)
                and 0 < writer <= observed):
            start = max(push, writer)
            result.append(dict(seq=int(seq), swap_id=int(swap), callback="submit" if path == 1 else "complete",
                               push_to_writer_ms=round((start - push) / 1e6, 3),
                               writer_to_show_ms=round((int(shown) - start) / 1e6, 3)))
    return result


def pipeline_report(samples, trace, presented_only=False):
    values = defaultdict(list)
    actual = {t for sample in samples for t in sample}
    ids = unique_glass_swaps(trace)
    if presented_only:
        counts = Counter(map(int, re.findall(r"^gpu-host: frame: op=present .*? swap_id=([1-9]\d*)$", trace, re.M)))
        selected = {swap for t, swap in ids.items() if t in actual and counts[swap] == 1}
    sources = window_sources(trace)
    posts = window_posts(trace)
    seen = set()
    swaps = defaultdict(list)
    images = defaultdict(list)
    for line in trace.splitlines():
        if line.startswith("gpu-host: on glass:"):
            match = GLASS.fullmatch(line)
            if not match or match[2] is None:
                continue
            glass, sent, ready_age, lead, pacing, acquire, age, queued, swap_id, overlap, deadline = map(int, match.groups("0"))
            if glass not in actual or glass in seen or (presented_only and ids.get(glass) not in selected):
                continue
            seen.add(glass)
            if 0 < sent < glass:
                values["send_to_glass"].append(glass - sent)
                if 0 < queued <= sent:
                    values["image_to_send"].append(sent - queued)
                    values["image_to_glass"].append(glass - queued)
                    if ids.get(glass) == swap_id:
                        images[swap_id].append((queued, glass))
                if 0 < ready_age <= glass - sent:
                    values["send_to_ready"].append(glass - sent - ready_age)
                    values["ready_to_glass"].append(ready_age)
                    if 0 < lead <= glass - sent:
                        values["ready_before_latch"].append(max(ready_age - lead, 0))
                        values["acquire_after_latch"].append(max(lead - ready_age, 0))
                    if age == ready_age + acquire and pacing + age <= glass - sent:
                        values["send_to_submit"].append(glass - sent - age)
                        values["commit_wait"].append(pacing)
                        values["acquire_wait"].append(acquire)
                        values["commit_and_acquire"].append(pacing + acquire)
                        if deadline and not overlap:
                            values["deadline_send_to_glass"].append(glass - sent)
                        if overlap and not deadline:
                            values["overlap_send_to_glass"].append(glass - sent)
            if lead:
                values["latch_to_glass"].append(lead)
            continue
        if not line.startswith("gpu-host: frame: op=present "):
            continue
        frame = re.search(r"swap_ns=(\d+) .*?state=drawn result=0 ns=((?:\d+,){6}\d+)"
                          r"(?: copy_ns=(\d+),(\d+),(\d+)(?: window_ns=(\d+),(\d+),(\d+),(\d+))?)?"
                          r"(?: swap_id=(\d+))?$", line)
        if not frame or (presented_only and int(frame[10] or 0) not in selected):
            continue
        queued = int(frame[1])
        start, ready, locked, posted, notified, returned, end = map(int, frame[2].split(","))
        if not (0 < queued <= start <= ready <= locked <= posted <= notified <= returned <= end):
            continue
        values["queue_to_host"].append(start - queued)
        values["writer_wait"].append(ready - start)
        values["post_to_wake"].append(notified - posted)
        values["wake_to_return"].append(returned - notified)
        if frame[3]:
            taken, answered, received = map(int, frame.groups()[2:5])
            if locked <= taken <= answered <= received <= notified:
                values["host_to_device"].append(taken - locked)
                values["device_to_copy"].append(answered - taken)
                values["copy_to_host"].append(received - answered)
                values["host_to_wake"].append(notified - received)
                values["receipt_to_return"].append(returned - received)
                if frame[6]:
                    shown, begin, acquired, encoded = map(int, frame.groups()[5:9])
                    if taken <= shown <= answered:
                        values["device_to_show"].append(shown - taken)
                        if sources and (seq := re.search(r" seq=([1-9]\d*) ", line)):
                            if stamps := sources.get(int(seq[1])):
                                push, writer, observed, path, flags = stamps
                                if taken <= push <= shown:
                                    values["device_to_push"].append(push - taken)
                                    if not flags & 1:
                                        values["push_without_writer"].append(shown - push)
                                    elif path in (1, 2) and 0 < writer <= observed <= shown and push <= observed:
                                        start = max(push, writer)
                                        stage = "push_to_submit" if path == 1 else "push_to_completion"
                                        values[stage].append(start - push)
                                        values["writer_to_observed"].append(observed - start)
                                        values["observed_to_show"].append(shown - observed)
                                        values["writer_to_show"].append(shown - start)
                        if shown <= begin <= acquired <= encoded <= answered:
                            values["show_to_window"].append(begin - shown)
                            values["window_acquire"].append(acquired - begin)
                            values["window_encode"].append(encoded - acquired)
                            values["encode_to_notice"].append(answered - encoded)
                            if posts and (seq := re.search(r" seq=([1-9]\d*) ", line)):
                                key = int(seq[1])
                                if key in posts and key in sources and taken <= sources[key][0] <= shown:
                                    committed, call, returned = posts[key]
                                    if encoded <= committed <= call <= returned and answered <= call:
                                        values["encode_to_commit"].append(committed - encoded)
                                        values["commit_to_present_call"].append(call - committed)
                                        values["notice_to_present_call"].append(call - answered)
                                        values["present_call"].append(returned - call)
                                        values["show_to_present_call"].append(call - shown)
                if frame[10] and int(frame[10]):
                    swaps[int(frame[10])].append((queued, taken))
    for swap_id, frames in images.items():
        if len(frames) == 1 and len(swaps[swap_id]) == 1:
            image_ns, glass = frames[0]
            swap_ns, taken = swaps[swap_id][0]
            if taken <= image_ns:
                values["swap_to_image"].append(image_ns - swap_ns)
                values["swap_to_glass"].append(glass - swap_ns)
    result = {}
    for name, times in values.items():
        times.sort()
        result[name] = dict(count=len(times), p50_ms=round(times[math.ceil(.5 * len(times)) - 1] / 1e6, 3),
                            p95_ms=round(times[math.ceil(.95 * len(times)) - 1] / 1e6, 3),
                            p99_ms=round(times[math.ceil(.99 * len(times)) - 1] / 1e6, 3),
                            max_ms=round(times[-1] / 1e6, 3))
    return result


def switch_endpoints(output, alternate, count):
    from PIL import Image, ImageChops, ImageStat

    def sample(path):
        with Image.open(path) as image:
            if image.size != (1080, 2340):
                raise ValueError(f"Expected a 1080x2340 screenshot at {path}")
            return image.convert("RGB").resize((90, 195), Image.Resampling.BOX)

    def distance(a, b):
        return sum(ImageStat.Stat(ImageChops.difference(a, b)).mean) / 3

    def white(image):
        content = image.crop((3, 14, 87, 179)).convert("L")
        return sum(content.histogram()[245:]) >= content.width * content.height * .995

    references = [sample(output / "start.png"), sample(alternate)]
    if any(white(image) for image in references):
        raise ValueError("White screen cannot be a settled reference")
    separation = distance(*references)
    if separation < 8:
        raise ValueError("The two settled reference screens are too similar")
    limit = min(4, separation / 4)
    errors, blank, observed = [], [], [0]
    for i in range(1, count + 1):
        image = sample(output / f"end-{i}.png")
        distances = [distance(image, ref) for ref in references]
        if white(image):
            blank.append(i)
        errors.append(distances[i % 2])
        observed.append(distances.index(min(distances)) if min(distances) <= limit and i not in blank else None)
    misses = [i for i, error in enumerate(errors, 1) if error > limit or i in blank]
    unverified = sorted(set(misses).union(i + 1 for i in misses if i < count))
    unchanged = [i for i in range(1, count + 1) if observed[i] is not None and observed[i] == observed[i - 1]]
    unknown = [i for i in range(1, count + 1) if None in observed[i - 1:i + 1]]
    return dict(matched=count - len(misses), mismatches=misses, white_screens=blank,
                verified_switches=count - len(unverified), unverified_switches=unverified, limit=round(limit, 2),
                observed_changes=count - len(unchanged) - len(unknown), unchanged=unchanged, unknown=unknown,
                mean_rgb_errors=[round(error, 2) for error in errors])


@contextmanager
def stress(adb, workers, load, timeout=180):
    if not workers:
        yield
        return
    script = """
timeout=$1
shift
pids=
trap 'if test -n "$pids"; then kill $pids 2>/dev/null; wait; fi' EXIT
trap 'exit 1' HUP INT TERM
for i in "$@"; do
    yes >/dev/null &
    pids="$pids $!"
done
echo $pids
read -t "$timeout" line && test "$line" = stop && kill -0 $pids
"""
    load["worker_timeout_s"] = timeout
    command = shlex.join(["sh", "-c", script, "load", str(timeout), *map(str, range(workers))])
    with subprocess.Popen([*adb, "shell", "-T", command], stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, text=True) as process:
        try:
            pids = list(map(int, process.stdout.readline().split()))
            if len(set(pids)) != workers:
                raise RuntimeError("Failed to start stress workers")
            load["worker_pids"] = pids
            yield
        finally:
            try:
                process.communicate("stop\n", timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
            load["workers_survived"] = process.returncode == 0


def acceptance(result):
    failures = []
    if result.get("compare_switch") and not result.get("comparison", {}).get("verified"):
        failures.append("invalid_comparison")
    if result.get("require_input") and not result.get("switch_inputs", {}).get("verified"):
        failures.append("missing_switch_input")
    if result.get("require_content") and not result.get("card_content", {}).get("verified"):
        failures.append("missing_card_content")
    if result.get("require_card") and not result.get("board_draws", {}).get("card", {}).get("completed"):
        failures.append("missing_card_draw")
    if result.get("require_motion") and not result.get("card_motion", {}).get("verified"):
        failures.append("missing_card_motion")
    if result.get("require_swaps"):
        coverage = result.get("swap_coverage", {})
        if (not result.get("presented") or coverage.get("timed") != result["presented"]
                or coverage.get("identified") != result.get("over_50ms")):
            failures.append("incomplete_swap_timing")
    if result.get("insufficient_swipes"):
        failures.append("insufficient_swipes")
    if result.get("endpoints", {}).get("unverified_switches"):
        failures.append("unverified_switches")
    load = result["load"]
    if "perfetto" in load and not load["perfetto"].get("complete"):
        failures.append("incomplete_perfetto")
    if not load.get("workers_survived", True):
        failures.append("workers_exited")
    if load["limit"] is not None and max(load["host_1m"]) > load["limit"]:
        failures.append("host_overload")
    if "springboard" in result:
        board = result["springboard"]
        if not board["end_pid"] or board["start_pid"] != board["end_pid"] or board["faults"]:
            failures.append("springboard_unstable")
        copies = result.get("copies", {})
        if not copies.get("drawn") or not result.get("presented") or result["matched"] != result["presented"]:
            failures.append("incomplete_trace")
        if copies.get("extended") != copies.get("extended_confirmed"):
            failures.append("missing_extended_receipt")
        if result.get("surface_releases", {}).get("unresolved"):
            failures.append("missing_surface_release")
        failures.extend(name for name in ("unresolved", "unmatched_swaps", "conflicting", "retired", "refused", "stalls",
                                          "resets", "producer_timeouts") if copies.get(name))
    return failures


def load_snapshot(text):
    cpu, *rows = text.splitlines()
    counters = {"pgmajfault", "pswpin", "pswpout", "pgscan_kswapd", "pgscan_direct",
                "workingset_refault_anon", "workingset_refault_file"}
    memory = {row[0]: int(row[1]) for line in rows if len(row := line.split()) == 2
              and row[0] in counters and row[1].isdigit()}
    return list(map(int, cpu.split()[1:9])), memory


def load_delta(before, after):
    start, memory = before
    stop, after_memory = after
    change = {name: after_memory[name] - value for name, value in memory.items()
              if after_memory.get(name, -1) >= value}
    result = dict(android_vmstat_delta=change)
    ticks = [end - begin for end, begin in zip(stop, start)]
    if len(ticks) == 8 and min(ticks) >= 0 and sum(ticks) > 0:
        result["android_busy_pct"] = round(100 * (1 - (ticks[3] + ticks[4]) / sum(ticks)), 2)
    return result


def wait_for_host(limit, timeout, volume=None, min_free=0):
    deadline = time.monotonic() + timeout
    previous = False
    while True:
        current = os.getloadavg()[0]
        ready = current <= limit
        if min_free:
            free = shutil.disk_usage(volume).free / 2**30
            print(f"Host disk free {free:.2f} GiB, minimum {min_free:g} GiB", flush=True)
            ready &= free >= min_free
        print(f"Host load {current:.2f}, limit {limit:g}", flush=True)
        if ready and previous:
            return
        if time.monotonic() + 5 > deadline:
            raise SystemExit("No stable host load and disk window, skipped before stress")
        previous = ready
        time.sleep(5)


def read_adb(adb, *command):
    for attempt in range(3):
        try:
            return subprocess.check_output([*adb, *command], stderr=subprocess.PIPE)
        except subprocess.CalledProcessError as error:
            if attempt == 2 or not re.search(rb"device (?:offline|'[^']+' not found)|error: closed", error.stderr or b""):
                raise
            time.sleep(.25 * (attempt + 1))


@contextmanager
def switch_control(adb, enabled):
    if not enabled:
        yield None
        return
    prefix = [*adb, "shell"]
    def command(script):
        return shlex.join(["run-as", "com.hakios.desktop", "sh", "-ec",
                           "cd files/root/private/var/idroid; " + script])

    original = read_adb(adb, "shell", command("cat switch-mode")).strip()
    if not re.fullmatch(rb"[0-7]", original):
        raise SystemExit("Expected a switch-mode file in the test instance")

    def change(mode):
        subprocess.run([*prefix, command(f"echo {mode} > switch-mode.tmp; mv -f switch-mode.tmp switch-mode")],
                       check=True)

    try:
        yield change
    finally:
        change(int(original))


def host_guard(load, output, min_free, stop_overload):
    if min_free:
        free = shutil.disk_usage(output).free / 2**30
        load["min_free_gib"] = min(load.get("min_free_gib", free), free)
        if free < min_free:
            return f"Host disk free {free:.2f} GiB below {min_free:g} GiB"
    if stop_overload and load["limit"] is not None and max(load["host_1m"]) > load["limit"]:
        return f"Host load exceeded {load['limit']:g}"
    return None


def android_free(adb):
    return available_mib(read_adb(adb, "shell", "df -k /data"))


def trace_config(timeout, cap):
    template = Path(__file__).with_name("switches.pbtxt").read_text()
    config, count = re.subn(r"^duration_ms: \d+$", f"duration_ms: {timeout * 1000}", template, flags=re.M)
    if count != 1:
        raise ValueError("Missing unique Perfetto duration")
    return (config + "\nwrite_into_file: true\nfile_write_period_ms: 5000\n"
            f"max_file_size_bytes: {cap * 2**20}\ncompression_type: COMPRESSION_TYPE_DEFLATE\n")


@contextmanager
def scheduling_trace(adb, output, load, timeout, cap):
    if not cap:
        yield
        return
    path = f"/data/misc/perfetto-traces/hakios-{uuid.uuid4().hex}.pftrace"
    config = trace_config(timeout, cap)
    (output / "switches.pbtxt").write_text(config)
    pid = subprocess.check_output([*adb, "shell", "-T", "perfetto", "--background-wait", "--txt",
                                   "-c", "-", "-o", path], text=True, input=config, timeout=40).strip()
    if not pid.isdigit() or int(pid) <= 1:
        raise RuntimeError("Invalid Perfetto PID")
    state = load["perfetto"] = dict(path=path, pid=int(pid), cap_mib=cap, complete=False)
    try:
        yield
    finally:
        try:
            stop = (f"if tr '\\000' '\\n' < /proc/{pid}/cmdline 2>/dev/null | grep -Fxq {path}; then "
                    f"kill -TERM {pid} && echo stopped; fi; "
                    f"for i in $(seq 1 100); do test -d /proc/{pid} || break; sleep 0.1; done; "
                    f"test ! -d /proc/{pid} && stat -c %s {path}")
            lines = subprocess.check_output([*adb, "shell", "-T", stop], text=True, timeout=16).splitlines()
            size = state["bytes"] = int(lines[-1])
            if size <= 0 or shutil.disk_usage(output).free < size + load["free_limit_gib"] * 2**30:
                raise RuntimeError("Empty trace or insufficient host space to save it")
            tmp = output / "switches.tmp"
            subprocess.run([*adb, "pull", path, tmp], check=True, timeout=60, stdout=subprocess.DEVNULL)
            if tmp.stat().st_size != size:
                raise RuntimeError("Short Perfetto transfer")
            tmp.replace(output / "switches.perfetto-trace")
            subprocess.run([*adb, "shell", "rm", path], check=True, timeout=10)
            state["complete"] = lines == ["stopped", str(size)] and size < cap * 2**20
        except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
            state["error"] = str(error)
        (output / "perfetto.json").write_text(json.dumps(state, indent=2))


def save_log_ranges(adb, output, load, offsets):
    for name, base in offsets.items():
        if base is None:
            continue
        path = "files/" + name
        target = output / ("partial-" + name)
        start = base + (target.stat().st_size if target.exists() else 0)
        size = int(subprocess.check_output([*adb, "exec-out", "run-as", "com.hakios.desktop",
                                            "stat", "-c", "%s", path], timeout=5))
        if size < start:
            raise ValueError(f"Device log truncated: {name}")
        available = shutil.disk_usage(output).free - load["free_limit_gib"] * 2**30
        if size > start and size - start > available:
            raise OSError(f"Insufficient host space to save {name}")
        if size > start:
            cmd = f"tail -c +{start+1} {path} | head -c {size-start}"
            data = subprocess.check_output([*adb, "shell", "-T", shlex.join(
                ["run-as", "com.hakios.desktop", "sh", "-c", cmd])], timeout=20)
            if len(data) != size - start:
                raise ValueError(f"Short device log read: {name}")
            with target.open("ab") as stream:
                stream.write(data)


@contextmanager
def preserve_interruption(adb, output, load, checkpoint, offsets):
    try:
        yield
    except BaseException as error:
        load.setdefault("stopped", str(error) or type(error).__name__)
        try:
            save_log_ranges(adb, output, load, offsets)
        except (OSError, ValueError, subprocess.SubprocessError) as exc:
            load["recovery_error"] = str(exc)
        try:
            checkpoint()
        except OSError as exc:
            print(f"Cannot save final checkpoint: {exc}", flush=True)
        raise


def measure(serial, count, output, settle=2, workers=0, limit=None, verify=False, compare=False,
            idle_first=0, min_free=0, stop_overload=False, min_android=0, trace_mib=0):
    adb = ["adb", "-s", serial]

    def shell(*args):
        return read_adb(adb, "shell", shlex.join(args)).decode(errors="replace")

    def gesture(*args):
        subprocess.run([*adb, "shell", "input", *args], check=True)

    def screenshot(name):
        (output / name).write_bytes(read_adb(adb, "exec-out", "screencap", "-p"))

    def private(command):
        return shell("run-as", "com.hakios.desktop", "sh", "-ec", command).strip()

    def board_pid():
        return int(springboard_maps(private).split("/")[2])

    def surfaces():
        return surface_totals(private("grep 'IOSurface totals ' files/ikernel.log | tail -1"))

    motion = []
    content = []
    modes = switch_modes(count) if compare else []

    def snapshot():
        if verify:
            state = private("cd files/root/private/var/idroid; if test -f motion.log; then cat motion.log; fi; "
                            "echo /; if test -f content.log; then cat content.log; fi")
            first, _, second = state.partition("/")
            motion.append(first.strip())
            content.append(second.strip())
        return load_snapshot(shell("sh", "-c", "head -1 /proc/stat; cat /proc/vmstat 2>/dev/null || true"))

    load = dict(workers=workers, limit=limit, host_1m=[os.getloadavg()[0]])
    if limit is not None and load["host_1m"][0] > limit:
        raise SystemExit(f"Host load {load['host_1m'][0]:.2f} exceeds {limit}, skipped before stress")
    if verify:
        board = dict(start_pid=board_pid())
        kernel_offset = int(private("stat -c %s files/ikernel.log"))
        initial_surfaces = surfaces()
    layers = re.findall(r'\biDroid panel#\d+', shell("dumpsys", "SurfaceFlinger", "--list"))
    if len(layers) != 1:
        raise SystemExit("Show one iDroid panel before measuring")
    if shell("wm", "size").splitlines()[-1].split()[-1] != "1080x2340":
        raise SystemExit("This gesture sequence requires a 1080x2340 portrait display")
    output.mkdir(parents=True, exist_ok=False)
    load.update(idle_first_s=idle_first, free_limit_gib=min_free, stop_on_overload=stop_overload,
                android_limit_mib=min_android)
    if min_android or trace_mib:
        load["min_android_mib"] = android_free(adb)
        if load["min_android_mib"] < min_android + trace_mib:
            raise SystemExit("Insufficient Android space for trace and reserve")
    if reason := host_guard(load, output, min_free, stop_overload):
        raise SystemExit(reason)
    screenshot("start.png")
    try:
        offset = int(shell("run-as", "com.hakios.desktop", "stat", "-c", "%s", "files/gpu-host.log"))
    except (subprocess.CalledProcessError, ValueError):
        offset = None
    samples = []
    periods = set()

    def checkpoint():
        state = dict(requested=count, captured=len(samples), log_offset=offset, load=load,
                     periods=sorted(periods), settle=settle)
        if verify:
            state.update(motion=motion, content=content, modes=modes, springboard=board,
                         kernel_offset=kernel_offset, surface_before=initial_surfaces)
        progress = output / "progress.tmp"
        progress.write_text(json.dumps(state))
        progress.replace(output / "progress.json")

    def check_host(device=False):
        reason = host_guard(load, output, min_free, stop_overload)
        if device and min_android:
            load["min_android_mib"] = min(load["min_android_mib"], android_free(adb))
            if load["min_android_mib"] < min_android:
                reason = f"Android free space below {min_android} MiB"
        if reason:
            load["stopped"] = reason
            checkpoint()
            raise SystemExit(reason + ", saved incomplete test in " + str(output))

    def latency():
        load["host_1m"].append(os.getloadavg()[0])
        data = shell("dumpsys", "SurfaceFlinger", "--latency", layers[0])
        if data and data.splitlines()[0].strip().isdigit():
            periods.add(int(data.splitlines()[0]))
        return timestamps(data)

    timeout = max(180, 60 + idle_first + count * (settle + 6))
    offsets = {"gpu-host.log": offset, "ikernel.log": kernel_offset if verify else None}
    with preserve_interruption(adb, output, load, checkpoint, offsets), \
            scheduling_trace(adb, output, load, timeout, trace_mib), \
            switch_control(adb, compare) as change, stress(adb, workers, load, timeout):
        began = time.monotonic()
        initial = previous = snapshot()
        load["per_swipe"] = []
        for i in range(count):
            first = len(load["host_1m"])
            if change:
                change(modes[i])
            if i == 0 and idle_first:
                time.sleep(idle_first)
            else:
                gesture("tap", "532", "245")
                shell("sleep", "0.6")
            before = latency()
            check_host()
            if not before:
                raise SystemExit("No timing for the active panel")
            gesture("swipe", "120", "2280", "982", "2200", "315")
            frames = collect_frames(latency, before[-1], settle, min(periods) if periods else None)
            samples.append(frames)
            pending = output / "times.tmp"
            pending.write_text(json.dumps(samples))
            pending.replace(output / "times.json")
            screenshot(f"end-{i+1}.png")
            current = snapshot()
            load["host_1m"].append(os.getloadavg()[0])
            load["per_swipe"].append(dict(swipe=i + 1, elapsed_s=round(time.monotonic() - began, 3),
                                          host_peak=max(load["host_1m"][first:]), **load_delta(previous, current)))
            check_host(device=True)
            checkpoint()
            if trace_mib and len(samples) % 8 == 0 and len(samples) < count:
                save_log_ranges(adb, output, load, offsets)
            previous = current
            print(i + 1, swipe_report(frames, i + 1), flush=True)
        load.update(load_delta(initial, previous), duration_s=round(time.monotonic() - began, 3))
    checkpoint()
    result = measure_intervals(samples, periods, settle)
    result["load"] = load
    if verify:
        try:
            board["end_pid"] = board_pid()
        except RuntimeError:
            board["end_pid"] = None
        board["faults"] = int(private("grep -c 'guest fault (.*SpringBoard.app/SpringBoard pid ' files/ikernel.log || test $? = 1"))
        result["springboard"] = board
        result["surface_totals"] = dict(before=initial_surfaces, after=surfaces())
        releases = private(f"tail -c +{kernel_offset+1} files/ikernel.log | grep -E 'IOSurface |switch input:' || test $? = 1")
        (output / "inputs-surfaces.log").write_text(releases)
        result["surface_releases"] = surface_releases(releases)
        result["switch_inputs"] = switch_inputs(releases, samples)
        result["input_second"] = input_second(samples, result["switch_inputs"], settle)
        startup = read_adb(adb, "exec-out", "run-as", "com.hakios.desktop",
                           "head", "-c", "524288", "files/gpu-host.log")
        result["startup_copy"] = startup_copy(startup.decode(errors="replace"))
    if offset is None:
        return result
    partial = output / "partial-gpu-host.log"
    if partial.exists():
        save_log_ranges(adb, output, load, offsets)
        partial.replace(output / "frames.log")
        trace = (output / "frames.log").read_text(errors="replace")
        (output / "partial-ikernel.log").unlink(missing_ok=True)
    else:
        trace = shell("run-as", "com.hakios.desktop", "tail", "-c", f"+{offset+1}", "files/gpu-host.log")
        (output / "frames.log").write_text(trace)
    if "gpu-host: frame: op=present " in trace:
        result.update(compare_fences(samples, trace))
        result["stages"] = pipeline_report(samples, trace)
        result["copies"] = copy_report(trace)
        result["submission"] = submission_report(trace)
        if result["copies"]["pending"]:
            result["late_sources"] = late_sources(trace)
        result["performance_hints"] = hint_report(trace)
        streams = producer_streams(trace)
        if verify:
            pid = board["start_pid"]
            result["presented_stages"] = pipeline_report(samples, trace, presented_only=True)
            prior = private(f"head -c {offset} files/gpu-host.log | grep -E '^gpu-host: (producer:|cb) {pid} SpringBoard[ :]' || test $? = 1")
            result["board_notifications"] = board_notifications(pid, producer_streams(prior), streams)
            card = private("if test -f files/root/private/var/idroid/card.log; then cat files/root/private/var/idroid/card.log; fi")
            result["board_draws"] = board_draws(pid, prior, trace, card)
            result["card_motion"] = card_motion(motion, result["board_draws"])
            result["card_content"] = card_content(content, result["board_draws"])
            if compare:
                phase = private(f"tail -c +{kernel_offset+1} files/ikernel.log | grep 'switch phase:' || test $? = 1")
                result["comparison"] = switch_comparison(samples, trace, phase, result["card_motion"], load,
                                                         result.get("period_ns"))
        period = result.get("period_ns")
        threshold = min(50_000_000, 1.5 * period) if period and settle >= 2 else 50_000_000
        gaps = presentation_gaps(samples, trace, streams, threshold)
        result["presentation_gaps"] = [g for g in gaps if g["end_ns"] - g["start_ns"] > 50_000_000]
        result["swap_coverage"] = swap_coverage(result)
        if period and settle >= 2:
            result["first_second_refresh_delays"] = refresh_delays(gaps, period)
            result["first_second_ready_stages"] = {}
            result["first_second_display_progress"] = display_progress(gaps, trace, period, result["first_second_ready_stages"])
        entry = input_gaps(samples, result["switch_inputs"]) if verify else []
        if verify and (result["presentation_gaps"] or entry):
            registrations = private("grep '^gpu-host: frame thread:' files/gpu-host.log || test $? = 1")
            for name, rows in (("gaps.sql", result["presentation_gaps"]), ("input-gaps.sql", entry)):
                if rows:
                    (output / name).write_text(gap_query(rows, board["start_pid"], registrations))
        if settle >= 2:
            result["producer_cadence"] = producer_cadence(samples, trace, streams)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--swipes", type=int, required=True)
    parser.add_argument("--settle", type=int, default=2)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--stress-workers", type=int, choices=(0, 1, 2), default=0)
    parser.add_argument("--max-host-load", type=float)
    parser.add_argument("--stop-on-overload", action="store_true", help="Stop after the first out-of-budget swipe")
    parser.add_argument("--min-host-free-gib", type=float, default=0, help="Stop when free space on the output volume drops below this value")
    parser.add_argument("--min-android-free-mib", type=int, default=0, help="Reserve this much space in Android /data")
    parser.add_argument("--perfetto-mib", type=int, default=0, help="Capture a bounded, compressed scheduler and FrameTimeline trace")
    parser.add_argument("--idle-first", type=int, default=0, metavar="SECONDS", help="Leave the first swipe unprimed after this idle interval")
    parser.add_argument("--wait-host-load", type=int, metavar="SECONDS",
                        help="Wait for two host load readings five seconds apart within --max-host-load")
    parser.add_argument("--require-input", action="store_true", help="Require one complete bottom-edge contact per swipe with a presentation after down")
    parser.add_argument("--require-clean", action="store_true", help="Require stable SpringBoard and complete sync traces")
    parser.add_argument("--require-card", action="store_true", help="Require a published Metal card shadow and a matching SpringBoard draw in this boot")
    parser.add_argument("--require-motion", action="store_true", help="Require new SpringBoard Metal shadow updates during every switch")
    parser.add_argument("--require-content", action="store_true", help="Require new SpringBoard Metal snapshot draws and publications per switch")
    parser.add_argument("--compare-switch", action="store_true", help="Compare static and moving shadows with fixed and adaptive timing in one test boot")
    parser.add_argument("--require-swaps", action="store_true", help="Require unique timed swaps for all presentations and long intervals")
    parser.add_argument("--switch-target", type=Path,
                        help="Compare odd swipes to this settled screenshot and even swipes to start.png (Pillow)")
    args = parser.parse_args()
    if args.swipes < 1 or args.settle < 1:
        parser.error("Specify a positive swipe count and settling time")
    if args.min_android_free_mib < 0 or args.perfetto_mib < 0:
        parser.error("Android space and trace size must be nonnegative")
    if args.max_host_load is not None and not 0 < args.max_host_load < math.inf:
        parser.error("Specify a positive finite host load limit")
    if args.stop_on_overload and args.max_host_load is None:
        parser.error("--stop-on-overload requires --max-host-load")
    if not 0 <= args.min_host_free_gib < math.inf or args.idle_first < 0:
        parser.error("Use a nonnegative finite disk threshold and idle interval")
    if args.idle_first and args.compare_switch:
        parser.error("Measure idle entry separately from balanced comparisons")
    if args.wait_host_load is not None:
        if args.max_host_load is None or args.wait_host_load < 6:
            parser.error("--wait-host-load needs --max-host-load and at least 6 seconds")
        volume = args.output.absolute()
        while not volume.exists():
            volume = volume.parent
        wait_for_host(args.max_host_load, args.wait_host_load, volume, args.min_host_free_gib)
    if args.compare_switch and (args.swipes % 16 or args.settle < 2 or not args.switch_target or
                                args.require_motion or args.require_content):
        parser.error("--compare-switch needs a multiple of 16 swipes, settle >= 2 and --switch-target, without forced draws")
    args.require_card |= args.require_motion or args.require_content or args.compare_switch
    args.require_swaps |= args.compare_switch or args.require_content
    report_data = measure(args.serial, args.swipes, args.output, args.settle, args.stress_workers,
                          args.max_host_load, args.require_clean or args.require_card or args.require_swaps or args.require_input,
                          args.compare_switch, args.idle_first, args.min_host_free_gib, args.stop_on_overload,
                          args.min_android_free_mib, args.perfetto_mib)
    if args.require_input:
        report_data["require_input"] = True
    if args.compare_switch:
        report_data["compare_switch"] = True
    if args.require_content:
        report_data["require_content"] = True
    if args.require_card:
        report_data["require_card"] = True
    if args.require_motion:
        report_data["require_motion"] = True
    if args.require_swaps:
        report_data["require_swaps"] = True
    if args.switch_target:
        report_data["endpoints"] = switch_endpoints(args.output, args.switch_target, args.swipes)
    report_data["failures"] = acceptance(report_data)
    print(report_data)
    (args.output / "summary.json").write_text(json.dumps(report_data, indent=2) + "\n")
    if report_data["failures"]:
        raise SystemExit("Rejected sample group: " + ", ".join(report_data["failures"]))
