import argparse
from bisect import bisect_left
from collections import defaultdict
import json
import math
from pathlib import Path
import re
import subprocess
import sys


HOST_FIELDS = {"session": 1, "touch": 5, "fallback": 1, "clock": 3, "drain": 3,
               "frame": 4, "present": 3, "egl": 1, "gpu_notify": 2, "gpu_wake": 2,
               "gpu_batch": 5, "readback": 5, "direct_frame": 3, "direct_present": 4, "compose": 4,
               "surface_damage": 4, "direct_repeat": 2, "compose_busy": 1, "direct_acquire": 5,
               "direct_fence_poll": 4}
GUEST_FIELDS = {"apk_input": 2, "apk_frame": 2, "apk_loop": 7, "apk_faults": 3, "f": 4}


def read_records(path, marker, fields, reset=None):
    records = defaultdict(list)
    with path.open(encoding="utf-8", errors="replace") as stream:
        for line in stream:
            words = line.partition(marker)[2].split()
            if not words or fields.get(words[0]) != len(words) - 1:
                continue
            try:
                if words[0] == "f":
                    if words[1] not in ("queue", "readback", "bulk-readback", "gles-query", "gles-error", "finish") or words[3] != "at":
                        continue
                    values = words[1], int(words[2]), int(words[4])
                else:
                    values = tuple(map(int, words[1:]))
            except ValueError:
                continue
            if words[0] == reset:
                records.clear()
            records[words[0]].append(values)
    return {name: list(dict.fromkeys(rows)) for name, rows in records.items()}


def distribution(values, unit):
    ordered = sorted(value for value in values if value >= 0)
    result = {"samples": len(ordered)}
    if ordered:
        for quantile in (50, 95, 99):
            rank = math.ceil(quantile * len(ordered) / 100) - 1
            result[f"p{quantile}_{unit}"] = round(ordered[rank], 3)
        result[f"max_{unit}"] = round(ordered[-1], 3)
    return result


def replay_events(path):
    tag = re.compile(r"\bHakiOSReplay\s*(?:\(\s*\d+\))?\s*:\s*")
    isolated = []
    published = defaultdict(list)
    acknowledgements = defaultdict(list)
    surface = set()
    reported = False
    with path.open(encoding="utf-8", errors="replace") as stream:
        for line in stream:
            match = tag.search(line)
            if not match:
                continue
            fields = line[match.end():].split()
            if not fields:
                continue
            name = fields[0]
            if name == "completion_probe":
                yield fields
                continue
            if name in ("first_presented", "first_unmatched"):
                reported = True
                yield fields
                continue
            try:
                if name == "isolated_frame" and len(fields) == 2:
                    isolated.append(int(fields[1]))
                    yield fields
                elif name == "source" and len(fields) == 4:
                    published[int(fields[1])].append(int(fields[3]))
                elif name == "silent_ack" and len(fields) == 3:
                    acknowledgements[int(fields[1])].append(int(fields[2]))
                elif name == "surface_frame" and len(fields) == 4:
                    desired, shown, ready = map(int, fields[1:])
                    if 0 < desired <= shown < 2**63 - 1:
                        surface.add((desired, shown, ready))
            except ValueError:
                continue
    if reported:
        return
    for seq in isolated:
        if len(published[seq]) == len(published[seq + 1]) == len(acknowledgements[seq]) == 1:
            pub, following, ack = published[seq][0], published[seq + 1][0], acknowledgements[seq][0]
            held_until = min(following, ack + 100_000_000)
            pairs = [(desired, shown, ready) for desired, shown, ready in surface
                     if pub <= desired < held_until]
            if pub <= ack < following and len(pairs) == 1:
                desired, shown, ready = pairs[0]
                yield ("reconstructed", seq, pub, ack, desired, ready, shown)
                continue
        yield ("first_unmatched", seq)


def add_fence_poll(frame, metrics, poll, exported, applying):
    if poll and exported <= poll[0] <= applying and poll[1] in (0, 1):
        frame.update(fence_poll_end_ns=poll[0], fence_ready_at_poll=bool(poll[1]))
        metrics["nonblocking_acquire_poll"].append((poll[0] - exported) / 1e6)


