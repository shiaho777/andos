import argparse
import datetime
import json
import re
import shlex
import subprocess
import sys
import time


def memory(line):
    if line == "-":
        return {}
    pss, private = map(int, line.split())
    return {"pss_kib": pss, "private_kib": private}


SPRINGBOARD = "/CoreServices/SpringBoard.app/SpringBoard"


def springboard_maps(private):
    maps = private(f"grep -lm1 {SPRINGBOARD} /proc/[0-9]*/maps 2>/dev/null | head -1")
    if not re.fullmatch(r"/proc/[0-9]+/maps", maps):
        raise RuntimeError("SpringBoard process not found")
    return maps


def observe(serial, duration, interval):
    timeouts = 0

    def shell(*command):
        nonlocal timeouts
        for attempt in range(2):
            try:
                result = subprocess.run(["adb", "-s", serial, "shell", "-T", shlex.join(command)],
                                        capture_output=True, text=True, timeout=20, check=True)
                return result.stdout.strip()
            except subprocess.CalledProcessError as error:
                detail = error.stderr.strip() or "guest health check failed"
                raise RuntimeError(f"{serial}: {detail}") from None
            except subprocess.TimeoutExpired:
                if attempt:
                    raise RuntimeError("ADB timed out twice during sampling") from None
                timeouts += 1
                print("ADB timeout, retrying the same sample", file=sys.stderr, flush=True)

    def private(command):
        return shell("run-as", "com.hakios.desktop", "sh", "-ec", "cd files; " + command)

    marker = "root/private/var/idroid/home-ready"
    if private("cat " + marker) != "1":
        raise RuntimeError("Wait for SpringBoard to finish starting")
    path = SPRINGBOARD
    maps = springboard_maps(private)
    pid = int(maps.split("/")[2])
    parent = int(private(f"awk '/^PPid:/ {{print $2}}' /proc/{pid}/status"))
    services = {}
    socket = "root/private/var/run/hakios-weather.sock"
    job = "root/System/Library/LaunchDaemons/com.hakios.weatherkit.plist"
    activated = private(f'if grep -aq "hakios-weather.sock" {job} 2>/dev/null; then echo yes; fi') == "yes"
    names = ["backboardd"]
    if private("if test -x root/usr/libexec/idroid-location; then echo native; fi") == "native":
        names.extend(["locationd", "idroid-location"])
        if not activated:
            names.append("hakios-weather")
    for name in names:
        mapped = private(f"grep -lm1 '/usr/libexec/{name}$' /proc/[0-9]*/maps 2>/dev/null | head -1")
        if not re.fullmatch(r"/proc/[0-9]+/maps", mapped):
            raise RuntimeError(f"Missing guest service: {name}")
        services[name] = int(mapped.split("/")[2])
    service_pids = " ".join(str(p) for p in services.values())
    boot = private("cat /proc/sys/kernel/random/boot_id")
    started = time.monotonic()
    wall_start = time.time()
    wall_previous = wall_start
    previous = started
    deadline = started
    baseline = None
    while True:
        sample = private(f"""
            cat /proc/sys/kernel/random/boot_id
            stat -c %Y root/private/var/idroid/weather/weather.json 2>/dev/null || echo 0
            test "$(cat {marker})" = 1
            {f"test -S {socket}" if activated else ""}
            grep -qm1 {path} {maps}
            for p in {pid} {service_pids}; do
                if test -r /proc/$p/smaps_rollup; then
                    awk '/^Pss:/ {{pss=$2}} /^Private_(Dirty|Clean):/ {{priv+=$2}}
                         END {{if (pss) print pss,priv+0; else print "-"}}' /proc/$p/smaps_rollup
                else
                    echo -
                fi
            done
            for p in {service_pids}; do
                awk '{{print $22}}' /proc/$p/stat
                awk '/^VmRSS:/ {{rss=$2}} /^VmSwap:/ {{swap=$2}} /^Threads:/ {{threads=$2}}
                     END {{print rss,swap+0,threads}}' /proc/$p/status
                ls /proc/$p/fd | wc -l
            done
            for p in {parent} {pid}; do
                awk '{{print $22}}' /proc/$p/stat
                ls /proc/$p/fd | wc -l
            done
            grep -E "^(VmRSS|VmSwap|Threads|PPid):" /proc/{pid}/status
            grep "^MemAvailable:" /proc/meminfo
            grep -c 'ikernel: jetsam:' ikernel.log || true
            log=root/private/var/log/com.apple.xpc.launchd/launchd.log
            grep -c 'Successfully spawned maild' "$log" || true
            grep -c 'Successfully spawned hakios-weather' "$log" || true
            grep -c 'com.hakios.weatherkit .*exited due to exit(0)' "$log" || true
            grep -c 'Successfully spawned authservice' "$log" || true
        """).splitlines()
        if sample.pop(0) != boot:
            raise RuntimeError("Android restarted")
        forecast_written = int(sample.pop(0))
        auth_starts = int(sample.pop())
        weather_exits = int(sample.pop())
        weather_starts = int(sample.pop())
        footprint = memory(sample.pop(0))
        footprints = {name: memory(sample.pop(0)) for name in services}
        native = {}
        for name, service_pid in services.items():
            start_ticks = int(sample.pop(0))
            rss, swap, threads = map(int, sample.pop(0).split())
            native[name] = dict(pid=service_pid, start_ticks=start_ticks, rss_kib=rss, swap_kib=swap,
                                threads=threads, fds=int(sample.pop(0)), **footprints[name])
        identity = sample[0], sample[2], tuple(row["start_ticks"] for row in native.values())
        stats = {key: int(value.split()[0]) for key, value in (line.split(":", 1) for line in sample[4:-2])}
        if baseline is None:
            baseline = identity
        if identity != baseline or stats["PPid"] != parent:
            raise RuntimeError("Guest process restarted")
        now = time.monotonic()
        elapsed = now - started
        wall_now = time.time()
        timestamp = datetime.datetime.fromtimestamp(wall_now).astimezone().isoformat(timespec="seconds")
        print(json.dumps(dict(timestamp=timestamp, seconds=round(elapsed, 1), gap_s=round(now - previous, 1),
                              wall_seconds=round(wall_now - wall_start, 1), wall_gap_s=round(wall_now - wall_previous, 1),
                              adb_timeouts=timeouts, weather_mtime=forecast_written or None,
                              launchd=parent, springboard=pid, services=native,
                              launchd_fds=int(sample[1]), springboard_fds=int(sample[3]),
                              rss_kib=stats["VmRSS"], swap_kib=stats.get("VmSwap", 0), threads=stats["Threads"],
                              available_kib=stats["MemAvailable"], jetsam=int(sample[-2]),
                              maild_starts=int(sample[-1]), weather_on_demand=activated,
                              weather_starts=weather_starts, weather_clean_exits=weather_exits,
                              authservice_starts=auth_starts, **footprint)), flush=True)
        if elapsed >= duration:
            break
        previous = now
        wall_previous = wall_now
        deadline += interval
        if deadline <= now:
            deadline = now + interval
        deadline = min(started + duration, deadline)
        time.sleep(max(0, deadline - time.monotonic()))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--duration", type=int, default=1800)
    parser.add_argument("--interval", type=int, default=30)
    args = parser.parse_args()
    if min(args.duration, args.interval) < 1:
        parser.error("Duration and interval must be positive seconds")
    observe(args.serial, args.duration, args.interval)
