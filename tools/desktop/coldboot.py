import argparse
import json
import re
import shlex
import subprocess
import sys
import time


PACKAGE = "com.hakios.desktop"
PROGRAM = "/CoreServices/SpringBoard.app/SpringBoard"
MARKER = "root/private/var/idroid/home-ready"


def measure(serial, settle, unlock):
    def shell(*command):
        return subprocess.run(["adb", "-s", serial, "shell", "-T", shlex.join(command)],
                              text=True, check=True, capture_output=True, timeout=30).stdout.strip()

    def private(command):
        return shell("run-as", PACKAGE, "sh", "-ec", "cd files; " + command)

    def marker():
        return private(f"if test -s {MARKER}; then stat -c '%i:%y' {MARKER}; fi")

    def springboard():
        path = private(f"grep -lFm1 {PROGRAM} /proc/[0-9]*/maps 2>/dev/null | head -1")
        return int(path.split("/")[2]) if re.fullmatch(r"/proc/[0-9]+/maps", path) else None

    private('test "$(cat root/.hakios16)" = 20F66')
    if shell("sh", "-c", f"pidof {PACKAGE} || true") or springboard():
        raise RuntimeError("Stop HakiOS Desktop before measuring a cold launch")
    if unlock:
        width, height = map(int, re.findall(r"(\d+)x(\d+)", shell("wm", "size"))[-1])
    old = marker()
    ready = None
    baseline = None
    pid = None
    samples = []
    started = time.monotonic()
    result = shell("am", "start", "-n", PACKAGE + "/.MainActivity")
    if "Error" in result:
        raise RuntimeError(result)
    while True:
        tick = time.monotonic()
        if ready is None and tick - started > 300:
            raise RuntimeError("SpringBoard startup exceeded 300 seconds")
        if not pid:
            pid = springboard()
            if not pid:
                time.sleep(0.25)
                continue
        readout = private(f"""
            grep -qFm1 {PROGRAM} /proc/{pid}/maps
            awk '{{print $22,$10,$12,$14+$15}}' /proc/{pid}/stat
            if test -s {MARKER} && test "$(cat {MARKER})" = 1; then stat -c '%i:%y' {MARKER}; else echo -; fi
            grep -E '^(Pss|Rss|Pss_Anon|Pss_File|Pss_Shmem|Private_Clean|Private_Dirty|SwapPss):' /proc/{pid}/smaps_rollup
            grep '^MemAvailable:' /proc/meminfo
        """).splitlines()
        identity, minor, major, cpu = map(int, readout[0].split())
        if baseline is None:
            baseline = identity
        if identity != baseline:
            raise RuntimeError("SpringBoard restarted during launch")
        now = time.monotonic()
        if readout[1] not in ("-", old):
            if ready is None:
                ready = now
        elif ready is not None:
            raise RuntimeError("Lost SpringBoard readiness")
        values = {key: int(rest.split()[0]) for key, rest in (line.split(":", 1) for line in readout[2:])}
        sample = dict(seconds=round(now - started, 2), springboard=pid, ready=ready is not None,
                      minor_faults=minor, major_faults=major, cpu_ticks=cpu,
                      pss_kib=values["Pss"], rss_kib=values["Rss"], available_kib=values["MemAvailable"],
                      private_kib=values["Private_Clean"] + values["Private_Dirty"])
        for key in ("Pss_Anon", "Pss_File", "Pss_Shmem", "SwapPss"):
            if key in values:
                sample[key.lower() + "_kib"] = values[key]
        samples.append(sample)
        print(json.dumps(sample), flush=True)
        if ready and now - ready >= settle:
            break
        if ready and unlock and now - ready >= 15:
            shell("input", "swipe", str(width // 2), str(height * 96 // 100),
                  str(width // 2), str(height // 4), "435")
            unlock = False
        time.sleep(max(0, tick + 1 - time.monotonic()))
    peak = max(samples, key=lambda row: row["pss_kib"])
    print(json.dumps(dict(ready_seconds=round(ready - started, 2), peak_pss_kib=peak["pss_kib"],
                          peak_seconds=peak["seconds"], final_pss_kib=samples[-1]["pss_kib"])), file=sys.stderr)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--settle", type=int, default=60)
    parser.add_argument("--unlock", action="store_true", help="Swipe up 15 seconds after the home-ready signal")
    args = parser.parse_args()
    if args.settle < 0 or (args.unlock and args.settle <= 15):
        parser.error("Specify a nonnegative settling time longer than any requested unlock delay")
    measure(args.serial, args.settle, args.unlock)