def analyze_first_frames(paths):
    frames = []
    metrics = defaultdict(list)
    coverage = {"isolated_markers": 0, "unmatched": 0, "invalid": 0, "presented": 0, "reconstructed": 0,
                "matched_present_fence": 0, "matching_ready_fence": 0, "ready_at_or_before_ack": 0}
    for path in paths:
        host = read_records(path, "lat: ", HOST_FIELDS)
        queries = defaultdict(set)
        producers, _, _ = replay_owners(path, queries)
        submissions = {(seq, start): end for seq, start, end in host.get("direct_frame", []) if 0 < start <= end}
        acquires = {(seq, start): (exported, applying, signal)
                    for seq, start, exported, applying, signal in host.get("direct_acquire", [])}
        polls = {(seq, start): (end, signaled) for seq, start, end, signaled in host.get("direct_fence_poll", [])}
        drains = defaultdict(list)
        for seq, begin, end in host.get("drain", []):
            drains[seq].append((begin, end))
        presents = defaultdict(list)
        for seq, start, latch, shown in host.get("direct_present", []):
            if (seq, start) in submissions and start <= latch <= shown:
                presents[seq, shown].append((start, latch))
        events = list(replay_events(path))
        probes = defaultdict(set)
        for event in events:
            if len(event) == 6 and event[0] == "completion_probe" and event[1] in ("dispatch", "finish"):
                try:
                    seq, pub, begin, end = map(int, event[2:])
                except ValueError:
                    continue
                probes[seq, pub].add((event[1], begin, end))
        for fields in events:
            if fields[0] == "completion_probe":
                continue
            if fields[0] == "isolated_frame":
                coverage["isolated_markers"] += 1
                continue
            if fields[0] == "first_unmatched":
                coverage["unmatched"] += 1
                continue
            try:
                seq, pub, ack, desired, ready, shown = map(int, fields[1:])
            except ValueError:
                coverage["invalid"] += 1
                continue
            if not (0 < pub <= desired <= shown < 2**63 - 1 and ack >= pub):
                coverage["invalid"] += 1
                continue
            coverage["presented"] += 1
            coverage["reconstructed"] += fields[0] == "reconstructed"
            frame = {"log": str(path), "sequence": seq, "published_ns": pub, "ack_observed_ns": ack,
                     "desired_ns": desired, "presented_ns": shown, "reconstructed": fields[0] == "reconstructed"}
            frames.append(frame)
            owners = producers.get((seq, pub), ())
            if len(owners) == 1 and (intervals := queries.get(next(iter(owners)))):
                coverage["present_frames_with_query_log"] = coverage.get("present_frames_with_query_log", 0) + 1
                coverage.setdefault("present_during_surface_query", 0)
                overlap = [(name, begin, end) for name, begin, end in intervals if begin <= shown <= end]
                if len(overlap) == 1:
                    name, begin, end = overlap[0]
                    frame["present_during_query"] = {"command": name, "begin_ns": begin, "end_ns": end}
                    coverage["present_during_surface_query"] += 1
                elif overlap:
                    coverage["ambiguous_surface_queries"] = coverage.get("ambiguous_surface_queries", 0) + 1
            metrics["publish_to_present"].append((shown - pub) / 1e6)
            metrics["publish_to_ack_observed"].append((ack - pub) / 1e6)
            if pub <= ready <= shown:
                frame["surface_ready_ns"] = ready
                coverage["ready_at_or_before_ack"] += ready <= ack
                metrics["remaining_until_ready_at_ack"].append(max(0, ready - ack) / 1e6)
                metrics["ready_to_present"].append((shown - ready) / 1e6)
            checks = probes.get((seq, pub), ())
            if len(checks) == 1:
                mode, begin, end = next(iter(checks))
                if ack <= begin <= end:
                    frame.update(completion_probe=mode, probe_begin_ns=begin, probe_end_ns=end)
                    metrics[f"{mode}_probe_call"].append((end - begin) / 1e6)
                    if pub <= ready <= shown:
                        metrics[f"remaining_until_ready_after_{mode}"].append(max(0, ready - end) / 1e6)
            matches = presents.get((seq, shown), [])
            if len(matches) != 1:
                continue
            start, latch = matches[0]
            if start < pub:
                continue
            coverage["matched_present_fence"] += 1
            returned = submissions[seq, start]
            frame.update(submit_start_ns=start, apply_return_ns=returned, latch_ns=latch)
            metrics["latch_to_present"].append((shown - latch) / 1e6)
            matching_drains = [(begin, end) for begin, end in drains[seq] if pub <= begin <= end <= start]
            if len(matching_drains) == 1:
                begin, end = matching_drains[0]
                frame.update(drain_start_ns=begin, drain_end_ns=end)
                metrics["publish_to_drain"].append((begin - pub) / 1e6)
                metrics["command_drain"].append((end - begin) / 1e6)
            if (seq, start) in acquires:
                exported, applying, signal = acquires[seq, start]
                if start <= exported <= applying <= returned:
                    frame.update(fence_exported_ns=exported, apply_start_ns=applying)
                    metrics["setup_and_fence_export"].append((exported - start) / 1e6)
                    metrics["transaction_apply"].append((returned - applying) / 1e6)
                    add_fence_poll(frame, metrics, polls.get((seq, start)), exported, applying)
                if pub <= signal <= shown:
                    frame["acquire_signal_ns"] = signal
                    coverage["matching_ready_fence"] += signal == ready
                    metrics["remaining_until_acquire_at_apply_return"].append(max(0, signal - returned) / 1e6)
                    metrics["remaining_until_latch_after_submit_and_gpu"].append(max(0, latch - max(returned, signal)) / 1e6)
    return {"summary": {"coverage": coverage, "metrics": {k: distribution(v, "ms") for k, v in metrics.items()}},
            "frames": frames}


def surface_commit_intervals(trace):
    marker = re.compile(r"^\s*surfaceflinger-(\d+)\s+\(\s*\1\)\s+\[\d+\]\s+\S+\s+(\d+)\.(\d{1,9}): tracing_mark_write: (.*)")
    stacks = defaultdict(list)
    commits = defaultdict(list)
    with trace.open(encoding="utf-8", errors="replace") as stream:
        for line in stream:
            if "surfaceflinger-" not in line or "tracing_mark_write:" not in line:
                continue
            match = marker.match(line)
            if not match:
                continue
            tid, seconds, fraction, data = match.groups()
            ts = int(seconds) * 1_000_000_000 + int(fraction.ljust(9, "0"))
            stack = stacks[int(tid)]
            if data.startswith("B|"):
                stack.append((ts, data.split("|", 2)[-1]))
            elif stack and (data == "E" or data.startswith("E|")):
                begin, name = stack.pop()
                if re.fullmatch(r"commit(?: \d+)?", name):
                    commits[int(tid)].append((begin, ts))
    return commits


def compositor_schedule(trace):
    marker = re.compile(r"^\s*(.*?)-(\d+)\s+\(\s*(\d+)\)\s+\[\d+\]\s+\S+\s+(\d+)\.(\d{1,9}): tracing_mark_write: ([BEIC])(?:\|(\d+)(?:\|(.*))?)?$")
    alarm = re.compile(r"sf alarm in (-?\d+)us; VSYNC in (-?\d+)us")
    stacks = defaultdict(list)
    idle_threads = {}
    queues, latches, dispatches, anchors = [], [], [], []
    with trace.open(encoding="utf-8", errors="replace") as stream:
        for line in stream:
            if "tracing_mark_write:" not in line:
                continue
            match = marker.match(line.rstrip())
            if not match:
                continue
            task, tid, pid, seconds, fraction, kind, writer, name = match.groups()
            if writer and writer != pid:
                continue
            ts = int(seconds) * 1_000_000_000 + int(fraction.ljust(9, "0"))
            thread = pid, tid
            if thread in idle_threads:
                begin, depth = idle_threads[thread]
                if kind == "E" and depth == 0:
                    anchors.append((int(pid), begin, ts))
                    del idle_threads[thread]
                elif kind in ("B", "E"):
                    idle_threads[thread] = begin, depth + (1 if kind == "B" else -1)
            elif kind == "B" and name == "HakiOS idle replay":
                idle_threads[thread] = ts, 0
            if not (task.startswith("binder:") or task in ("TimerDispatch", "surfaceflinger")):
                continue
            stack = stacks[thread]
            if kind == "B":
                if name == "timerCallback: sf" and task == "TimerDispatch":
                    timer = next((s for s in reversed(stack) if s["name"] == "timerCallback"), None)
                    if timer and len(timer.get("alarm", ())) == 1:
                        dispatches.append((pid, ts, *timer["alarm"][0]))
                stack.append({"name": name or "", "start": ts})
            elif kind == "E" and stack:
                scope = stack.pop()
                if scope["name"] == "setTransactionState":
                    for layer, queued in scope.get("layers", ()):
                        queues.append((pid, layer, queued, scope.get("alarm", [])))
                elif task == "surfaceflinger" and tid == pid and re.fullmatch(r"commit(?: \d+)?", scope["name"]):
                    for layer, latch in scope.get("layers", ()):
                        latches.append((pid, layer, scope["start"], latch, ts))
            elif kind == "C" and name and (layer := re.fullmatch(r"BufferTX - (HakiOS GPU#\d+)\|[1-9]\d*", name)):
                transaction = next((s for s in reversed(stack) if s["name"] == "setTransactionState"), None)
                if transaction is not None:
                    transaction.setdefault("layers", []).append((layer[1], ts))
            elif kind == "I" and name and tid == pid and (latch := re.fullmatch(r"latchBuffer (HakiOS GPU#\d+) - \d+", name)):
                commit = next((s for s in reversed(stack) if re.fullmatch(r"commit(?: \d+)?", s["name"])), None)
                if commit is not None:
                    commit.setdefault("layers", []).append((latch[1], ts))
            elif kind == "I" and name and (timing := alarm.fullmatch(name)):
                owner = None
                if stack and stack[-1]["name"] == "timerCallback":
                    owner = stack[-1]
                elif any(s["name"] == "scheduleFrame" for s in stack):
                    owner = next((s for s in reversed(stack) if s["name"] == "setTransactionState"), None)
                if owner is not None:
                    owner.setdefault("alarm", []).append((ts, ts + int(timing[1]) * 1000, ts + int(timing[2]) * 1000))
    return queues, latches, dispatches, anchors


def replay_owners(log, queries=None):
    pid_marker = re.compile(r"(?:\b(\d+)\s+\d+\s+I\s+HakiOSReplay\s*:|I/HakiOSReplay\s*\(\s*(\d+)\)\s*:)")
    producers, idle, layers = defaultdict(set), defaultdict(set), defaultdict(set)
    with log.open(encoding="utf-8", errors="replace") as stream:
        for line in stream:
            match = pid_marker.search(line)
            if not match:
                continue
            pid = int(match[1] or match[2])
            fields = line[match.end():].split()
            if len(fields) == 6 and fields[:2] == ["idle_schedule", "main"]:
                if fields[2].isdecimal() and fields[3].isdecimal():
                    idle[pid].add((int(fields[2]), int(fields[3])))
            elif len(fields) == 3 and fields[:2] == ["surface_layer", "HakiOS"] and re.fullmatch(r"GPU#\d+", fields[2]):
                layers[pid].add(" ".join(fields[1:]))
            elif queries is not None and len(fields) == 4 and fields[0] == "surface_query" and fields[1] in ("list", "latency"):
                if fields[2].isdecimal() and fields[3].isdecimal() and 0 < int(fields[2]) <= int(fields[3]):
                    queries[pid].add((fields[1], int(fields[2]), int(fields[3])))
            elif (len(fields) == 7 and fields[0] == "first_presented") or (len(fields) == 4 and fields[0] == "source"):
                published = fields[2] if fields[0] == "first_presented" else fields[3]
                if fields[1].isdecimal() and published.isdecimal():
                    producers[int(fields[1]), int(published)].add(pid)
    return producers, idle, layers


def correlate_compositor(report, log, trace):
    queues, latches, dispatches, anchors = compositor_schedule(trace)
    producers, idle, layers = replay_owners(log)
    aligned = {(pid, start, end) for pid, intervals in idle.items() for start, end in intervals
               if sum(owner == pid and abs(begin - start) <= 1_000_000 and abs(done - end) <= 1_000_000
                      for owner, begin, done in anchors) == 1}
    durations = defaultdict(list)
    matched = 0
    for frame in report["frames"]:
        pub, shown = frame["published_ns"], frame["presented_ns"]
        owners = producers[frame["sequence"], pub]
        if len(owners) != 1:
            continue
        owner = next(iter(owners))
        preceding = max((interval for interval in idle[owner] if interval[1] <= pub), default=None)
        if preceding is None or (owner, *preceding) not in aligned or len(layers[owner]) > 1:
            continue
        candidates = [(pid, layer, commit, latch) for pid, layer, commit, latch, _ in latches
                      if pub <= latch <= shown and (not layers[owner] or layer in layers[owner])]
        if len(candidates) != 1:
            continue
        pid, layer, commit, latch = candidates[0]
        received = [(at, alarms) for owner, target, at, alarms in queues if owner == pid and target == layer and pub <= at <= latch]
        if len(received) != 1:
            continue
        at, alarms = received[0]
        data = {"layer": layer, "queued_ns": at, "commit_start_ns": commit, "latch_ns": latch}
        frame["compositor"] = data
        matched += 1
        durations["publish_to_sf_queue"].append((at - pub) / 1e6)
        durations["remaining_until_commit_at_queue"].append(max(0, commit - at) / 1e6)
        if len(alarms) != 1:
            continue
        entry, due, target = alarms[0]
        callback = [(sent, observed, due_again) for owner, sent, observed, due_again, predicted in dispatches
                    if owner == pid and at <= entry <= observed <= sent <= commit
                    and abs(predicted - target) <= 250_000 and abs(due_again - due) <= 250_000]
        if len(callback) != 1:
            continue
        sent, observed, due_again = callback[0]
        data.update(schedule_trace_ns=entry, estimated_alarm_ns=due, predicted_vsync_ns=target,
                    timer_trace_ns=observed, timer_estimated_alarm_ns=due_again, dispatch_ns=sent)
        durations["sf_scheduled_alarm_delay"].append(max(0, due - entry) / 1e6)
        durations["sf_timer_lateness"].append(max(0, observed - due_again) / 1e6)
        durations["sf_dispatch_to_commit"].append((commit - sent) / 1e6)
    summary = report["summary"]
    summary["coverage"].update(matched_sf_layer_commits=matched, matched_sf_alarms=len(durations["sf_timer_lateness"]))
    summary["metrics"].update({key: distribution(values, "ms") for key, values in durations.items()})


def correlate_dma_fences(report, log, trace):
    producers, _, _ = replay_owners(log)
    pids = {pid for owners in producers.values() for pid in owners}
    event = re.compile(r"^\s*(.+?)-(\d+)\s+\(\s*(\d+|-----)\)\s+\[\d+\]\s+\S+\s+(\d+)\.(\d{1,9}): "
                       r"dma_fence_(init|enable_signal|signaled):\s+driver=(\S+) timeline=(.*?) context=(\d+) seqno=(\d+)")
    origins = defaultdict(list)
    signals = defaultdict(list)
    enables = defaultdict(list)
    with trace.open(encoding="utf-8", errors="replace") as stream:
        for line in stream:
            if "dma_fence_" not in line:
                continue
            match = event.match(line)
            if not match:
                continue
            task, tid, pid, seconds, fraction, kind, driver, timeline, context, seqno = match.groups()
            key = (driver, timeline, int(context), int(seqno))
            ts = int(seconds) * 1_000_000_000 + int(fraction.ljust(9, "0"))
            if kind == "init":
                if pid.isdigit() and int(pid) in pids and task.startswith("GLThread"):
                    origins[key].append((ts, int(pid)))
            elif key in origins:
                records = signals if kind == "signaled" else enables
                records[key].append((ts, task, int(tid)))
    commits = surface_commit_intervals(trace)
    count = 0
    finish_to_commit = []
    for frame in report["frames"]:
        ready = frame.get("surface_ready_ns")
        owners = producers[frame["sequence"], frame["published_ns"]]
        if ready is None or len(owners) != 1:
            continue
        matches = []
        for key, starts in origins.items():
            if len(starts) != 1:
                continue
            start, pid = starts[0]
            if pid not in owners or not frame["published_ns"] <= start <= ready + 20_000:
                continue
            for signal, task, tid in signals[key]:
                if start <= signal and abs(signal - ready) <= 20_000:
                    matches.append((key, start, signal, task, tid))
        if len(matches) != 1:
            continue
        key, start, signal, task, tid = matches[0]
        count += 1
        driver, timeline, context, seqno = key
        fence = dict(driver=driver, timeline=timeline, context=context, seqno=seqno, created_ns=start,
                     signaled_ns=signal, signal_task=task, signal_tid=tid, ready_delta_ns=signal - ready)
        enabled = [entry for entry in enables[key] if start <= entry[0] <= signal]
        if len(enabled) == 1:
            arm, caller, caller_tid = enabled[0]
            fence.update(enabled_ns=arm, enable_task=caller, enable_tid=caller_tid)
        enclosing = [(begin, end) for begin, end in commits.get(tid, ()) if begin <= signal <= end]
        if len(enclosing) == 1 and task == "surfaceflinger":
            begin, end = enclosing[0]
            fence.update(surfaceflinger_commit_start_ns=begin, surfaceflinger_commit_end_ns=end)
            if frame.get("completion_probe") == "finish":
                finish_to_commit.append(max(0, begin - frame["probe_end_ns"]) / 1e6)
        frame["dma_fence"] = fence
    report["summary"]["coverage"]["matched_kernel_fences"] = count
    if finish_to_commit:
        report["summary"]["metrics"]["remaining_until_surface_commit_after_finish"] = distribution(finish_to_commit, "ms")


def display_fence_events(trace):
    line_pattern = re.compile(r"^\s*(.*?)-(\d+)\s+\(\s*(\d+|-----)\)\s+\[\d+\]\s+\S+\s+(\d+)\.(\d{1,9}): (\w+): (.*)")
    transaction = re.compile(r"transaction=(\d+) dest_node=\d+ dest_proc=(\d+) dest_thread=(\d+) reply=([01])\b")
    fence = re.compile(r"driver=(\S+) timeline=(.*?) context=(\d+) seqno=(\d+)$")
    stacks, latches = defaultdict(list), defaultdict(list)
    requests, active = {}, {}
    origins, signals = defaultdict(list), defaultdict(list)
    with trace.open(encoding="utf-8", errors="replace") as stream:
        for line in stream:
            match = line_pattern.match(line)
            if not match:
                continue
            task, tid, pid, sec, fraction, event, data = match.groups()
            ts = int(sec) * 1_000_000_000 + int(fraction.ljust(9, "0"))
            thread = pid, tid
            sf = task == "surfaceflinger" and pid == tid
            if event in ("dma_fence_init", "dma_fence_signaled"):
                if entry := fence.fullmatch(data):
                    if event == "dma_fence_signaled":
                        signals[entry.groups()].append((ts, task, int(tid)))
                    else:
                        present = next((s for s in reversed(stacks.get(thread, ())) if "request" in s), None)
                        origins[entry.groups()].append((ts, present))
                        if present:
                            present["fences"] = present.get("fences", 0) + 1
                continue
            if not sf and not task.startswith("binder:"):
                continue
            stack = stacks[thread]
            if event == "tracing_mark_write":
                kind, _, body = data.partition("|")
                writer, _, name = body.partition("|")
                if writer and writer != pid:
                    continue
                if kind == "B":
                    scope = {"name": name, "start": ts}
                    if sf and re.fullmatch(r"HwcPresentDisplay \d+", name):
                        frame = next((s["name"] for s in reversed(stack) if re.fullmatch(r"composite \d+", s["name"])), None)
                        if frame:
                            scope["vsync"] = int(frame.split()[1])
                    elif name == "present" and thread in active:
                        scope["request"] = active[thread]
                    stack.append(scope)
                elif kind == "E" and stack:
                    stack.pop()["end"] = ts
                elif sf and kind == "I" and (layer := re.fullmatch(r"latchBuffer (HakiOS GPU#\d+) - \d+", name)):
                    commit = next((s for s in reversed(stack) if re.fullmatch(r"commit \d+", s["name"])), None)
                    if commit:
                        latches[layer[1]].append((pid, int(commit["name"].split()[1]), ts))
            elif event == "binder_transaction" and (tx := transaction.match(data)):
                if sf and tx[4] == "0":
                    hwc = next((s for s in reversed(stack) if "vsync" in s), None)
                    if hwc:
                        requests[tx[1]] = {"hwc": hwc, "sf": pid, "destination": tx[2], "sent": ts, "token": int(tx[1])}
                elif tx[4] == "1" and (request := active.pop(thread, None)):
                    if tx[2] == tx[3] == request["sf"]:
                        request["reply"] = ts
            elif event == "binder_transaction_received":
                active.pop(thread, None)
                request = requests.get(data.partition("transaction=")[2])
                if request and request["destination"] == pid:
                    active[thread] = request
    return latches, origins, signals


def correlate_display_fences(report, log, trace):
    latches, origins, signals = display_fence_events(trace)
    producers, _, layers = replay_owners(log)
    submitted = defaultdict(list)
    for key, births in origins.items():
        if len(births) != 1 or len(signals[key]) != 1:
            continue
        born, present = births[0]
        if present is None or present["fences"] != 1:
            continue
        request = present["request"]
        hwc = request["hwc"]
        if not (hwc["start"] <= request["sent"] <= present["start"] <= born <= present.get("end", -1)
                <= request.get("reply", -1) <= hwc.get("end", -1)):
            continue
        sent, task, tid = signals[key][0]
        if sent >= born:
            driver, timeline, context, seqno = key
            submitted[request["sf"], hwc["vsync"]].append(dict(
                vsync_id=hwc["vsync"], display=hwc["name"].split()[-1], hwc_begin_ns=hwc["start"],
                hwc_return_ns=hwc["end"], binder_transaction=request["token"], driver=driver, timeline=timeline,
                context=int(context), seqno=int(seqno), created_ns=born, signaled_ns=sent, signal_task=task, signal_tid=tid))
    durations = []
    for f in report["frames"]:
        pub, shown = f["published_ns"], f["presented_ns"]
        owners = producers[f["sequence"], pub]
        if "dma_fence" not in f or len(owners) != 1:
            continue
        targets = layers[next(iter(owners))]
        if len(targets) != 1:
            continue
        layer = next(iter(targets))
        matches = [(at, entry) for pid, vsync, at in latches[layer] if pub <= at <= shown
                   for entry in submitted[pid, vsync] if at <= entry["hwc_begin_ns"] and abs(entry["signaled_ns"] - shown) <= 20_000]
        if len(matches) != 1:
            continue
        latch, entry = matches[0]
        f["display_fence"] = dict(entry, layer=layer, latch_ns=latch, present_delta_ns=entry["signaled_ns"] - shown)
        durations.append(max(0, shown - entry["hwc_return_ns"]) / 1e6)
    summary = report["summary"]
    summary["coverage"]["matched_display_fences"] = len(durations)
    if durations:
        summary["metrics"]["remaining_until_reported_present_after_hwc"] = distribution(durations, "ms")


def align_clock(samples, guest_us):
    nearby = [(end - start, abs(at - guest_us), start, at, end)
              for start, at, end in samples
              if 0 <= end - start <= 20_000_000 and abs(at - guest_us) <= 1_500_000]
    if not nearby:
        return None
    width, _, sent, at, received = min(nearby)
    return (sent + received) // 2 + (guest_us - at) * 1000, width // 2 + 1000


def analyze(host_path, guest_path, refresh_hz):
    host = read_records(host_path, "lat: ", HOST_FIELDS, reset="session")
    guest = read_records(guest_path, "tl: ", GUEST_FIELDS)
    input_times = dict(guest.get("apk_input", []))
    guest_frames = dict(guest.get("apk_frame", []))
    faults = {woke: (fault, pagein) for woke, fault, pagein in guest.get("apk_faults", [])}
    turns = sorted((row for row in guest.get("apk_loop", []) if row[0] <= row[1] <= row[2]),
                   key=lambda row: row[1])
    commit_times = [row[1] for row in turns]
    present = {frame: (gpu, display) for frame, gpu, display in host.get("present", [])}
    drains = {seq: (start, end) for seq, start, end in host.get("drain", [])}
    compositions = {seq: (pixels, panel, uploaded) for seq, pixels, panel, uploaded in host.get("compose", [])}
    surface_damage = {(seq, began): (pixels, total) for seq, began, pixels, total in host.get("surface_damage", [])}
    direct = {}
    for seq, began, submitted in host.get("direct_frame", []):
        direct[(seq, began)] = submitted
    direct_present = {(seq, began): (latched, shown) for seq, began, latched, shown in host.get("direct_present", [])}
    acquire = {(seq, began): (exported, applying, ready)
               for seq, began, exported, applying, ready in host.get("direct_acquire", [])}
    polls = {(seq, start): (end, signaled) for seq, start, end, signaled in host.get("direct_fence_poll", [])}
    direct_starts = []
    for key in direct:
        if direct_present.get(key, (-1, -1))[1] < key[1]:
            direct_starts.append(key[1])
    direct_starts.sort()
    renders = []
    for number, seq, began, submitted in host.get("frame", []):
        gpu, shown = present.get(number, (-1, -1))
        renders.append({"path": "egl", "frame": number, "guest_frame": seq, "guest_submit_us": guest_frames.get(seq),
                        "host_draw_start_ns": began, "host_draw_end_ns": submitted,
                        "gpu_complete_ns": gpu if gpu > 0 else None,
                        "display_present_ns": shown if shown > 0 else None})
    for (seq, began), submitted in direct.items():
        latched, shown = direct_present.get((seq, began), (-1, -1))
        renders.append({"path": "direct", "frame": seq, "guest_frame": seq, "guest_submit_us": guest_frames.get(seq),
                        "host_draw_start_ns": began, "host_draw_end_ns": submitted, "gpu_complete_ns": None,
                        "latch_ns": latched if latched >= began else None,
                        "display_present_ns": shown if shown >= began and shown > 0 else None})
    for frame in renders:
        work = compositions.get(frame["guest_frame"])
        if work is not None:
            frame["repainted_pixels"], frame["panel_pixels"], frame["cpu_upload_bytes"] = work
    visible = [frame for frame in renders if frame["display_present_ns"] is not None]
    related = sorted((frame for frame in visible if frame["guest_submit_us"] is not None),
                     key=lambda frame: (frame["guest_submit_us"], frame["display_present_ns"]))
    swap_times = [frame["guest_submit_us"] for frame in related]
    metrics = defaultdict(list)
    interactions, windows = [], []
    gesture_start, last_event = None, None
    selected_turns = set()
    touches = sorted(host.get("touch", []), key=lambda row: row[3])
    for ticket, action, event, arrival, queued in touches:
        if last_event is None or arrival >= last_event:
            last_event = arrival
        if action == 0:
            gesture_start = arrival
        elif action in (1, 3) and gesture_start is not None:
            windows.append((gesture_start, arrival))
            gesture_start = None
        if ticket == 0:
            continue
        metrics["event_to_android"].append(max(0, arrival - event) / 1e6)
        metrics["android_to_enqueue"].append((queued - arrival) / 1e6)
        row = {"touch": ticket, "action": action, "android_event_ns": event,
               "android_callback_ns": arrival, "android_enqueue_ns": queued}
        interactions.append(row)
        received = input_times.get(ticket)
        if received is None:
            continue
        row["xnu_input_us"] = received
        aligned = align_clock(host.get("clock", []), received)
        if aligned is not None:
            host_received, bound = aligned
            if host_received + bound >= queued:
                row["xnu_input_host_ns"] = host_received
                row["clock_alignment_half_rtt_ns"] = bound
                metrics["enqueue_to_xnu"].append(max(0, host_received - queued) / 1e6)
                metrics["clock_alignment_half_rtt"].append(bound / 1e6)
        turn_index = bisect_left(commit_times, received)
        if turn_index == len(turns):
            continue
        turn = turns[turn_index]
        woke, commit, done = turn[:3]
        if commit - received > 5_000_000:
            continue
        row["springboard_wake_us"] = woke
        row["springboard_commit_us"] = commit
        row["springboard_commit_done_us"] = done
        selected_turns.add(turn)
        metrics["xnu_to_candidate_commit"].append((commit - received) / 1000)
        frame_index = bisect_left(swap_times, commit)
        for frame in related[frame_index:]:
            if frame["guest_submit_us"] - commit > 5_000_000:
                break
            shown = frame["display_present_ns"]
            if shown >= arrival:
                next_direct = bisect_left(direct_starts, arrival)
                if next_direct < len(direct_starts) and direct_starts[next_direct] <= shown:
                    break
                row["candidate_frame"] = frame["frame"]
                row["candidate_path"] = frame["path"]
                row["display_present_ns"] = shown
                metrics["event_to_candidate_present"].append((shown - event) / 1e6)
                break
    if gesture_start is not None and last_event is not None:
        windows.append((gesture_start, last_event))
    for kind, duration, ended in guest.get("f", []):
        aligned = align_clock(host.get("clock", []), ended)
        if aligned is not None and any(start <= aligned[0] <= end for start, end in windows):
            metrics[f"guest_gpu_{kind.replace('-', '_')}_wait_ge_1ms"].append(duration / 1000)
    for _, draws, compiled, linked, _ in host.get("gpu_batch", []):
        metrics["gpu_draws_per_batch"].append(draws)
        metrics["gpu_shader_compiles_per_batch"].append(compiled)
        metrics["gpu_program_links_per_batch"].append(linked)
    for _, _, began, ended, _ in host.get("readback", []):
        metrics["gpu_readback_fence_and_copy"].append((ended - began) / 1e6)
    for woke, commit, done, work, queued, commit_work, commit_queued in selected_turns:
        metrics["springboard_precommit_wall"].append((commit - woke) / 1000)
        metrics["springboard_precommit_running"].append(work / 1000)
        metrics["springboard_precommit_runnable_wait"].append(queued / 1000)
        metrics["springboard_precommit_blocked"].append(max(0, commit - woke - work - queued) / 1000)
        metrics["springboard_commit_running"].append(commit_work / 1000)
        metrics["springboard_commit_runnable_wait"].append(commit_queued / 1000)
        metrics["springboard_commit_blocked"].append(max(0, done - commit - commit_work - commit_queued) / 1000)
        if woke in faults:
            fault, pagein = faults[woke]
            metrics["springboard_task_faults"].append(fault)
            metrics["springboard_task_pageins"].append(pagein)
    for start, end in drains.values():
        metrics["host_gpu_command_drain"].append((end - start) / 1e6)
    for (_, began), submitted in direct.items():
        metrics["host_direct_submit_cpu"].append((submitted - began) / 1e6)
    for frame in renders:
        if frame["guest_submit_us"] is not None:
            aligned = align_clock(host.get("clock", []), frame["guest_submit_us"])
            if aligned is not None and aligned[0] - aligned[1] <= frame["host_draw_start_ns"]:
                frame["guest_submit_host_ns"], frame["clock_alignment_half_rtt_ns"] = aligned
                metrics["guest_submit_to_host_draw"].append(max(0, frame["host_draw_start_ns"] - aligned[0]) / 1e6)
        if frame["path"] == "direct":
            shown = frame["display_present_ns"]
            latched = frame["latch_ns"]
            if latched is not None:
                metrics["host_direct_start_to_latch"].append((latched - frame["host_draw_start_ns"]) / 1e6)
                if shown is not None and shown >= latched:
                    metrics["host_direct_latch_to_present"].append((shown - latched) / 1e6)
            key = frame["guest_frame"], frame["host_draw_start_ns"]
            if key in acquire:
                began, submitted = key[1], frame["host_draw_end_ns"]
                exported, applying, ready = acquire[key]
                if began <= exported <= applying <= submitted:
                    frame["fence_export_end_ns"], frame["transaction_apply_start_ns"] = exported, applying
                    add_fence_poll(frame, metrics, polls.get(key), exported, applying)
                    metrics["direct_setup_and_fence_export"].append((exported - began) / 1e6)
                    metrics["direct_transaction_setup"].append((applying - exported) / 1e6)
                    metrics["direct_transaction_apply"].append((submitted - applying) / 1e6)
                if ready > 0:
                    frame["acquire_signal_ns"] = ready
                    if shown is not None and shown >= ready:
                        metrics["direct_acquire_signal_to_present"].append((shown - ready) / 1e6)
                    if latched is not None and latched >= ready:
                        metrics["direct_acquire_signal_to_latch"].append((latched - ready) / 1e6)
                        if latched >= submitted:
                            metrics["direct_ready_and_submitted_to_latch"].append((latched - max(ready, submitted)) / 1e6)
            if key in surface_damage:
                frame["surface_damage_pixels"], frame["surface_buffer_pixels"] = surface_damage[key]
            if shown is not None:
                metrics["host_direct_start_to_present"].append((shown - frame["host_draw_start_ns"]) / 1e6)
            continue
        metrics["host_surface_draw_cpu"].append((frame["host_draw_end_ns"] - frame["host_draw_start_ns"]) / 1e6)
        gpu, shown = frame["gpu_complete_ns"], frame["display_present_ns"]
        if gpu is not None:
            metrics["host_draw_to_gpu_complete"].append((gpu - frame["host_draw_start_ns"]) / 1e6)
            metrics["host_draw_end_to_gpu_complete"].append(max(0, gpu - frame["host_draw_end_ns"]) / 1e6)
        if gpu is not None and shown is not None:
            metrics["gpu_complete_to_present"].append((shown - gpu) / 1e6)
    period = 1e9 / refresh_hz
    timestamps = sorted({frame["display_present_ns"] for frame in visible})
    missed_refresh_slots = 0
    for start, end in windows:
        during = timestamps[bisect_left(timestamps, start):bisect_left(timestamps, end)]
        for a, b in zip(during, during[1:]):
            index = bisect_left(direct_starts, a)
            if index < len(direct_starts) and direct_starts[index] <= b:
                continue
            metrics["gesture_present_interval"].append((b - a) / 1e6)
            missed_refresh_slots += max(0, math.floor((b - a) / period + 0.5) - 1)
    summary = {
        "refresh_hz": refresh_hz,
        "coverage": {
            "clock_samples": len(host.get("clock", [])),
            "touch_records": len(touches),
            "rejected_touch_writes": sum(row[0] == 0 for row in touches),
            "untracked_fallback_touches": len(host.get("fallback", [])),
            "touches_received_by_xnu": sum("xnu_input_us" in row for row in interactions),
            "touches_with_candidate_present": sum("display_present_ns" in row for row in interactions),
            "springboard_turns_matched": len(selected_turns),
            "host_frames": len(renders),
            "frames_with_egl_gpu_complete": sum(row["gpu_complete_ns"] is not None for row in renders),
            "frames_with_egl_display_present": sum(f["path"] == "egl" for f in visible),
            "gesture_frame_intervals": len(metrics["gesture_present_interval"]),
            "gpu_notifications_received": sum(count for count, _ in host.get("gpu_notify", [])),
            "gpu_watchdog_wake_requests": sum(reason in (2, 4) for reason, _ in host.get("gpu_wake", [])),
            "gpu_vsync_watchdog_wake_requests": sum(reason == 2 for reason, _ in host.get("gpu_wake", [])),
            "gpu_socket_watchdog_wake_requests": sum(reason == 4 for reason, _ in host.get("gpu_wake", [])),
            "gpu_readback_retry_requests": sum(reason == 3 for reason, _ in host.get("gpu_wake", [])),
            "gpu_command_batches": len(host.get("gpu_batch", [])),
            "composed_frames": len(compositions),
            "repainted_pixels": sum(row[0] for row in compositions.values()),
            "composed_panel_pixels": sum(row[1] for row in compositions.values()),
            "cpu_plane_upload_bytes": sum(row[2] for row in compositions.values()),
            "direct_frame_submissions": len(direct),
            "direct_frames_with_acquire_signal": sum("acquire_signal_ns" in row for row in renders),
            "direct_composed_frame_submissions": sum(seq in compositions for seq, _ in direct),
            "unchanged_frames_kept_on_screen": len({seq for seq, _ in host.get("direct_repeat", [])}),
            "composed_frames_with_busy_outputs": sum(seq in compositions for seq, in host.get("compose_busy", [])),
            "direct_frames_with_surface_damage_measurement": len(surface_damage),
            "surface_damage_pixels": sum(pixels for pixels, _ in surface_damage.values()),
            "surface_buffer_pixels": sum(total for _, total in surface_damage.values()),
            "direct_frames_with_display_present": sum(f["path"] == "direct" for f in visible),
            "gpu_readbacks_completed": sum(copied != 0 for _, _, _, _, copied in host.get("readback", [])),
            "gpu_readbacks_failed": sum(copied == 0 for _, _, _, _, copied in host.get("readback", [])),
        },
        "estimated_missed_refresh_slots_during_gestures": (
            missed_refresh_slots if metrics["gesture_present_interval"] else None),
        "metrics": {name: distribution(samples, "count" if name.endswith(("faults", "pageins", "_per_batch")) else "ms")
                    for name, samples in sorted(metrics.items())},
    }
    return {"summary": summary, "interactions": interactions, "frames": renders}


def capture(directory, serial, seconds):
    directory.mkdir(parents=True, exist_ok=False)
    adb = ["adb", "-s", serial] if serial else ["adb"]
    config = f"""buffers {{ size_kb: 32768 fill_policy: RING_BUFFER }}
duration_ms: {seconds * 1000}
data_sources {{
  config {{
    name: "linux.ftrace"
    ftrace_config {{
      ftrace_events: "sched/sched_switch"
      ftrace_events: "sched/sched_waking"
      ftrace_events: "power/cpu_frequency"
      atrace_apps: "com.hakios.vm"
      atrace_categories: "gfx"
      atrace_categories: "input"
    }}
  }}
}}
data_sources {{ config {{ name: "android.surfaceflinger.frametimeline" }} }}
"""
    host_log, guest_log = directory / "android.log", directory / "xnu.log"
    with host_log.open("wb") as host, (directory / "android.pftrace").open("wb") as trace:
        logger = subprocess.Popen(adb + ["logcat", "-T", "1", "-v", "brief", "-s", "HakiOSLatency:I"], stdout=host)
        try:
            print(f"Recording {seconds}s. Swipe Home pages while the KVM guest is visible.", file=sys.stderr, flush=True)
            subprocess.run(adb + ["shell", "-T", "perfetto", "--txt", "-c", "-", "-o", "-"],
                           input=config.encode(), stdout=trace, check=True, timeout=seconds + 20)
            if trace.tell() == 0:
                raise RuntimeError("Perfetto did not return a trace")
        finally:
            logger.terminate()
            logger.wait()
    with guest_log.open("wb") as guest:
        subprocess.run(adb + ["exec-out", "run-as", "com.hakios.vm", "cat", "cache/qemu/guest.log"],
                       stdout=guest, check=True, timeout=30)
    return host_log, guest_log


def main():
    parser = argparse.ArgumentParser(description="Correlate APK input, XNU run-loop and EGL presentation timestamps.")
    parser.add_argument("logs", type=Path, nargs="*", metavar="LOG", help="Android logcat and XNU serial log")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--capture", type=Path, metavar="DIR", help="capture Perfetto and both logs in a new directory")
    mode.add_argument("--first-frames", action="store_true", help="analyze isolated first frames in one or more Android replay logs")
    parser.add_argument("--dma-fence-trace", type=Path, metavar="ATRACE", help="match kernel sync events in a monotonic-clock text atrace to one first-frame replay log")
    parser.add_argument("--display-fences", action="store_true", help="also match display fence creation, Binder submission and signal in a gfx, hal, binder_driver and sync trace")
    parser.add_argument("--compositor-trace", type=Path, metavar="ATRACE", help="match SurfaceFlinger queue, alarm and latch events from a monotonic text atrace recorded with gfx and -a com.hakios.vm during an idle first-frame replay")
    parser.add_argument("--serial", help="ADB device serial for capture")
    parser.add_argument("--seconds", type=int, default=15, help="capture duration")
    parser.add_argument("--refresh-hz", type=float, default=60, help="nominal display refresh rate")
    parser.add_argument("--json", type=Path, help="write the full correlated timeline here")
    args = parser.parse_args()
    if args.dma_fence_trace and (not args.first_frames or len(args.logs) != 1):
        parser.error("--dma-fence-trace requires --first-frames and a single Android replay log")
    if args.display_fences and not args.dma_fence_trace:
        parser.error("--display-fences requires --dma-fence-trace")
    if args.compositor_trace and (not args.first_frames or len(args.logs) != 1):
        parser.error("--compositor-trace requires --first-frames and a single Android replay log")
    if not math.isfinite(args.refresh_hz) or args.refresh_hz <= 0 or args.seconds <= 0:
        parser.error("refresh rate and duration must be positive")
    if args.first_frames:
        if not args.logs:
            parser.error("provide at least one Android replay log")
        report = analyze_first_frames(args.logs)
        if args.dma_fence_trace:
            correlate_dma_fences(report, args.logs[0], args.dma_fence_trace)
            if args.display_fences:
                correlate_display_fences(report, args.logs[0], args.dma_fence_trace)
        if args.compositor_trace:
            correlate_compositor(report, args.logs[0], args.compositor_trace)
    elif args.capture:
        if args.logs:
            parser.error("choose capture or existing logs")
        try:
            android, xnu = capture(args.capture, args.serial, args.seconds)
        except (OSError, RuntimeError, subprocess.SubprocessError) as error:
            parser.exit(1, f"capture failed: {error}\n")
        report = analyze(android, xnu, args.refresh_hz)
    elif len(args.logs) == 2:
        report = analyze(args.logs[0], args.logs[1], args.refresh_hz)
    else:
        parser.error("provide --capture DIR or the Android and XNU logs")
    output = args.json or (args.capture / "report.json" if args.capture else None)
    if output is not None:
        output.write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report["summary"], indent=2))


if __name__ == "__main__":
    main()
